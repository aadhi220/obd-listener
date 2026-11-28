// Dashboard page: layout engine, live values, page swiping, the replay bar and the layout editor.
// Its DOM lives in index.html and stays mounted, so leaving the page keeps chart history and editor state.
import {WIDGETS} from '../../widgets.js';
import {$, api, ask, confirmBox, dialog, esc, info, post, toast} from '../lib/ui.js';
import {describe, live, onStatus, onValues} from '../lib/live.js';

const HIST_S = 600;
const DEFAULT_THEME = {bg: '#0b0e13', panel: '#141922', ink: '#e8ecf2', muted: '#8a93a4', line: '#262d39',
  accent: '#4c9aff', ok: '#3ecf8e', warn: '#f5b74a', alarm: '#ff5d5d'};
const CANVAS_PRESETS = ['1280x720', '1024x600', '800x480', '1920x720', '1920x1080', '1280x480'];

const S = {
  channels: {}, layouts: [], name: null, layout: null, page: 0, edit: false, sel: null, dirty: false,
  values: {}, hist: {}, dtc: null, scale: 1, views: new Map(), dirtyCh: new Set(),
  client: Math.random().toString(36).slice(2), rec: false, lastFrame: 0, visible: false, booted: null,
};
const T = () => ({...DEFAULT_THEME, ...(S.layout.theme || {})});
const page = () => S.layout.pages[S.page];
const wapi = {
  get theme() { return T(); },
  channel: id => S.channels[id],
  value: id => (S.values[id] || [])[0],
  history: (id, sec) => { const h = S.hist[id] || [], t0 = wapi.now() - sec; let i = h.length; while (i > 0 && h[i - 1][0] >= t0) i--; return h.slice(Math.max(0, i - 1)); },
  now: () => R.now(),
  dtc: () => S.dtc,
};
addEventListener('obd:dtc', e => { S.dtc = e.detail; markAll(); });

// Replay state. Values carry the recording's timestamps, so charts run on the replay clock.
const R = {
  st: null, at: 0, epoch: null, ov: null, ovName: null, drag: null, hover: null, seeking: null, seekAt: 0,
  pos() {
    const s = this.st; if (!s) return 0;
    if (this.drag !== null) return this.drag;
    return Math.min(s.dur, s.pos + (s.paused || s.ended ? 0 : (Date.now() / 1000 - this.at) * s.speed));
  },
  now() { return this.st ? this.st.t0 + this.pos() : Date.now() / 1000; },
};

// ------------------------------------------------------------------ page lifecycle
export default {
  async show() {
    S.visible = true;
    if (!S.booted) S.booted = boot();
    await S.booted;
    fit(); markAll(); subscribe();
  },
  hide() {
    S.visible = false;
    if (document.fullscreenElement) document.exitFullscreen();
  },
};

async function boot() {
  const ch = await api('/api/channels');
  for (const c of ch.channels) S.channels[c.id] = c;
  await refreshLayouts();
  let want = null;
  try { want = localStorage.getItem('obddash.layout'); } catch { /* private mode */ }
  await loadLayout(S.layouts.includes(want) ? want : (S.layouts.includes(S.defaultLayout) ? S.defaultLayout : S.layouts[0]));
  onValues(ingest);
  onStatus(showHint);
  setInterval(() => S.visible && subscribe(), 4000);
  requestAnimationFrame(frame);
  new ResizeObserver(() => S.visible && fit()).observe($('#viewport'));
  const rec = await api('/api/source');
  setRec(!!rec.recording);
}

async function refreshLayouts() {
  const j = await api('/api/layouts');
  S.layouts = j.layouts; S.layoutInfo = j.info || {}; S.defaultLayout = j.default || 'drive';
  const info = n => S.layoutInfo[n] || {name: n};
  const group = (label, names) => names.length ? `<optgroup label="${label}">${names.map(n =>
    `<option value="${esc(n)}" title="${esc(info(n).purpose || '')}">${esc(info(n).name)}</option>`).join('')}</optgroup>` : '';
  // the everyday Drive layout first, then the problem-specific ones alphabetically
  const order = (a, b) => (a === S.defaultLayout ? -1 : b === S.defaultLayout ? 1 : info(a).name.localeCompare(info(b).name));
  const mine = S.layouts.filter(n => !info(n).builtin);
  const pc = S.layouts.filter(n => info(n).builtin && info(n).target !== 'headunit').sort(order);
  const hu = S.layouts.filter(n => info(n).builtin && info(n).target === 'headunit').sort(order);
  $('#layoutSel').innerHTML = group('Your layouts', mine) + group('Built in', pc) + group('Built in, head-unit size', hu);
}

