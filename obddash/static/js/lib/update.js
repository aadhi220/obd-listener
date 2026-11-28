// Update check: asks the exe whether GitHub has a newer release. Never downloads by itself; the Settings page
// has the Download button. The quiet check runs at most once a day and only shows a note in the sidebar.
import {$, api} from './ui.js';

const KEY_LAST = 'update-last';      // {at, current, latest, newer}
const KEY_AUTO = 'update-auto';      // 'off' turns the daily check off
const DAY = 24 * 3600 * 1000;

const read = k => { try { return localStorage.getItem(k); } catch { return null; } };
const write = (k, v) => { try { v === null ? localStorage.removeItem(k) : localStorage.setItem(k, v); } catch { /* not kept */ } };

export const autoCheck = () => read(KEY_AUTO) !== 'off';
export const setAutoCheck = on => write(KEY_AUTO, on ? null : 'off');

export function lastResult() {
  try { return JSON.parse(read(KEY_LAST) || 'null'); } catch { return null; }
}

/** Show or hide the sidebar note and the dot on the Settings tab. */
export function showNote(r) {
  const on = !!(r && r.newer && r.latest);
  const note = $('#updNote');
  if (note) {
    note.hidden = !on;
    if (on) $('#updNoteVer').textContent = r.latest;
  }
  $('#nav a[data-route="settings"]')?.classList.toggle('has-update', on);
}

/** Ask the exe (which asks GitHub). Keeps the answer so the note survives reloads. */
export async function check() {
  const r = await api('/api/update');
  if (!r.error) {
    write(KEY_LAST, JSON.stringify({at: Date.now(), current: r.current, latest: r.latest, newer: !!r.newer}));
    showNote(r);
  }
  return r;
}

/** On start: show what the last check found, and check again when it is over a day old. */
export async function quietCheck() {
  const last = lastResult();
  const info = await api('/api/info');
  // a stored answer from before this exe was updated doesn't count
  if (last && last.current === info.version) showNote(last); else showNote(null);
  if (!autoCheck() || !navigator.onLine) return;
  if (last && last.current === info.version && Date.now() - last.at < DAY) return;
  try { await check(); } catch { /* offline: try again next start */ }
}
