// Car health: trends across every recording. Upstream O2 sensor activity, fuel-system mode, idle quality, stalls
// and fuel trims, with the worst drive and a stall shown close up. Prints as a report for a mechanic.
import {$, api, esc, fmtDur, icon} from '../lib/ui.js';
import {bars, columns, timeChart} from '../lib/chart.js';
import {clearHow, clearWhat, driveHref} from '../lib/drives.js';

export default {
  async show(root) {
    root.innerHTML = `
      <header class="page-head">
        <div><h1 id="h-health">Car health</h1><p>Patterns across all your recordings. Built from the car's own sensor data; it points a mechanic where to look, it is not a diagnosis.</p></div>
        <div class="actions"><button type="button" id="hlPrint">${icon('print')}Print or save as PDF</button></div>
      </header>
      <div id="hlBody"><div class="empty"><span class="spinner"></span><p>Analysing recordings… this takes a few seconds the first time.</p></div></div>`;
    $('#hlPrint').onclick = () => print();
    const D = await api('/api/health');
    const b = $('#hlBody'), charts = [];
    if (D.error) { b.innerHTML = `<div class="notice bad">${icon('alert')}<p>${esc(D.error)}</p></div>`; return; }
    if (!D.drives.length && !D.health.length) {
      b.innerHTML = `<div class="empty">${icon('pulse')}<h2>Not enough data yet</h2><p>Record a few drives (at least two minutes with a warm engine) and this page fills in.</p><a class="btn" href="#/drives">Go to drives</a></div>`;
      return;
    }
    const latest = D.health.at(-1), first = D.health[0];
    const idleF = D.idle.fault, idleC = D.idle.closed;
    const findings = [];
    if (latest && latest.dead >= 30) findings.push(['bad', `The upstream O2 sensor signal was flat (not switching) for <b>${latest.dead}%</b> of warm running time on ${esc(latest.day)}. The engine computer then runs in open loop (fault) and stops correcting the mixture.`]);
    else if (latest && latest.dead >= 10) findings.push(['warn', `The upstream O2 sensor was not switching for ${latest.dead}% of warm running time on ${esc(latest.day)}. A healthy sensor switches almost all the time once warm.`]);
    else if (latest) findings.push(['ok', `The upstream O2 sensor switched normally on ${esc(latest.day)} (${latest.dead}% flat).`]);
    if (first && latest && D.health.length > 2 && latest.dead - first.dead >= 20) findings.push(['warn', `It is getting worse: ${first.dead}% flat on ${esc(first.day)}, ${latest.dead}% on ${esc(latest.day)}.`]);
    const clears = D.clears || [];
    if (clears.length) findings.push(['warn', `Trouble codes were cleared <b>${clears.length}</b> time${clears.length > 1 ? 's' : ''} (last ${esc(clears.at(-1).when || '')}). Clearing erases the freeze frame and the self-test results; a fault that is still there sets its code again.`]);
    if (D.stalls.length) findings.push(['bad', `The engine stopped by itself <b>${D.stalls.length}</b> time${D.stalls.length > 1 ? 's' : ''} with the ignition still on.`]);
    if (idleF && idleC && idleF.sd > idleC.sd * 1.5) findings.push(['warn', `Idle is rougher in fault mode: ${idleF.rpm} ± ${idleF.sd} rpm, against ${idleC.rpm} ± ${idleC.sd} rpm while the sensor works.`]);
    if (D.stft) findings.push([Math.abs(D.stft.mean) > 10 ? 'warn' : 'ok', `Short-term fuel trim averages ${D.stft.mean > 0 ? '+' : ''}${D.stft.mean}% while the sensor works (${Math.abs(D.stft.mean) > 10 ? 'the mixture needs a large correction' : 'no sign of a big air leak or fuel delivery problem'}).`]);

    const stat = (label, value, sub) => `<div class="card stat"><span class="label">${label}</span><span class="value">${value}</span><span class="sub">${sub}</span></div>`;
    b.innerHTML = `
      <div class="stack">${findings.map(([k, t]) => `<div class="notice ${k}">${icon(k === 'ok' ? 'check' : 'alert')}<p>${t}</p></div>`).join('')}</div>
      <div class="kpis mt-6">
        ${stat('Upstream O2, latest day', latest ? `${latest.dead}<small>% flat</small>` : '–', latest ? `${esc(latest.day)} · ${latest.minutes} warm min` : 'no warm running yet')}
        ${stat('Stalls', D.stalls.length, D.stalls.length ? `latest ${esc(D.stalls.at(-1).when)}` : 'none recorded')}
        ${stat('Idle, fault mode', idleF ? `${idleF.rpm}<small>± ${idleF.sd} rpm</small>` : '–', idleF ? `lowest ${idleF.min} rpm` : 'not seen')}
        ${stat('Idle, sensor working', idleC ? `${idleC.rpm}<small>± ${idleC.sd} rpm</small>` : '–', idleC ? `lowest ${idleC.min} rpm` : 'not seen')}
      </div>
      <div class="grid wide">
        <section class="card" aria-labelledby="hlTrendH"><div class="card-head"><h2 id="hlTrendH">O2 sensor flat, by day</h2><p>Share of warm running time with no switching</p></div><div id="hlTrend"></div></section>
        <section class="card" aria-labelledby="hlWhereH"><div class="card-head"><h2 id="hlWhereH">When it drops out</h2><p>Flat share by road speed (recent drives)</p></div><div id="hlWhere"></div>
          <p class="hint mt-4">A circuit problem (wiring, connector) tends to come and go with vibration; a worn sensor tends to be flat everywhere.</p></section>
      </div>
      ${D.o2drive ? `<section class="card mt-4" aria-labelledby="hlDriveH"><div class="card-head"><div><h2 id="hlDriveH">The drive with the most fault mode</h2>
        <p>${esc(D.o2drive.start)} · ${fmtDur(D.o2drive.dur)} · <a href="${driveHref(D.o2drive.name)}">open drive</a></p></div>
        <div class="legend"><span style="--c:var(--series-3)">O2 sensor</span><span class="box" style="--c:var(--bad)">Open loop (fault)</span><span class="box" style="--c:var(--ok)">Closed loop</span></div></div>
        <div class="chart-stack"><div class="chart-title">Upstream O2 (V)</div><div id="hlO2"></div>
          ${D.o2drive.series.speed.some(p => p[1] > 0) ? '<div class="chart-title">Speed (km/h)</div><div id="hlSpd"></div>' : '<p class="hint">The car was parked for this whole recording.</p>'}</div></section>` : ''}
      <div class="grid wide mt-4">
        ${D.dip ? `<section class="card" aria-labelledby="hlDipH"><div class="card-head"><div><h2 id="hlDipH">The moment it drops out</h2><p>One minute from ${esc(D.dip.start)} · <a href="${driveHref(D.dip.name)}">open drive</a></p></div></div>
          <div class="chart-stack"><div class="chart-title">Upstream O2 (V)</div><div id="hlDip"></div><div class="chart-title">Short-term fuel trim (%)</div><div id="hlDipTrim"></div></div></section>` : ''}
        ${D.stall ? `<section class="card" aria-labelledby="hlStallH"><div class="card-head"><div><h2 id="hlStallH">A stall, up close</h2><p>The minute before the engine stopped at ${esc(D.stall.at)} · <a href="${driveHref(D.stall.name)}">open drive</a></p></div></div>
          <div class="chart-stack"><div class="chart-title">Engine speed (rpm)</div><div id="hlStRpm"></div><div class="chart-title">Manifold pressure (kPa)</div><div id="hlStMap"></div></div></section>` : ''}
      </div>
      <section class="card mt-4" aria-labelledby="hlDrivesH"><div class="card-head"><h2 id="hlDrivesH">Drives in this report</h2><p>Longer than 2 minutes</p></div>
        <div class="table-wrap" tabindex="0" role="region" aria-labelledby="hlDrivesH"><table class="stackable"><thead><tr><th scope="col">Drive</th><th scope="col" class="num">Minutes</th><th scope="col" class="num">km</th>
          <th scope="col" class="num">Closed loop</th><th scope="col" class="num">Fault mode</th><th scope="col" class="num">O2 flat</th><th scope="col">MIL</th></tr></thead>
          <tbody>${D.drives.toReversed().map(d => `<tr><th scope="row"><a class="drive-name" href="${driveHref(d.name)}">${esc(d.start)}</a></th>
            <td class="num" data-label="Minutes">${d.min}</td><td class="num" data-label="km">${d.km}</td><td class="num" data-label="Closed loop">${d.closed}%</td>
            <td class="num" data-label="Fault mode">${d.fault}%</td><td class="num" data-label="O2 flat">${d.dead ?? '–'}${d.dead !== null ? '%' : ''}</td>
            <td data-label="MIL">${d.mil ? '<span class="badge warn">on</span>' : '<span class="muted">off</span>'}</td></tr>`).join('')}</tbody></table></div></section>
      ${clears.length ? `<section class="card mt-4" aria-labelledby="hlClrH"><h2 id="hlClrH">Trouble codes cleared</h2><div class="table-wrap mt-4"><table class="stackable"><thead><tr><th scope="col">When</th><th scope="col">What</th><th scope="col">How</th></tr></thead>
        <tbody>${clears.toReversed().map(c => `<tr><td data-label="When">${c.drive ? `<a href="${driveHref(c.drive)}">${esc(c.when || '')}</a>` : esc(c.when || '')}</td><td data-label="What">${esc(clearWhat(c))}</td><td data-label="How">${esc(clearHow(c))}</td></tr>`).join('')}</tbody></table></div></section>` : ''}
      ${D.stalls.length || D.dips.length ? `<div class="grid wide mt-4">
        ${D.stalls.length ? `<section class="card" aria-labelledby="hlStallsH"><h2 id="hlStallsH">Stalls</h2><div class="table-wrap mt-4"><table><thead><tr><th scope="col">When</th><th scope="col" class="num">Coolant</th><th scope="col">Fuel mode before</th></tr></thead>
          <tbody>${D.stalls.map(s => `<tr><td><a href="${driveHref(s.name)}">${esc(s.when)}</a></td><td class="num">${s.coolant ?? '–'} °C</td><td>${esc(s.fuel)}</td></tr>`).join('')}</tbody></table></div></section>` : ''}
        ${D.dips.length ? `<section class="card" aria-labelledby="hlDipsH"><h2 id="hlDipsH">Near-stalls at idle</h2><p class="hint mt-2">Warm idle dipping below 560 rpm</p><div class="table-wrap mt-4"><table><thead><tr><th scope="col">When</th><th scope="col" class="num">rpm</th><th scope="col">Fuel mode</th></tr></thead>
          <tbody>${D.dips.slice(0, 40).map(s => `<tr><td>${esc(s.when)}</td><td class="num">${s.rpm}</td><td>${esc(s.fuel)}</td></tr>`).join('')}</tbody></table></div></section>` : ''}
      </div>` : ''}
      <p class="hint mt-6">Generated ${esc(D.generated)}. "Flat" means the upstream O2 voltage moved less than 0.08 V in a 10 s window with the engine running and the coolant at 75 °C or more.</p>`;

    charts.push(columns($('#hlTrend'), D.health.map(h => ({label: h.day.slice(5), value: h.dead,
      tip: `<b>${esc(h.day)}</b>${h.dead}% flat<br>${h.minutes} warm minutes`})), {label: 'O2 sensor flat share by day'}));
    bars($('#hlWhere'), [{label: 'Stopped (idle)', value: D.by.idle}, {label: '2–30 km/h', value: D.by.slow},
      {label: '30–60 km/h', value: D.by.mid}, {label: '60+ km/h', value: D.by.fast}]);
    const clockFrom = start => t => fmtDur(t);
    const band = f => f.filter(x => x[2] === 'fault' || x[2] === 'closed');
    if (D.o2drive) {
      const o = D.o2drive, bnd = band(o.fuel);
      charts.push(timeChart($('#hlO2'), {height: 150, xMax: o.dur, xFmt: clockFrom(), yMin: 0, yMax: 1, yFmt: v => v.toFixed(1), bands: bnd, label: 'O2 voltage over the drive',
        series: [{name: 'O2', cls: 's3', unit: 'V', decimals: 2, points: o.series.o2_b1s1}]}));
      if ($('#hlSpd')) charts.push(timeChart($('#hlSpd'), {height: 90, xMax: o.dur, xFmt: clockFrom(), yMin: 0, bands: bnd, label: 'Speed over the drive',
        series: [{name: 'Speed', cls: 's1', unit: 'km/h', decimals: 0, area: true, points: o.series.speed}]}));
    }
    if (D.dip) {
      const bnd = band(D.dip.fuel);
      charts.push(timeChart($('#hlDip'), {height: 130, xMax: 60, xFmt: t => `${Math.round(t)} s`, yMin: 0, yMax: 1, yFmt: v => v.toFixed(1), bands: bnd, label: 'O2 voltage as it drops out',
        series: [{name: 'O2', cls: 's3', unit: 'V', decimals: 2, points: D.dip.series.o2_b1s1}]}));
      charts.push(timeChart($('#hlDipTrim'), {height: 90, xMax: 60, xFmt: t => `${Math.round(t)} s`, bands: bnd, label: 'Fuel trim as it drops out',
        series: [{name: 'Short-term trim', cls: 's2', unit: '%', decimals: 1, points: D.dip.series.stft}]}));
    }
    if (D.stall) {
      const s = D.stall, sh = a => a.map(p => [p[0] - s.pre, p[1]]), bnd = band(s.fuel).map(x => [x[0] - s.pre, x[1] - s.pre, x[2]]);
      const xf = t => `${Math.round(t)} s`;
      charts.push(timeChart($('#hlStRpm'), {height: 130, xMin: -s.pre, xMax: 8, xFmt: xf, yMin: 0, bands: bnd, stalls: [0], label: 'Engine speed before the stall',
        series: [{name: 'RPM', cls: 's2', unit: 'rpm', decimals: 0, points: sh(s.series.rpm)}]}));
      charts.push(timeChart($('#hlStMap'), {height: 90, xMin: -s.pre, xMax: 8, xFmt: xf, bands: bnd, stalls: [0], label: 'Manifold pressure before the stall',
        series: [{name: 'MAP', cls: 's1', unit: 'kPa', decimals: 0, points: sh(s.series.map)}]}));
    }
    return () => charts.forEach(c => c.destroy?.());
  },
};