// what the layout is for and how to read it (built-in layouts carry a purpose and a short guide)
$('#btnLayoutInfo').onclick = () => {
  const L = S.layout || {};
  const p = t => t ? `<p>${esc(t)}</p>` : '';
  dialog(L.name || S.name || 'Layout', `${p(L.purpose) || '<p>Your own layout.</p>'}${p(L.help)}
    <p class="hint">${L.builtin ? 'Built-in layout. Change it in Edit and use <b>Save as</b> to keep your own copy.'
      : 'Your own layout. Save keeps your changes.'}</p>`, [['ok', 'OK', 'primary', true]]);
};

async function loadLayout(name) {
  const l = name ? await api('/api/layouts/' + encodeURIComponent(name)) : blankLayout();
  if (l.error) return;
  S.name = name; S.layout = normalise(l); S.page = 0; S.sel = null; setDirty(false);
  try { localStorage.setItem('obddash.layout', name || ''); } catch { /* not persisted */ }
  $('#layoutSel').value = name;
  render();
}

function blankLayout() {
  return {schema: 1, name: 'New layout', canvas: {w: 1280, h: 720}, grid: 10, theme: {...DEFAULT_THEME}, pages: [{name: 'Page 1', widgets: []}]};
}

function normalise(l) {
  l.schema = l.schema || 1; l.canvas = l.canvas || {w: 1280, h: 720}; l.grid = l.grid || 10;
  l.theme = {...DEFAULT_THEME, ...(l.theme || {})};
  l.pages = (l.pages && l.pages.length) ? l.pages : [{name: 'Page 1', widgets: []}];
  for (const p of l.pages) for (const w of (p.widgets = p.widgets || [])) {
    w.id = w.id || newId();
    const def = WIDGETS[w.type] ? WIDGETS[w.type].defaults : {};
    for (const [k, v] of Object.entries(def)) if (w[k] === undefined) w[k] = v;
  }
  return l;
}
const newId = () => 'w' + Math.random().toString(36).slice(2, 8);

// ------------------------------------------------------------------ live data
function ingest(values, status) {
  replayStatus(status && status.replay);  // first: a seek clears old values before these arrive
  for (const [id, [v, t]] of Object.entries(values)) {
    S.values[id] = [v, t];
    const h = S.hist[id] || (S.hist[id] = []);
    h.push([t, v]);
    if (h.length > 4 && h[0][0] < t - HIST_S) h.splice(0, h.findIndex(x => x[0] >= t - HIST_S));
    S.dirtyCh.add(id);
  }
}

function showHint(s) {
  const hint = $('#stageHint'), d = describe(s);
  hint.hidden = d.kind === 'live';
  hint.innerHTML = `<i class="dot ${d.kind}"></i>${esc(d.label)}${d.kind === 'err' ? ' · <span>Set up the connection</span>' : ''}`;
}

// ------------------------------------------------------------------ replay bar
function replayStatus(rp) {
  if (!rp) {
    if (R.st) { R.st = null; R.ov = null; R.ovName = null; R.epoch = null; $('#replay').hidden = true; fit(); }
    return;
  }
  // after a seek, ignore positions from before the server applied it (the epoch changes when it does)
  if (R.seeking !== null && rp.epoch === R.seeking && Date.now() - R.seekAt < 3000) return;
  R.seeking = null;
  const old = R.st;
  if (!old || rp.pos !== old.pos || rp.paused !== old.paused || rp.speed !== old.speed || rp.ended !== old.ended) R.at = Date.now() / 1000;
  R.st = rp;
  if (!old) { $('#replay').hidden = false; fit(); }
  if (rp.epoch !== R.epoch) {  // new recording or a seek: start from a clean slate
    R.epoch = rp.epoch; S.values = {}; S.hist = {}; markAll();
    loadReplayHistory(rp.epoch, rp.pos);
  }
  if (R.ovName !== rp.name) {
    R.ovName = rp.name;
    api('/api/replay/overview').then(o => { if (!o.error) { R.ov = o; if (S.edit) renderInspector(); } });
  }
  const playing = !(rp.paused || rp.ended);
  $('#rpPlay use').setAttribute('href', playing ? '#i-pause' : '#i-play');
  $('#rpPlay').setAttribute('aria-label', playing ? 'Pause' : 'Play');
  $('#rpSpeed').value = String(rp.speed);
}

