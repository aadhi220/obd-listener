// App shell: hash router, navigation state, the sidebar status, the update note and the theme setting.
import {$, $$} from './lib/ui.js';
import {connect, describe, onStatus} from './lib/live.js';
import {quietCheck} from './lib/update.js';

const PAGES = {
  dash: () => import('./pages/dash.js'),
  drives: () => import('./pages/drives.js'),
  drive: () => import('./pages/drive.js'),
  diagnostics: () => import('./pages/diagnostics.js'),
  health: () => import('./pages/health.js'),
  connection: () => import('./pages/connection.js'),
  sync: () => import('./pages/sync.js'),
  settings: () => import('./pages/settings.js'),
};
const TITLES = {dash: 'Dashboard', drives: 'Drives', drive: 'Drive', diagnostics: 'Diagnostics', health: 'Car health',
  connection: 'Connection', sync: 'Phone sync', settings: 'Settings & about'};

let current = null;  // {name, mod, cleanup}

function parse() {
  const [name, ...rest] = location.hash.replace(/^#\/?/, '').split('/');
  if (name === 'drives' && rest.length) return {name: 'drive', arg: decodeURIComponent(rest.join('/'))};
  return {name: PAGES[name] ? name : 'dash', arg: null};
}

let navSeq = 0;  // only the latest navigation may switch pages (an earlier one can finish loading later)

async function route() {
  const nav = ++navSeq;
  const {name, arg} = parse();
  const mod = await PAGES[name]();
  if (nav !== navSeq) return;
  const swap = async () => {
    if (nav !== navSeq) return;
    if (current) {
      current.cleanup?.();
      current.mod.default.hide?.();
      $(`[data-page="${current.name}"]`).hidden = true;
    }
    const section = $(`[data-page="${name}"]`);
    section.hidden = false;
    // pages render a placeholder at once and fill in when their data arrives; don't hold the transition for it
    const entry = {name, mod, cleanup: null};
    current = entry;
    Promise.resolve(mod.default.show(section, arg)).then(c => {
      if (typeof c !== 'function') return;
      if (current === entry) entry.cleanup = c; else c();  // left the page before it finished loading
    });
  };
  const first = !current;
  if (!first && document.startViewTransition && !matchMedia('(prefers-reduced-motion: reduce)').matches) {
    const vt = document.startViewTransition(swap);
    vt.ready.catch(() => { /* skipped by a newer navigation */ });
    await vt.updateCallbackDone.catch(() => { /* same */ });
  } else {
    await swap();
  }
  if (nav !== navSeq) return;
  for (const a of $$('#nav a')) {
    const on = a.dataset.route === name || (name === 'drive' && a.dataset.route === 'drives');
    on ? a.setAttribute('aria-current', 'page') : a.removeAttribute('aria-current');
  }
  document.title = `${TITLES[name]} · OBD Listener`;
  if (!first && name !== 'dash') { scrollTo(0, 0); $('#main').focus({preventScroll: true}); }
}

onStatus(s => {
  const d = describe(s);
  $('#status .dot').className = `dot ${d.kind}`;
  $('#statusState').textContent = d.label;
  $('#statusText').textContent = d.text;
  $('#status').title = `${d.label}: ${d.text}`;
});

// colour scheme: '' follows the system, or a stored 'light' / 'dark' (see css/tokens.css)
export function setScheme(v) {
  try { v ? localStorage.setItem('color-scheme', v) : localStorage.removeItem('color-scheme'); } catch { /* not persisted */ }
  $('meta[name="color-scheme"]').content = v || 'light dark';
}
addEventListener('storage', e => { if (e.key === 'color-scheme') $('meta[name="color-scheme"]').content = e.newValue || 'light dark'; });

addEventListener('hashchange', route);
connect();
route();
quietCheck().catch(() => { /* no note */ });
