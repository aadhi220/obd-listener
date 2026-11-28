// Settings & about: appearance, where data lives, keyboard shortcuts, version, updates and licence.
import {$, api, esc, fmtBytes, icon, post, toast} from '../lib/ui.js';
import {setScheme} from '../main.js';
import {autoCheck, check, setAutoCheck} from '../lib/update.js';

export default {
  async show(root) {
    const info = await api('/api/info');
    let stored = '';
    try { stored = localStorage.getItem('color-scheme') || ''; } catch { /* default */ }
    const sys = matchMedia('(prefers-color-scheme: dark)');
    const sysName = () => sys.matches ? 'dark' : 'light';
    root.innerHTML = `
      <header class="page-head"><div><h1 id="h-settings">Settings &amp; about</h1></div></header>
      <div class="grid wide">
        <section class="card" aria-labelledby="stLookH"><h2 id="stLookH">Appearance</h2>
          <div class="field mt-4"><span class="label" id="stSchemeL">Colour scheme</span>
            <div class="segmented" role="radiogroup" aria-labelledby="stSchemeL">
              <label><input type="radio" name="scheme" value="" ${!stored ? 'checked' : ''}>System <span class="muted" id="stSys">(${sysName()})</span></label>
              <label><input type="radio" name="scheme" value="light" ${stored === 'light' ? 'checked' : ''}>Light</label>
              <label><input type="radio" name="scheme" value="dark" ${stored === 'dark' ? 'checked' : ''}>Dark</label>
            </div>
            <span class="hint">The dashboard gauges keep their own layout colours, made for the car's screen.</span></div>
        </section>
        <section class="card" aria-labelledby="stCarH"><h2 id="stCarH">Your car</h2>
          <p class="hint mt-2">The estimated gear and the fuel estimate need these. They stay in this PC's settings.</p>
          <form id="carForm" class="stack mt-4">
            <div class="field"><label for="carName">Name <span class="muted">(optional, shown in reports)</span></label>
              <input id="carName" maxlength="80" placeholder="e.g. 1.2 petrol hatchback"></div>
            <div class="form-row">
              <div class="field"><label for="carDisp">Engine size (litres)</label><input id="carDisp" type="number" step="0.001" min="0.3" max="8" placeholder="e.g. 1.2"></div>
              <div class="field"><label for="carFuel">Fuel</label><select id="carFuel"></select></div>
            </div>
            <div class="field"><label for="carGears">Gear ratios: km/h at 1000 rpm in each gear, first gear first</label>
              <div class="row" style="flex-wrap:nowrap"><input id="carGears" placeholder="e.g. 7.2 13.6 20.2 28.3 34.0" spellcheck="false">
                <button type="button" id="carMeasure">${icon('refresh')}Measure from my drives</button></div>
              <span class="hint" id="carMeasureOut">Measuring looks for the speed-to-rpm ratios you drive at most, so a few drives through all gears are needed.</span></div>
            <div class="row"><button type="submit" class="primary">Save</button><span class="hint" id="carSaved"></span></div>
          </form>
        </section>
        <section class="card" aria-labelledby="stDataH"><h2 id="stDataH">Your data</h2>
          <dl class="kv mt-4"><dt>Data folder</dt><dd class="mono">${esc(info.data)}</dd><dt>Layouts</dt><dd class="mono">${esc(info.layouts)}</dd></dl>
          <p class="hint mt-4">Recordings, layouts and pairing keys stay on this PC. Nothing is sent to the internet; the update check only asks GitHub for the latest release.</p>
        </section>
        <section class="card" aria-labelledby="stKeysH"><h2 id="stKeysH">Keyboard</h2>
          <dl class="kv mt-4">
            <dt><kbd>←</kbd> <kbd>→</kbd></dt><dd>Previous / next dashboard page</dd>
            <dt><kbd>Space</kbd></dt><dd>Play / pause a replay</dd>
            <dt><kbd>[</kbd> <kbd>]</kbd></dt><dd>Back / forward 10 seconds</dd>
            <dt><kbd>M</kbd> <kbd>Shift</kbd>+<kbd>M</kbd></dt><dd>Next / previous mark</dd>
            <dt>Editing</dt><dd>Arrows nudge a widget, <kbd>Shift</kbd> moves a grid step, <kbd>Delete</kbd> removes it</dd>
          </dl>
        </section>
        <section class="card" aria-labelledby="stAboutH"><h2 id="stAboutH">About</h2>
          <dl class="kv mt-4"><dt>Version</dt><dd>OBD Listener ${esc(info.version)}</dd>
            <dt>Running on</dt><dd>${esc(info.os)} · ${info.runtime ? esc(info.runtime) : 'Python ' + esc(info.python)}${info.frozen ? ' (packaged)' : ''}</dd></dl>
          <p class="hint mt-4">An OBD-II dashboard, recorder and diagnosis helper for ELM327 adapters. It reads standard OBD data only; it never writes to the car except when you clear codes.</p>
        </section>
        <section class="card" aria-labelledby="stUpdH"><h2 id="stUpdH">Updates</h2>
          <p class="mt-4">You have <b>${esc(info.version)}</b>. Updates are never downloaded or installed by themselves.</p>
          <div class="row mt-4"><button type="button" id="btnUpdCheck">${icon('refresh')}Check for updates</button></div>
          <div id="updOut" class="mt-4" aria-live="polite"></div>
          <label class="mt-4 check"><input type="checkbox" id="updAuto" ${autoCheck() ? 'checked' : ''}> Look for a new version once a day and show a note in the sidebar</label>
        </section>
      </div>`;
    root.onchange = e => {
      if (e.target.name === 'scheme') setScheme(e.target.value);
      if (e.target.id === 'updAuto') setAutoCheck(e.target.checked);
    };
    // your car: gear ratios and engine data for the derived channels
    const car = await api('/api/vehicle');
    if (!car.error) {
      const v = car.vehicle;
      $('#carName').value = v.name || '';
      $('#carDisp').value = v.displacement_l ?? '';
      $('#carFuel').innerHTML = car.fuels.map(f => `<option value="${esc(f.id)}" ${f.id === v.fuel ? 'selected' : ''}>${esc(f.label)}</option>`).join('');
      $('#carGears').value = (v.gears || []).join(' ');
    }
    $('#carMeasure').onclick = async e => {
      const b = e.currentTarget, o = $('#carMeasureOut');
      b.disabled = true; o.textContent = 'Reading your drives…';
      const r = await post('/api/vehicle/measure');
      b.disabled = false;
      if (r.error) { o.textContent = r.error; return; }
      if (!r.gears.length) { o.textContent = 'Not enough steady driving yet to tell the gears apart. Record a few drives that use every gear.'; return; }
      $('#carGears').value = r.gears.join(' ');
      o.textContent = `Found ${r.gears.length} gears in ${r.drives} drives. Check them, then Save.`;
    };
    $('#carForm').onsubmit = async e => {
      e.preventDefault();
      const gears = $('#carGears').value.split(/[\s,;]+/).map(Number).filter(x => x > 0);
      const disp = parseFloat($('#carDisp').value);
      const r = await post('/api/vehicle', {name: $('#carName').value, gears, fuel: $('#carFuel').value,
        displacement_l: Number.isFinite(disp) ? disp : null});
      if (r.error) return toast(r.error, 'bad');
      $('#carGears').value = r.saved.gears.join(' ');
      $('#carSaved').textContent = 'Saved. The gear and fuel estimate use these from now on.';
    };
    const out = $('#updOut', root);
    const btn = $('#btnUpdCheck', root);
    let release = null;
    btn.onclick = async () => {
      btn.disabled = true;
      out.innerHTML = '<p class="hint">Checking GitHub…</p>';
      try {
        const r = await check();
        release = r.release || null;
        out.innerHTML = updateHtml(r);
      } catch {
        out.innerHTML = notice('bad', 'alert', "Couldn't check for updates. Is this PC online?");
      } finally { btn.disabled = false; }
    };
    out.onclick = async e => {
      const b = e.target.closest('button');
      if (!b) return;
      if (b.id === 'btnUpdDownload') {
        b.disabled = true;
        b.lastChild.textContent = 'Downloading…';
        const timer = setInterval(async () => {
          const pr = await api('/api/update/progress').catch(() => null);
          if (pr?.total) b.lastChild.textContent = `Downloading… ${Math.min(100, Math.floor(pr.bytes * 100 / pr.total))} %`;
        }, 700);
        const r = await post('/api/update/download').finally(() => clearInterval(timer));
        if (r.error) {
          b.disabled = false;
          b.lastChild.textContent = `Download ${release?.version || ''}`;
          toast(r.error, 'bad', 8000);
          return;
        }
        out.innerHTML = notice('ok', 'check', `<p><b>Downloaded ${esc(r.version)}</b> and checked its SHA-256.</p>
          <p class="mono">${esc(r.saved)}</p>
          <p>Close OBD Listener (its console window, or Ctrl+C there), then run the new exe. Your drives, layouts and pairings are kept.</p>`) +
          `<div class="row mt-4"><button type="button" id="btnUpdReveal" data-path="${esc(r.saved)}">Show in folder</button></div>`;
      } else if (b.id === 'btnUpdReveal') {
        const r = await post('/api/update/reveal', {path: b.dataset.path});
        if (r.error) toast(r.error, 'bad');
      }
    };
    const onSys = () => { const el = $('#stSys'); if (el) el.textContent = `(${sysName()})`; };
    sys.addEventListener('change', onSys);
    return () => sys.removeEventListener('change', onSys);
  },
};