// chart history before the seek point; the stream only carries values from the seek onwards
async function loadReplayHistory(epoch, pos) {
  const j = await api(`/api/replay/history?to=${pos}&span=${HIST_S}`);
  if (j.error || epoch !== R.epoch) return;
  for (const [id, pts] of Object.entries(j.values)) {
    const h = S.hist[id] || [], first = h.length ? h[0][0] : Infinity;
    S.hist[id] = pts.filter(p => p[0] < first).concat(h);
    if (!S.values[id] && pts.length) S.values[id] = [pts[pts.length - 1][1], pts[pts.length - 1][0]];
    S.dirtyCh.add(id);
  }
}

const fmt = s => { s = Math.max(0, Math.floor(s)); const h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60, x = String(s % 60).padStart(2, '0'); return h ? `${h}:${String(m).padStart(2, '0')}:${x}` : `${m}:${x}`; };
const clock = t => new Date(t * 1000).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit', second: '2-digit'});
const MARK_LEAD = 5;  // jumping to a MARK starts a little before it, to show the lead-up

function seekTo(p) {
  if (!R.st) return;
  R.drag = null; R.seeking = R.epoch; R.seekAt = Date.now();
  R.st = {...R.st, pos: Math.max(0, Math.min(R.st.dur, p)), ended: false};
  R.at = Date.now() / 1000;
  post('/api/replay', {seek: R.st.pos});
}
function jumpMark(dir) {
  if (!R.ov || !R.ov.marks.length) return;
  const p = R.pos();
  const list = R.ov.marks.map(m => Math.max(0, m - MARK_LEAD));
  const target = dir > 0 ? list.find(m => m > p + 1) : [...list].reverse().find(m => m < p - 1);
  if (target !== undefined) seekTo(target);
}
const togglePlay = () => R.st && post('/api/replay', {paused: !(R.st.paused || R.st.ended)});
$('#rpPlay').onclick = togglePlay;
$('#rpBack').onclick = () => seekTo(R.pos() - 10);
$('#rpFwd').onclick = () => seekTo(R.pos() + 10);
$('#rpPrev').onclick = () => jumpMark(-1);
$('#rpNext').onclick = () => jumpMark(1);
$('#rpSpeed').onchange = e => post('/api/replay', {speed: +e.target.value});

// timeline: drag to scrub (seeks on release), click to jump, hover shows the time
const track = $('#rpTrack');
const trackPos = e => { const r = track.getBoundingClientRect(); return Math.max(0, Math.min(1, (e.clientX - r.left) / r.width)) * (R.st ? R.st.dur : 0); };
track.addEventListener('pointerdown', e => { if (!R.st) return; track.setPointerCapture(e.pointerId); R.drag = trackPos(e); e.preventDefault(); });
track.addEventListener('pointermove', e => { R.hover = trackPos(e); if (R.drag !== null) R.drag = R.hover; });
track.addEventListener('pointerup', e => { if (R.drag !== null) seekTo(trackPos(e)); });
track.addEventListener('pointerleave', () => { R.hover = null; });

