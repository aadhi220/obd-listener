// One drive: what happened, as charts on a shared time axis, with play / download / remove.
import {$, api, confirmBox, esc, fmtDur, fmtMin, fmtNum, icon, post, toast} from '../lib/ui.js';
import {timeChart} from '../lib/chart.js';
import {clearHow, clearWhat, fileOf, folderOf, o2Badge, play, titleOf} from '../lib/drives.js';

export default {
  async show(root, name) {
    root.innerHTML = `<a class="back" href="#/drives">${icon('back')}Drives</a><div id="dvd"><div class="empty"><span class="spinner"></span><p>Reading the recording…</p></div></div>`;
    const [list, ov] = await Promise.all([api('/api/drives'), api(`/api/drives/overview?name=${encodeURIComponent(name)}`)]);
    const d = (list.drives || []).find(x => x.name === name);
    if (!d || ov.error) {
      $('#dvd').innerHTML = `<div class="notice bad">${icon('alert')}<p>${esc(ov.error || 'This recording is no longer here.')}</p></div>`;
      return;
    }
    const clock = ov.wall ? t => new Date((ov.t0 + t) * 1000).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'}) : fmtDur;
    const tipClock = ov.wall ? t => new Date((ov.t0 + t) * 1000).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit', second: '2-digit'}) : fmtDur;
    const step = ov.dur / ov.buckets, pts = arr => arr.map((v, i) => [i * step + step / 2, v]);
    const has = c => ov.series[c].some(v => v !== null);
    const kv = (k, v) => `<dt>${k}</dt><dd>${v}</dd>`;
    $('#dvd').innerHTML = `
      <header class="page-head">
        <div><h1 id="h-drive">${esc(titleOf(d))}</h1><p>${esc(folderOf(d.name))} · <span class="mono">${esc(fileOf(d.name))}</span></p></div>
        <div class="actions">
          <button type="button" class="primary" id="dvPlay">${icon('play')}Play on dashboard</button>
          <a class="btn" href="/api/drives/file?name=${encodeURIComponent(name)}" download>${icon('download')}Download CSV</a>
          <button type="button" class="danger" id="dvTrash">${icon('trash')}Remove</button>
        </div>
      </header>
      <div class="kpis">
        <div class="card stat"><span class="label">Length</span><span class="value">${fmtMin(d.dur)}</span><span class="sub">${d.warm_min} min with a warm engine</span></div>
        <div class="card stat"><span class="label">Distance</span><span class="value">${fmtNum(d.km, 1)}<small>km</small></span><span class="sub">top speed ${d.max_speed} km/h</span></div>
        <div class="card stat"><span class="label">Upstream O2 sensor</span><span class="value">${d.o2_dead ?? '–'}<small>% not switching</small></span><span class="sub">${o2Badge(d.o2_dead)}</span></div>
        <div class="card stat"><span class="label">Events</span><span class="value">${d.stalls}<small>stall${d.stalls === 1 ? '' : 's'}</small></span><span class="sub">${d.marks} mark${d.marks === 1 ? '' : 's'} pressed${d.mil ? ' · check-engine light on' : ''}${ov.clears?.length ? ` · codes cleared ${ov.clears.length > 1 ? ov.clears.length + ' times' : 'once'}` : ''}</span></div>
      </div>
      <section class="card" aria-labelledby="dvChartsH">
        <div class="card-head"><h2 id="dvChartsH">Timeline</h2>
          <div class="legend"><span class="box" style="--c:var(--bad)">Fuel open loop (fault)</span><span class="box" style="--c:var(--ok)">Closed loop</span><span style="--c:var(--ink-2)">Mark</span><span style="--c:var(--bad)">Stall</span>${ov.clears?.length ? '<span style="--c:var(--accent)">Codes cleared</span>' : ''}</div></div>
        <div class="chart-stack" id="dvCharts"></div>
      </section>
      ${ov.clears?.length ? `<section class="card mt-4" aria-labelledby="dvClrH"><h2 id="dvClrH">Trouble codes cleared</h2>
        <ul class="plain codes mt-4">${ov.clears.map(c => `<li class="code"><span class="id">${esc(c.when ? c.when.split(' ').at(-1) : `+${fmtDur(c.t)}`)}</span>
          <p>${esc(clearWhat(c))}<br><span class="hint">${esc(clearHow(c))}</span></p><span class="badge accent">cleared</span></li>`).join('')}</ul>
        <p class="hint mt-2">Clearing erases the stored codes, the freeze frame and the self-test results. A fault that is still there sets its code again.</p></section>` : ''}
      <section class="card mt-4" aria-labelledby="dvInfoH"><h2 id="dvInfoH">Recording</h2>
        <dl class="kv mt-4">${kv('Highest rpm', fmtNum(d.max_rpm))}${kv('Hottest coolant', d.coolant_max !== null ? `${d.coolant_max} °C` : '–')}
          ${kv('Fuel system', d.closed === null ? 'not recorded' : `${d.closed}% closed loop, ${d.fault}% open loop (fault)`)}
          ${kv('Channels', d.channels.map(c => `<code>${esc(c)}</code>`).join(' '))}${kv('File size', `${fmtNum(d.size / 1024)} KB`)}</dl></section>`;

    const host = $('#dvCharts');
    const band = ov.fuel.filter(b => b[2] === 'fault' || b[2] === 'closed');
    const charts = [];
    const add = (title, opts) => {
      const t = document.createElement('div'); t.className = 'chart-title'; t.innerHTML = `<span>${title}</span>`;
      const c = document.createElement('div'); host.append(t, c);
      charts.push(timeChart(c, {xMax: ov.dur, xFmt: clock, tipFmt: tipClock, bands: band, marks: ov.marks, stalls: ov.stalls, clears: (ov.clears || []).map(c => c.t),
        label: title, ...opts}));
    };
    if (has('speed')) add('Speed (km/h)', {height: 120, yMin: 0, series: [{name: 'Speed', cls: 's1', unit: 'km/h', decimals: 0, area: true, points: pts(ov.series.speed)}]});
    if (has('rpm')) add('Engine speed (rpm)', {height: 120, yMin: 0, series: [{name: 'RPM', cls: 's2', unit: 'rpm', decimals: 0, points: pts(ov.series.rpm)}]});
    if (has('o2_b1s1')) add('Upstream O2 sensor (V): the band between the lines shows how much it switched', {height: 150, yMin: 0, yMax: 1,
      yFmt: v => v.toFixed(1), series: [{name: 'O2 high', cls: 's3', unit: 'V', decimals: 2, points: pts(ov.series.o2_b1s1)},
        {name: 'O2 low', cls: 's1', unit: 'V', decimals: 2, points: pts(ov.o2_low)}]});
    if (has('coolant')) add('Coolant (°C)', {height: 100, series: [{name: 'Coolant', cls: 's2', unit: '°C', decimals: 0, points: pts(ov.series.coolant)}]});
    if (!host.children.length) host.innerHTML = '<p class="hint">This recording has no speed, rpm or O2 data to chart.</p>';

    $('#dvPlay').onclick = () => play(name);
    $('#dvTrash').onclick = async () => {
      if (!(await confirmBox('Remove this recording?', `${fileOf(name)} moves to the reports/.trash folder on this PC. You can move it back from there.`, 'Remove'))) return;
      const j = await post('/api/drives/delete', {name});
      if (j.error) return toast(j.error, 'bad');
      toast(`Moved to ${j.moved}.`);
      location.hash = '#/drives';
    };
    return () => charts.forEach(c => c.destroy());
  },
};
