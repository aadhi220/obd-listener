// Connection: what the dashboard reads from (an adapter or a recording), with adapter discovery,
// remembered adapters and recording.
import {$, api, esc, icon, post, toast} from '../lib/ui.js';
import {describe, onStatus} from '../lib/live.js';
import {play} from '../lib/drives.js';

const KINDS = [
  {kind: 'ble', icon: 'bt', title: 'Bluetooth LE', sub: 'Most cheap ELM327 dongles', label: 'Adapter address', ph: 'AA:BB:CC:DD:EE:FF'},
  {kind: 'serial', icon: 'usb', title: 'USB or Bluetooth COM', sub: 'Paired classic Bluetooth, USB cable', label: 'COM port', ph: 'COM5'},
  {kind: 'tcp', icon: 'wifi', title: 'Wi-Fi adapter', sub: 'Join its Wi-Fi network first', label: 'Host and port', ph: '192.168.0.10:35000'},
];
const SAVED_KEY = 'obd.adapters';
const saved = () => { try { return JSON.parse(localStorage.getItem(SAVED_KEY)) || []; } catch { return []; } };
const remember = a => {
  const list = [a, ...saved().filter(x => !(x.kind === a.kind && x.target === a.target))].slice(0, 6);
  try { localStorage.setItem(SAVED_KEY, JSON.stringify(list)); } catch { /* not persisted */ }
};
const forget = a => { try { localStorage.setItem(SAVED_KEY, JSON.stringify(saved().filter(x => !(x.kind === a.kind && x.target === a.target)))); } catch { /* */ } };