// theme tokens use light-dark(), which only resolves on a real property: read them through a probe element
const probe = document.createElement('i');
probe.hidden = true;
document.body.append(probe);
const css = name => { probe.style.color = `var(${name})`; return getComputedStyle(probe).color; };
function drawTimeline() {
  if (!R.st) return;
  const cv = $('#rpCanvas'), dpr = devicePixelRatio || 1, W = track.clientWidth, H = track.clientHeight;
  if (!W) return;
  if (cv.width !== Math.round(W * dpr) || cv.height !== Math.round(H * dpr)) { cv.width = Math.round(W * dpr); cv.height = Math.round(H * dpr); }
  const g = cv.getContext('2d'); g.setTransform(dpr, 0, 0, dpr, 0, 0); g.clearRect(0, 0, W, H);
  const dur = R.st.dur || 1, pos = R.pos(), x = p => p / dur * W;
  const top = 4, bot = H - 14, ph = bot - top;
  g.fillStyle = css('--surface-sunken'); g.beginPath(); g.roundRect(0, top, W, ph, 4); g.fill();
  if (R.ov) {  // speed as a filled area, rpm as a line: shows where the drive happened
    const n = R.ov.buckets, bw = W / n;
    const sp = R.ov.series.speed, rp = R.ov.series.rpm;
    const smax = Math.max(40, ...sp.filter(v => v !== null)), rmax = Math.max(3000, ...rp.filter(v => v !== null));
    g.globalAlpha = 0.45; g.fillStyle = css('--series-1');
    sp.forEach((v, i) => { if (v !== null) { const h = v / smax * ph; g.fillRect(i * bw, bot - h, bw + 0.5, h); } });
    g.globalAlpha = 0.9; g.strokeStyle = css('--series-2'); g.lineWidth = 1.5; g.beginPath(); let pen = false;
    rp.forEach((v, i) => { if (v === null) { pen = false; return; } const y = bot - v / rmax * ph; pen ? g.lineTo(i * bw + bw / 2, y) : g.moveTo(i * bw + bw / 2, y); pen = true; });
    g.stroke(); g.globalAlpha = 1;
    g.fillStyle = css('--bad');
    for (const m of R.ov.marks) { g.fillRect(x(m) - 1, top, 2, ph); g.beginPath(); g.moveTo(x(m) - 4, top); g.lineTo(x(m) + 4, top); g.lineTo(x(m), top + 6); g.fill(); }
  }
  g.fillStyle = css('--ink'); g.globalAlpha = 0.08; g.fillRect(0, top, x(pos), ph); g.globalAlpha = 1;  // played part
  g.fillRect(x(pos) - 1, 0, 2, bot + 2);
  g.font = '10px system-ui, sans-serif'; g.fillStyle = css('--ink-3'); g.textBaseline = 'bottom';
  const label = p => R.st.wall ? clock(R.st.t0 + p) : fmt(p);
  g.textAlign = 'left'; g.fillText(label(0), 0, H);
  g.textAlign = 'right'; g.fillText(label(dur), W, H);
  const hv = R.drag !== null ? R.drag : R.hover;
  if (hv !== null) { g.textAlign = 'center'; g.fillStyle = css('--ink'); g.fillText(`${fmt(hv)}${R.st.wall ? ' · ' + clock(R.st.t0 + hv) : ''}`, Math.max(50, Math.min(W - 50, x(hv))), H); }
  $('#rpTime').textContent = `${fmt(pos)} / ${fmt(dur)}` + (R.st.ended ? ' · end' : '');
}

function subscribe() {
  if (!S.layout) return;
  const rates = {};
  if (S.visible) for (const w of page().widgets) {
    const def = WIDGETS[w.type]; if (!def) continue;
    const hz = +w.rate || def.rate || 1;
    const ids = w.type === 'chart' ? WIDGETS.chart.channelsOf(w) : (w.channel ? [w.channel] : []);
    if (w.type === 'text') for (const m of String(w.text || '').matchAll(/\{(\w+)\}/g)) ids.push(m[1]);
    for (const id of ids) rates[id] = Math.max(rates[id] || 0, hz);
  }
  post('/api/subscribe', {client: S.client, rates});
}

// ------------------------------------------------------------------ rendering
function render() {
  const stage = $('#stage'); stage.innerHTML = ''; S.views.clear();
  const L = S.layout;
  stage.style.width = L.canvas.w + 'px'; stage.style.height = L.canvas.h + 'px';
  stage.style.background = T().bg; $('#viewport').style.background = T().bg;
  stage.style.backgroundSize = `${L.grid}px ${L.grid}px`;
  for (const w of page().widgets) addView(w);
  renderTabs(); fit(); subscribe(); if (S.edit) { renderInspector(); renderLayoutProps(); }
}

function addView(w) {
  const el = document.createElement('div'); el.className = 'w' + (S.sel === w.id ? ' sel' : ''); el.dataset.id = w.id;
  const cv = document.createElement('canvas'); el.appendChild(cv);
  const rs = document.createElement('div'); rs.className = 'rs'; el.appendChild(rs);
  $('#stage').appendChild(el);
  S.views.set(w.id, {w, el, cv, dirty: true});
  place(w);
}

function place(w) {
  const v = S.views.get(w.id); if (!v) return;
  Object.assign(v.el.style, {left: w.x + 'px', top: w.y + 'px', width: w.w + 'px', height: w.h + 'px'});
  const k = S.scale * (devicePixelRatio || 1);
  v.cv.width = Math.max(1, Math.round(w.w * k)); v.cv.height = Math.max(1, Math.round(w.h * k)); v.dirty = true;
}

function fit() {
  if (!S.layout) return;
  const vp = $('#viewport'), L = S.layout.canvas;
  if (!vp.clientWidth) return;
  S.scale = Math.min(vp.clientWidth / L.w, vp.clientHeight / L.h);
  const st = $('#stage');
  st.style.transform = `scale(${S.scale})`;
  st.style.marginRight = `${L.w * (S.scale - 1)}px`; st.style.marginBottom = `${L.h * (S.scale - 1)}px`;
  for (const v of S.views.values()) place(v.w);
}

