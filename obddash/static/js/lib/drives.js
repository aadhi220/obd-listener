// Shared bits for the Drives list and the drive detail page.
import {fmtDateTime, post, toast} from './ui.js';

export const FOLDERS = [
  ['reports/headunit/', 'Head unit'], ['reports/dash/', 'This PC'], ['carscanner-export/', 'Car Scanner'], ['reports/', 'Other'],
];
export const folderOf = name => (FOLDERS.find(([p]) => name.startsWith(p)) || [null, 'Other'])[1];
export const fileOf = name => name.split('/').at(-1);
export const titleOf = d => d.start ? fmtDateTime(d.start) : fileOf(d.name).replace(/\.csv$/, '');
export const driveHref = name => `#/drives/${encodeURIComponent(name)}`;

/** Start replaying a recording and open the dashboard. */
export async function play(name) {
  const j = await post('/api/source', {kind: 'replay', target: name, speed: 1});
  if (j.error) { toast(j.error, 'bad'); return; }
  location.hash = '#/';
}

/** How a trouble-code clear was made or found, in words. */
export function clearHow(c) {
  if (c.by) return c.by === 'this app' ? 'Cleared from this app' : `Cleared from this app on the ${c.by}`;
  if (c.between) return 'Cleared between two recordings (found in the car\'s status)';
  return 'Found in the car\'s status: cleared with another tool, or by this app before it logged clears';
}

/** "P0134" / "1 code" / "codes": what was cleared, as far as is known. */
export function clearWhat(c) {
  const all = [...(c.codes || []), ...(c.pending || []).map(p => `${p} (pending)`)];
  if (all.length) return all.join(', ');
  if (c.count_before) return `${c.count_before} stored code${c.count_before > 1 ? 's' : ''}`;
  return 'no codes were stored';
}

/** Badge for the share of warm running time the upstream O2 sensor was not switching. */
export function o2Badge(v) {
  if (v === null || v === undefined) return '<span class="muted">–</span>';
  const k = v >= 30 ? 'bad' : v >= 10 ? 'warn' : 'ok';
  const word = v >= 30 ? 'dead' : v >= 10 ? 'weak' : 'ok';
  return `<span class="badge ${k}" title="Share of warm running time the upstream O2 sensor was not switching">${v}% ${word}</span>`;
}