const notice = (kind, ic, html) => `<div class="notice ${kind}">${icon(ic)}<div>${html}</div></div>`;

function updateHtml(r) {
  const page = `<a href="${esc(r.page)}" target="_blank" rel="noopener">release page</a>`;
  if (r.error) return notice('bad', 'alert', `<p>${esc(r.error)}</p><p>You can also look on the ${page}.</p>`);
  if (!r.newer) return notice('ok', 'check', `<p>You're up to date. The latest release is ${esc(r.latest)}.</p>`);
  const rel = r.release;
  const notes = rel.notes ? `<details class="mt-4" open><summary>What's new in ${esc(rel.version)}</summary><div class="update-notes">${esc(rel.notes)}</div></details>` : '';
  const dl = rel.file
    ? `<div class="row mt-4"><button type="button" class="primary" id="btnUpdDownload">${icon('download')}<span>Download ${esc(rel.version)}</span></button>
         <span class="hint">${esc(rel.file)}${rel.size ? ` · ${fmtBytes(rel.size)}` : ''}, saved to Downloads after its checksum is checked</span></div>`
    : `<p class="mt-4">This release has no Windows exe; see the ${page}.</p>`;
  return notice('info', 'download', `<p><b>${esc(rel.version)} is available</b> (you have ${esc(r.current)}).</p>`) + notes + dl;
}