function frame(ts) {
  requestAnimationFrame(frame);
  if (!S.visible) return;
  const anim = ts - S.lastFrame > 66; // charts & blinking at ~15 fps
  if (anim) S.lastFrame = ts;
  const k = S.scale * (devicePixelRatio || 1), Th = T();
  for (const v of S.views.values()) {
    const w = v.w, def = WIDGETS[w.type]; if (!def) continue;
    const uses = w.type === 'chart' ? WIDGETS.chart.channelsOf(w) : [w.channel];
    const need = v.dirty || uses.some(id => S.dirtyCh.has(id)) || (anim && (w.type === 'chart' || (w.type === 'lamp' && w.blink))) || (w.type === 'text' && S.dirtyCh.size);
    if (!need) continue;
    const g = v.cv.getContext('2d');
    g.setTransform(k, 0, 0, k, 0, 0); g.clearRect(0, 0, w.w, w.h);
    try { def.draw(g, w.w, w.h, w, wapi); } catch (e) { g.fillStyle = Th.alarm; g.fillText(String(e), 6, 16); }
    v.dirty = false;
  }
  S.dirtyCh.clear();
  if (anim) drawTimeline();
}

function renderTabs() {
  $('#tabs').hidden = S.layout.pages.length < 2 && !S.edit;  // one-page layouts need no page tabs
  $('#tabs').innerHTML =S.layout.pages.map((p, i) =>
    `<button type="button" role="tab" aria-selected="${i === S.page}" data-i="${i}">${esc(p.name)}</button>`).join('');
}
$('#tabs').onclick = e => { const b = e.target.closest('[data-i]'); if (b) { S.page = +b.dataset.i; S.sel = null; render(); } };

// page swipe + keys (drive mode)
let swipe = null;
$('#viewport').addEventListener('pointerdown', e => { if (!S.edit && !e.target.closest('a')) swipe = {x: e.clientX}; });
$('#viewport').addEventListener('pointerup', e => {
  if (!swipe) return; const dx = e.clientX - swipe.x; swipe = null;
  if (Math.abs(dx) > 80) gotoPage(S.page + (dx < 0 ? 1 : -1));
});
document.addEventListener('keydown', e => {
  if (!S.visible || !S.layout || e.target.closest('input,select,textarea,dialog') || e.ctrlKey || e.metaKey || e.altKey) return;
  if (R.st && !S.edit) {
    if (e.key === ' ') { togglePlay(); e.preventDefault(); return; }
    if (e.key === '[') return seekTo(R.pos() - 10);
    if (e.key === ']') return seekTo(R.pos() + 10);
    if (e.key === 'm') return jumpMark(1);
    if (e.key === 'M') return jumpMark(-1);
  }
  if (!S.edit && e.key === 'ArrowRight') gotoPage(S.page + 1);
  if (!S.edit && e.key === 'ArrowLeft') gotoPage(S.page - 1);
  if (S.edit && S.sel && (e.key === 'Delete' || e.key === 'Backspace')) { deleteSel(); e.preventDefault(); }
  if (S.edit && S.sel && e.key.startsWith('Arrow')) {
    const w = selW(), d = e.shiftKey ? S.layout.grid : 1;
    if (e.key === 'ArrowLeft') w.x -= d; if (e.key === 'ArrowRight') w.x += d; if (e.key === 'ArrowUp') w.y -= d; if (e.key === 'ArrowDown') w.y += d;
    place(w); setDirty(true); renderInspector(); e.preventDefault();
  }
});
function gotoPage(i) { const n = S.layout.pages.length; S.page = (i + n) % n; S.sel = null; render(); }

// ------------------------------------------------------------------ editor
$('#btnEdit').onclick = () => {
  S.edit = !S.edit; $('.page-dash').classList.toggle('editing', S.edit);
  $('#inspector').hidden = !S.edit; $('#btnEdit').setAttribute('aria-pressed', S.edit);
  S.sel = null; render();
};
const selW = () => page().widgets.find(w => w.id === S.sel);
function setDirty(d) { S.dirty = d; $('#dirty').textContent = d ? '• unsaved' : ''; }
const snap = v => Math.round(v / S.layout.grid) * S.layout.grid;
addEventListener('beforeunload', e => { if (S.dirty) e.preventDefault(); });