export default {
  async show(root) {
    const [src, info] = await Promise.all([api('/api/source'), api('/api/info')]);
    let kind = ['ble', 'serial', 'tcp'].includes(src.kind) ? src.kind : 'ble';
    root.innerHTML = `
      <header class="page-head"><div><h1 id="h-connection">Connection</h1><p>Where the dashboard reads its data from.</p></div></header>
      <section class="card" aria-labelledby="cnNowH"><div class="card-head"><h2 id="cnNowH">Now</h2></div><div id="cnNow"></div></section>
      <section class="card mt-4" aria-labelledby="cnPickH">
        <div class="card-head"><div><h2 id="cnPickH">Connect</h2><p>Plug the adapter into the car's OBD port (under the dashboard, driver's side) and turn the ignition on.</p></div></div>
        <form id="cnForm" class="stack">
          <fieldset class="source-pick" style="border:0;padding:0;margin:0"><legend class="sr-only">Adapter type</legend>
            ${KINDS.map(k => `<label><input type="radio" name="kind" value="${k.kind}" ${k.kind === kind ? 'checked' : ''}>${icon(k.icon)}<b>${k.title}</b><span>${k.sub}</span></label>`).join('')}
          </fieldset>
          <div id="cnTarget"></div>
          <div class="row"><button type="submit" class="primary">${icon('plug')}Connect</button><span class="hint" id="cnMsg"></span></div>
        </form>
        <div id="cnSaved" class="mt-4"></div>
      </section>
      <div class="grid wide mt-4">
        <section class="card" aria-labelledby="cnRecH"><div class="card-head"><h2 id="cnRecH">Recording</h2></div>
          <p class="hint">The dashboard's <b>Record</b> button writes every value it reads to a CSV file. The head unit records on its own and the phone brings those drives here.</p>
          <dl class="kv mt-4"><dt>Saved in</dt><dd class="mono">${esc(info.data || '')}${esc(info.data && info.data.includes('\\') ? '\\' : '/')}reports</dd>
            <dt>Now</dt><dd id="cnRec">${src.recording ? `<span class="badge bad">recording</span> <span class="mono">${esc(src.recording.split(/[\\/]/).at(-1))}</span>` : 'not recording'}</dd></dl>
        </section>
        <section class="card" aria-labelledby="cnRepH"><div class="card-head"><h2 id="cnRepH">Play a recording instead</h2></div>
          <p class="hint">Replays drive the dashboard exactly like the car did, with a timeline to seek.</p>
          <div class="row mt-4"><a class="btn" href="#/drives">${icon('history')}Choose a drive</a>
            ${src.recordings.length ? `<button type="button" id="cnLatest">${icon('play')}Play the newest</button>` : ''}</div>
        </section>
      </div>`;

    const targetFor = k => {
      const def = KINDS.find(x => x.kind === k);
      const cur = src.kind === k ? (src.target || '') : '';
      return `<div class="field"><label for="cnAddr">${def.label}</label>
        <div class="row" style="flex-wrap:nowrap"><input id="cnAddr" name="target" required placeholder="${def.ph}" value="${esc(cur)}" autocomplete="off" spellcheck="false">
        ${k === 'ble' || k === 'serial' ? `<button type="button" id="cnScan">${icon('refresh')}${k === 'ble' ? 'Scan' : 'List ports'}</button>` : ''}</div>
        <div id="cnFound" class="chips mt-2"></div>
        ${k === 'tcp' ? '<span class="hint">Most Wi-Fi ELM327 adapters are at 192.168.0.10:35000 once this PC is on their network.</span>' : ''}</div>`;
    };
    const paintTarget = () => { $('#cnTarget').innerHTML = targetFor(kind); };
    const paintSaved = () => {
      const list = saved();
      $('#cnSaved').innerHTML = list.length ? `<h3 class="hint" style="font-weight:600">Recent adapters</h3><div class="chips mt-2">${list.map((a, i) =>
        `<span class="row" style="gap:2px"><button type="button" class="sm" data-saved="${i}">${icon(KINDS.find(k => k.kind === a.kind)?.icon || 'plug')}${esc(a.label || a.target || a.kind)}</button>
         <button type="button" class="sm ghost icon" data-forget="${i}" aria-label="Forget ${esc(a.label || a.target)}">${icon('x')}</button></span>`).join('')}</div>` : '';
    };
    paintTarget(); paintSaved();

    const connect = async (k, target, label) => {
      $('#cnMsg').textContent = 'Connecting…';
      const j = await post('/api/source', {kind: k, target});
      if (j.error) { $('#cnMsg').textContent = ''; return toast(j.error, 'bad'); }
      remember({kind: k, target, label: label || target});
      paintSaved();
      $('#cnMsg').textContent = 'Connecting. The status above updates when the car answers.';
    };
    root.onchange = e => { if (e.target.name === 'kind') { kind = e.target.value; paintTarget(); } };
    root.onsubmit = e => {
      e.preventDefault();
      const a = $('#cnAddr');
      connect(kind, a?.value.trim(), a?.dataset.label ? `${a.dataset.label} (${a.value.trim()})` : undefined);
    };
    root.onclick = async e => {
      const t = e.target.closest('button'); if (!t) return;
      if (t.id === 'cnLatest') return play(src.recordings[0]);
      if (t.dataset.saved !== undefined) { const a = saved()[+t.dataset.saved]; return connect(a.kind, a.target, a.label); }
      if (t.dataset.forget !== undefined) { forget(saved()[+t.dataset.forget]); return paintSaved(); }
      if (t.dataset.pick !== undefined) { $('#cnAddr').value = t.dataset.pick; $('#cnAddr').dataset.label = t.dataset.label || ''; return; }
      if (t.id === 'cnScan') {
        const found = $('#cnFound');
        t.disabled = true; found.innerHTML = `<span class="hint row"><span class="spinner"></span>${kind === 'ble' ? 'Scanning for 5 seconds…' : 'Looking…'}</span>`;
        if (kind === 'ble') {
          const j = await api('/api/scan/ble');
          found.innerHTML = j.error ? `<span class="hint">${esc(j.error)}</span>` : j.devices.length ? j.devices.slice(0, 12).map(d =>
            `<button type="button" class="sm ${d.obd ? 'on' : ''}" data-pick="${esc(d.address)}" data-label="${esc(d.name)}">${esc(d.name || 'unnamed')} <span class="muted mono">${esc(d.address)}</span></button>`).join('')
            : '<span class="hint">Nothing found. Is the ignition on and the adapter lit?</span>';
        } else {
          const j = await api('/api/ports');
          found.innerHTML = j.ports.length ? j.ports.map(p => `<button type="button" class="sm" data-pick="${esc(p.device)}" data-label="${esc(p.description)}">${esc(p.device)} <span class="muted">${esc(p.description)}</span></button>`).join('')
            : `<span class="hint">${esc(j.error || 'No COM ports. Pair the adapter in Windows Bluetooth settings first.')}</span>`;
        }
        t.disabled = false;
      }
    };
    return onStatus(s => {
      const d = describe(s), box = $('#cnNow'); if (!box) return;
      box.innerHTML = `<div class="big-state"><span class="lamp ${d.kind === 'live' ? 'off' : d.kind === 'err' ? 'on' : ''}">${icon(d.kind === 'live' ? 'check' : d.kind === 'err' ? 'alert' : 'plug')}</span>
        <div><strong>${esc(d.label)}</strong><span class="hint">${esc(d.text)}</span></div></div>
        ${s.state === 'live' ? `<dl class="kv mt-4"><dt>Protocol</dt><dd>${esc(s.protocol || '–')}</dd><dt>Adapter</dt><dd>${esc(s.detail || '–')}</dd>
          <dt>Speed</dt><dd>${s.requests_per_s || 0} requests/s, ${s.values_per_s || 0} values/s</dd>
          <dt>Supported</dt><dd><span class="pid-list">${(s.supported || []).map(c => `<code>${esc(c)}</code>`).join(' ') || '–'}</span></dd></dl>` : ''}
        ${s.state === 'waiting for ignition' ? '<p class="hint mt-4">The adapter answered but the car did not. Turn the ignition on (engine running is best).</p>' : ''}
        ${s.state === 'error' ? '<p class="hint mt-4">Check the adapter is plugged in and lit, the address is right, and no other app (Car Scanner, Torque…) is connected to it.</p>' : ''}`;
    });
  },
};
