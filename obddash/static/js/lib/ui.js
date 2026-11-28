// Small UI helpers shared by every page: escaping, icons, the dialog, toasts and number/time formatting.

export const $ = (s, root = document) => root.querySelector(s);
export const $$ = (s, root = document) => [...root.querySelectorAll(s)];
export const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c]));

/** Inline icon from the sprite in index.html. */
export const icon = (name, cls = '') =>
  `<svg class="${cls}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><use href="#i-${name}"/></svg>`;

// ------------------------------------------------------------------ JSON API
export async function api(path, {method = 'GET', body} = {}) {
  const r = await fetch(path, body === undefined ? {method} :
    {method, headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)});
  try { return await r.json(); } catch { return {error: `${r.status} ${r.statusText}`}; }
}
export const post = (path, body = {}) => api(path, {method: 'POST', body});

// ------------------------------------------------------------------ dialog (one shared native <dialog>)
const dlg = () => $('#dlg');
/**
 * Show a modal and resolve with the value of the button that closed it ('' when dismissed with Esc).
 * buttons: [[value, label, className?, autofocus?]]. The safe choice should carry autofocus.
 */
export function dialog(title, bodyHtml, buttons, {wide = false} = {}) {
  return new Promise(resolve => {
    const d = dlg(), f = $('#dlgForm');
    d.style.inlineSize = wide ? 'min(44rem, calc(100vw - 2rem))' : '';
    f.innerHTML = `<h1 id="dlgTitle">${esc(title)}</h1>${bodyHtml}<div class="row">${buttons.map(([v, l, c, af]) =>
      `<button value="${esc(v)}" class="${c || ''}" ${af ? 'autofocus' : ''}>${esc(l)}</button>`).join('')}</div>`;
    d.returnValue = '';
    d.addEventListener('close', () => { const v = d.returnValue; d.returnValue = ''; resolve(v); }, {once: true});
    d.showModal();
  });
}
export const closeDialog = v => { if (dlg().open) dlg().close(v); };
export const info = (title, msg) => dialog(title, `<p>${esc(msg)}</p>`, [['ok', 'OK', 'primary', true]]);
/** Destructive confirmation: Cancel is focused, the action button is styled as danger. */
export const confirmBox = async (title, msg, action = 'Continue') =>
  (await dialog(title, `<p>${esc(msg)}</p>`, [['no', 'Cancel', '', true], ['yes', action, 'danger']])) === 'yes';
export async function ask(title, fields, action = 'OK') {
  const r = await dialog(title, fields.map((f, i) => `<div class="field"><label for="ask_${f.key}">${esc(f.label)}</label>
    <input id="ask_${f.key}" value="${esc(f.value || '')}" ${i === 0 ? 'autofocus' : ''} ${f.pattern ? `pattern="${esc(f.pattern)}"` : ''} required></div>`).join(''),
    [['cancel', 'Cancel'], ['ok', action, 'primary']]);
  if (r !== 'ok') return null;
  return Object.fromEntries(fields.map(f => [f.key, document.getElementById('ask_' + f.key).value.trim()]));
}

// ------------------------------------------------------------------ toasts (manual popovers in one region)
const announce = msg => {
  if (typeof document.ariaNotify === 'function') document.ariaNotify(msg);
  else { const a = $('#announcer'); a.textContent = ''; setTimeout(() => { a.textContent = msg; }, 30); }
};
/** Non-blocking confirmation of something that also shows elsewhere in the UI. kind: ok | bad | warn | info */
export function toast(msg, kind = 'ok', ms = 5000) {
  const t = document.createElement('div');
  t.className = `toast ${kind}`;
  t.setAttribute('popover', 'manual');
  t.innerHTML = `${icon(kind === 'ok' ? 'check' : kind === 'info' ? 'info' : 'alert')}<p>${esc(msg)}</p><button type="button" aria-label="Dismiss">${icon('x')}</button>`;
  $('#toasts').append(t);
  t.showPopover?.();
  announce(msg);
  let timer;
  const close = () => { clearTimeout(timer); t.hidePopover?.(); setTimeout(() => t.remove(), 250); };
  const arm = () => { timer = setTimeout(() => { if (!t.contains(document.activeElement)) close(); else arm(); }, ms); };
  t.querySelector('button').onclick = close;
  if (ms) arm();
  return close;
}

// ------------------------------------------------------------------ formatting
export const fmtDur = s => {
  s = Math.max(0, Math.round(s));
  const h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60, x = String(s % 60).padStart(2, '0');
  return h ? `${h}:${String(m).padStart(2, '0')}:${x}` : `${m}:${x}`;
};
export const fmtMin = s => s >= 3600 ? `${Math.floor(s / 3600)} h ${Math.round(s / 60) % 60} min` : s >= 60 ? `${Math.round(s / 60)} min` : `${Math.round(s)} s`;
export const fmtDate = t => new Date(t * 1000).toLocaleDateString([], {day: 'numeric', month: 'short', year: 'numeric'});
export const fmtTime = t => new Date(t * 1000).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'});
export const fmtDateTime = t => `${fmtDate(t)}, ${fmtTime(t)}`;
export const fmtNum = (v, d = 0) => v === null || v === undefined || Number.isNaN(v) ? '–' : Number(v).toLocaleString([], {maximumFractionDigits: d, minimumFractionDigits: d});
export const fmtBytes = n => n > 1048576 ? `${(n / 1048576).toFixed(1)} MB` : `${Math.max(1, Math.round(n / 1024))} KB`;
export const ago = t => {
  if (!t) return 'never';
  const s = Date.now() / 1000 - t;
  return s < 90 ? 'just now' : s < 5400 ? `${Math.round(s / 60)} min ago` : s < 129600 ? `${Math.round(s / 3600)} h ago` : fmtDate(t);
};