let drag = null;
$('#stage').addEventListener('pointerdown', e => {
  if (!S.edit) return;
  const el = e.target.closest('.w');
  if (!el) { S.sel = null; render(); return; }
  S.sel = el.dataset.id;
  for (const v of S.views.values()) v.el.classList.toggle('sel', v.w.id === S.sel);
  const w = selW();
  drag = {mode: e.target.classList.contains('rs') ? 'size' : 'move', sx: e.clientX, sy: e.clientY, x: w.x, y: w.y, w: w.w, h: w.h};
  el.setPointerCapture(e.pointerId); renderInspector(); e.preventDefault();
});
$('#stage').addEventListener('pointermove', e => {
  if (!drag || !S.sel) return;
  const w = selW(), dx = (e.clientX - drag.sx) / S.scale, dy = (e.clientY - drag.sy) / S.scale, C = S.layout.canvas;
  if (drag.mode === 'move') { w.x = Math.max(0, Math.min(C.w - w.w, snap(drag.x + dx))); w.y = Math.max(0, Math.min(C.h - w.h, snap(drag.y + dy))); }
  else { w.w = Math.max(40, Math.min(C.w - w.x, snap(drag.w + dx))); w.h = Math.max(30, Math.min(C.h - w.y, snap(drag.h + dy))); }
  place(w); setDirty(true);
});
$('#stage').addEventListener('pointerup', () => { if (drag) { drag = null; renderInspector(); } });

$('#palette').innerHTML = Object.entries(WIDGETS).map(([k, d]) => `<button type="button" class="sm" data-add="${k}">${esc(d.title)}</button>`).join('');
$('#palette').onclick = e => {
  const t = e.target.closest('[data-add]')?.dataset.add; if (!t) return;
  const d = WIDGETS[t].defaults, C = S.layout.canvas;
  const w = {id: newId(), type: t, ...structuredClone(d), x: snap((C.w - d.w) / 2), y: snap((C.h - d.h) / 2)};
  page().widgets.push(w); S.sel = w.id; setDirty(true); render();
};
function deleteSel() { page().widgets = page().widgets.filter(w => w.id !== S.sel); S.sel = null; setDirty(true); render(); }

function field(key, label, type, val, extra = {}) {
  const id = 'f_' + key;
  let input;
  if (type === 'select') input = `<select id="${id}">${extra.options.map(o => `<option ${o == val ? 'selected' : ''}>${esc(o)}</option>`).join('')}</select>`;
  else if (type === 'bool') input = `<input id="${id}" type="checkbox" ${val !== false ? 'checked' : ''}>`;
  else if (type === 'channel') {
    const opt = c => `<option value="${c.id}" ${c.id === val ? 'selected' : ''}>${esc(c.name)} (${c.id})</option>`;
    const have = availableChannels();
    const all = Object.values(S.channels);
    input = `<select id="${id}">${have ? `<optgroup label="${R.st ? 'In this recording' : 'Supported by this car'}">${all.filter(c => have.has(c.id)).map(opt).join('')}</optgroup>
      <optgroup label="${R.st ? 'Not recorded (shows –)' : 'Not supported'}">${all.filter(c => !have.has(c.id)).map(opt).join('')}</optgroup>`
      : all.map(opt).join('')}</select>`;
  }
  else if (type === 'color') input = `<span class="row" style="flex-wrap:nowrap"><input id="${id}" type="text" value="${esc(val || '')}" placeholder="theme"><input type="color" aria-label="${esc(label)} picker" data-for="${id}" value="${/^#[0-9a-f]{6}$/i.test(val || '') ? val : '#4c9aff'}"></span>`;
  else input = `<input id="${id}" type="${type === 'number' ? 'number' : 'text'}" ${extra.step ? `step="${extra.step}"` : 'step="any"'} value="${esc(val ?? '')}" ${type === 'channels' ? 'list="chlist"' : ''}>`;
  return `<div class="ifield"><label for="${id}">${esc(label)}</label>${input}</div>`;
}
/**
 * Channels that will have values right now: those in the playing recording (or the car's supported list when
 * live), plus every derived channel whose inputs are all available. Null when unknown (nothing connected).
 */
function availableChannels() {
  const base = R.st ? (R.ov && R.ov.channels) : (live.status.state === 'live' && live.status.supported);
  if (!base) return null;
  const have = new Set(base);
  for (let grew = true; grew;) {
    grew = false;
    for (const c of Object.values(S.channels)) {
      if (!have.has(c.id) && c.inputs.length && c.inputs.every(i => have.has(i))) { have.add(c.id); grew = true; }
    }
  }
  return have;
}

