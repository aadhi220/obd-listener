// Drives: every recording on this PC (head-unit drives sent by the phone, dashboard recordings, imports).
import {$, api, esc, fmtMin, fmtNum, icon} from '../lib/ui.js';
import {FOLDERS, driveHref, fileOf, folderOf, o2Badge, play, titleOf} from '../lib/drives.js';

const F = {q: '', folder: 'all'};

export default {
  async show(root) {
    root.innerHTML = `
      <header class="page-head">
        <div><h1 id="h-drives">Drives</h1><p>Every recording on this PC. Play one on the dashboard, or open it to see what happened.</p></div>
        <div class="actions"><button type="button" id="dvRefresh">${icon('refresh')}Refresh</button></div>
      </header>
      <div class="kpis" id="dvKpis"></div>
      <div class="toolbar">
        <input class="search" type="search" id="dvQ" placeholder="Search by date or file name" aria-label="Search drives" value="${esc(F.q)}">
        <div class="segmented" role="radiogroup" aria-label="Where the recording came from">
          ${[['all', 'All'], ...FOLDERS.map(([, l]) => [l, l])].map(([v, l]) =>
            `<label><input type="radio" name="dvFolder" value="${esc(v)}" ${F.folder === v ? 'checked' : ''}>${esc(l)}</label>`).join('')}
        </div>
      </div>
      <div id="dvList"><div class="empty"><span class="spinner"></span><p>Reading recordings…</p></div></div>`;
    let data = null;
    const load = async () => { data = await api('/api/drives'); paint(); };
    const paint = () => {
      if (data.error) { $('#dvList').innerHTML = `<div class="notice bad">${icon('alert')}<p>${esc(data.error)}</p></div>`; return; }
      const all = data.drives;
      const dated = all.filter(d => d.start);
      const kpi = (label, value, sub = '') => `<div class="card stat"><span class="label">${label}</span><span class="value">${value}</span><span class="sub">${sub}</span></div>`;
      $('#dvKpis').innerHTML = kpi('Recordings', all.length, `${all.filter(d => folderOf(d.name) === 'Head unit').length} from the head unit`) +
        kpi('Time recorded', fmtMin(all.reduce((s, d) => s + (d.dur || 0), 0))) +
        kpi('Distance', `${fmtNum(all.reduce((s, d) => s + (d.km || 0), 0), 0)}<small>km</small>`) +
        kpi('Latest drive', dated.length ? titleOf(dated.toSorted((a, b) => b.start - a.start)[0]).split(',')[0] : '–');
      const q = F.q.toLowerCase();
      const rows = all.filter(d => (F.folder === 'all' || folderOf(d.name) === F.folder) &&
        (!q || d.name.toLowerCase().includes(q) || titleOf(d).toLowerCase().includes(q)))
        .toSorted((a, b) => (b.start || b.mtime) - (a.start || a.mtime));
      if (!all.length) {
        $('#dvList').innerHTML = `<div class="empty">${icon('history')}<h2>No recordings yet</h2>
          <p>Press <b>Record</b> on the dashboard, or pair your phone so it sends the head unit's drives here.</p>
          <div class="row"><a class="btn" href="#/">Open the dashboard</a><a class="btn primary" href="#/sync">Pair a phone</a></div></div>`;
        return;
      }
      if (!rows.length) { $('#dvList').innerHTML = `<div class="empty"><p>No recordings match.</p></div>`; return; }
      $('#dvList').innerHTML = `<div class="table-wrap" role="region" aria-labelledby="dvCap" tabindex="0">
        <table class="stackable"><caption id="dvCap" class="sr-only">Recordings</caption>
        <thead><tr><th scope="col">Drive</th><th scope="col" class="num">Length</th><th scope="col" class="num">Distance</th>
          <th scope="col" class="num">Top speed</th><th scope="col">O2 sensor</th><th scope="col" class="num">Fault mode</th>
          <th scope="col">Events</th><th scope="col">Source</th><th scope="col"><span class="sr-only">Actions</span></th></tr></thead>
        <tbody>${rows.map(d => d.error ? `<tr><th scope="row"><span class="drive-name">${esc(fileOf(d.name))}<small>${esc(d.error)}</small></span></th>
            <td colspan="7" class="muted">Could not be read</td><td></td></tr>` : `<tr>
          <th scope="row"><a class="drive-name" href="${driveHref(d.name)}">${esc(titleOf(d))}<small>${esc(fileOf(d.name))}${data.playing === d.name ? ' · playing' : ''}</small></a></th>
          <td class="num" data-label="Length">${fmtMin(d.dur)}</td>
          <td class="num" data-label="Distance">${d.km >= 0.1 ? `${fmtNum(d.km, 1)} km` : '<span class="muted">parked</span>'}</td>
          <td class="num" data-label="Top speed">${d.max_speed ? `${d.max_speed} km/h` : '<span class="muted">–</span>'}</td>
          <td data-label="O2 sensor">${o2Badge(d.o2_dead)}</td>
          <td class="num" data-label="Fault mode">${d.fault === null || d.fault === undefined ? '<span class="muted">–</span>' : `${d.fault}%`}</td>
          <td data-label="Events"><span class="chips">${d.clears?.length ? `<span class="badge accent" title="Trouble codes were cleared during this drive">codes cleared</span>` : ''}${d.stalls ? `<span class="badge bad">${d.stalls} stall${d.stalls > 1 ? 's' : ''}</span>` : ''}${d.marks ? `<span class="badge accent">${icon('flag')}${d.marks}</span>` : ''}${d.mil ? '<span class="badge warn">MIL on</span>' : ''}${!d.stalls && !d.marks && !d.mil && !d.clears?.length ? '<span class="muted">–</span>' : ''}</span></td>
          <td data-label="Source">${esc(folderOf(d.name))}</td>
          <td class="actions"><button type="button" class="sm" data-play="${esc(d.name)}">${icon('play')}Play</button></td></tr>`).join('')}</tbody></table></div>`;
    };
    root.oninput = e => { if (e.target.id === 'dvQ') { F.q = e.target.value; data && paint(); } };
    root.onchange = e => { if (e.target.name === 'dvFolder') { F.folder = e.target.value; data && paint(); } };
    root.onclick = e => {
      const p = e.target.closest('[data-play]'); if (p) play(p.dataset.play);
      if (e.target.closest('#dvRefresh')) load();
    };
    await load();
  },
};