function readField(key, type) {
  const el = document.getElementById('f_' + key);
  if (type === 'bool') return el.checked;
  if (type === 'number') return el.value === '' ? '' : +el.value;
  return el.value;
}
const bindColorPickers = box => box.querySelectorAll('input[type=color]').forEach(c => c.addEventListener('input', () => {
  const t = document.getElementById(c.dataset.for); t.value = c.value; t.dispatchEvent(new Event('input'));
}));

function renderInspector() {
  const box = $('#props'); const w = S.edit && selW();
  if (!w) { box.innerHTML = '<h3>Widget</h3><p class="hint">Select a widget to edit it. Drag to move, drag the corner to resize, Delete removes it, arrow keys nudge (Shift moves a grid step).</p>'; return; }
  const def = WIDGETS[w.type];
  const geo = [['x', 'X'], ['y', 'Y'], ['w', 'Width'], ['h', 'Height']];
  box.innerHTML = `<h3>${esc(def.title)} <span class="hint">${w.id}</span></h3>` +
    geo.map(([k, l]) => field(k, l, 'number', w[k])).join('') +
    def.props.map(p => field(p.key, p.label, p.type, w[p.key], p)).join('') +
    `<datalist id="chlist">${Object.keys(S.channels).map(c => `<option value="${c}">`).join('')}</datalist>` +
    `<div class="btns mt-2"><button type="button" class="sm" id="wDup">Duplicate</button><button type="button" class="sm" id="wFront">To front</button><button type="button" class="sm danger" id="wDel">Delete</button></div>`;
  const all = [...geo.map(([k]) => ({key: k, type: 'number'})), ...def.props];
  for (const p of all) {
    const el = document.getElementById('f_' + p.key);
    el.addEventListener(p.type === 'bool' || p.type === 'select' || p.type === 'channel' ? 'change' : 'input', () => {
      w[p.key] = readField(p.key, p.type);
      if (p.type === 'channel' && S.channels[w[p.key]] && (!w.label || Object.values(S.channels).some(c => c.name === w.label))) {
        w.label = S.channels[w[p.key]].name; const lf = document.getElementById('f_label'); if (lf) lf.value = w.label;
      }
      place(w); setDirty(true); subscribe();
    });
  }
  bindColorPickers(box);
  $('#wDel').onclick = deleteSel;
  $('#wDup').onclick = () => { const c = {...structuredClone(w), id: newId(), x: w.x + S.layout.grid * 2, y: w.y + S.layout.grid * 2}; page().widgets.push(c); S.sel = c.id; setDirty(true); render(); };
  $('#wFront').onclick = () => { page().widgets = page().widgets.filter(x => x !== w).concat([w]); setDirty(true); render(); };
}

function renderLayoutProps() {
  const L = S.layout, box = $('#layoutProps');
  box.innerHTML = field('lname', 'Title', 'text', L.name) +
    field('lcanvas', 'Canvas', 'select', `${L.canvas.w}x${L.canvas.h}`, {options: [...new Set([`${L.canvas.w}x${L.canvas.h}`, ...CANVAS_PRESETS])]}) +
    field('lgrid', 'Grid', 'number', L.grid) +
    Object.keys(DEFAULT_THEME).map(k => field('t_' + k, 'Theme ' + k, 'color', L.theme[k])).join('');
  const on = (id, ev, fn) => document.getElementById('f_' + id).addEventListener(ev, () => { fn(); setDirty(true); });
  on('lname', 'input', () => L.name = readField('lname', 'text'));
  on('lcanvas', 'change', () => { const [w, h] = readField('lcanvas', 'text').split('x').map(Number); L.canvas = {w, h}; render(); });
  on('lgrid', 'input', () => { L.grid = Math.max(2, +readField('lgrid', 'number') || 10); });
  for (const k of Object.keys(DEFAULT_THEME)) on('t_' + k, 'input', () => {
    L.theme[k] = readField('t_' + k, 'text') || DEFAULT_THEME[k]; markAll();
    $('#stage').style.background = T().bg; $('#viewport').style.background = T().bg;
  });
  bindColorPickers(box);
}

// page ops
$('#inspector').addEventListener('click', async e => {
  const op = e.target.closest('[data-page-op]')?.dataset.pageOp; if (!op) return;
  const P = S.layout.pages;
  if (op === 'add') { const n = await ask('New page', [{key: 'name', label: 'Name', value: `Page ${P.length + 1}`}], 'Add'); if (!n) return; P.push({name: n.name, widgets: []}); S.page = P.length - 1; }
  if (op === 'rename') { const n = await ask('Rename page', [{key: 'name', label: 'Name', value: page().name}], 'Rename'); if (!n) return; page().name = n.name; }
  if (op === 'delete') { if (P.length < 2 || !(await confirmBox('Delete this page?', `"${page().name}" and its widgets are removed from the layout.`, 'Delete page'))) return; P.splice(S.page, 1); S.page = Math.max(0, S.page - 1); }
  if (op === 'left' && S.page > 0) { [P[S.page - 1], P[S.page]] = [P[S.page], P[S.page - 1]]; S.page--; }
  if (op === 'right' && S.page < P.length - 1) { [P[S.page + 1], P[S.page]] = [P[S.page], P[S.page + 1]]; S.page++; }
  setDirty(true); render();
});

// layout ops
async function save(name) {
  // a copy of a built-in layout becomes the user's own, named so the picker tells them apart
  const body = S.layout.builtin ? {...S.layout, builtin: false, name: `${S.layout.name} (mine)`} : S.layout;
  const r = await fetch('/api/layouts/' + encodeURIComponent(name), {method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body, null, 2)});
  const j = await r.json(); if (j.error) { await info('Could not save the layout', j.error); return false; }
  S.name = name; S.layout = body; await refreshLayouts(); $('#layoutSel').value = name;
  try { localStorage.setItem('obddash.layout', name); } catch { /* not persisted */ }
  setDirty(false); toast(`Layout "${name}" saved.`); return true;
}
$('#lSave').onclick = () => S.name && !S.layout.builtin ? save(S.name) : $('#lSaveAs').onclick();
$('#lSaveAs').onclick = async () => { const n = await ask('Save layout as', [{key: 'name', label: 'File name (letters, digits, - and _)', value: (S.name || 'my-layout') + (S.layout.builtin ? '-mine' : '-copy'), pattern: '[A-Za-z0-9_\\-]{1,60}'}], 'Save'); if (n) save(n.name); };
$('#lNew').onclick = async () => { if (S.dirty && !(await confirmBox('Discard unsaved changes?', 'The changes to this layout have not been saved.', 'Discard'))) return; S.name = null; S.layout = normalise(blankLayout()); S.page = 0; setDirty(true); render(); };
$('#lRevert').onclick = () => { if (S.name) loadLayout(S.name); };
$('#lDelete').onclick = async () => {
  if (S.layout.builtin) return info('Built-in layout', 'Built-in layouts stay. You can delete layouts you saved yourself.');
  if (!S.name || !(await confirmBox('Delete this layout?', `"${S.name}" is deleted from this PC. Export it first if you may want it back.`, 'Delete layout'))) return;
  await fetch('/api/layouts/' + encodeURIComponent(S.name), {method: 'DELETE'}); await refreshLayouts(); loadLayout(S.layouts[0]);
};
$('#lExport').onclick = () => { const a = document.createElement('a'); a.href = URL.createObjectURL(new Blob([JSON.stringify(S.layout, null, 2)], {type: 'application/json'})); a.download = (S.name || 'layout') + '.json'; a.click(); };
$('#lImport').onchange = async e => { const f = e.target.files[0]; if (!f) return;
  try { S.layout = normalise(JSON.parse(await f.text())); S.name = null; S.page = 0; setDirty(true); render(); } catch (err) { info('Import failed', String(err)); } e.target.value = ''; };
$('#layoutSel').onchange = async e => {
  if (S.dirty && !(await confirmBox('Discard unsaved changes?', 'The changes to this layout have not been saved.', 'Discard'))) { $('#layoutSel').value = S.name; return; }
  loadLayout(e.target.value);
};

// ------------------------------------------------------------------ toolbar
$('#btnFull').onclick = () => document.fullscreenElement ? document.exitFullscreen() : $('.page-dash').requestFullscreen();
function setRec(on) { S.rec = on; $('#btnRec').setAttribute('aria-pressed', on); $('#btnRec .label-text').textContent = on ? 'Recording' : 'Record'; }
$('#btnRec').onclick = async () => {
  const j = await post('/api/record', {on: !S.rec});
  if (j.error) return info('Recording', j.error);
  setRec(!S.rec);
  toast(S.rec ? 'Recording every value to a CSV file.' : `Recording saved. Find it under Drives.`);
};
function markAll() { for (const v of S.views.values()) v.dirty = true; }
