// Diagnostics: trouble codes with plain descriptions, the check-engine light, readiness monitors, the freeze
// frame and the ECU's own on-board test results. Reading is harmless; clearing asks first.
import {$, api, confirmBox, esc, icon, post, toast} from '../lib/ui.js';
import {describeDtc} from '../lib/dtc.js';
import {clearHow, clearWhat, driveHref} from '../lib/drives.js';
import {describe, live} from '../lib/live.js';

let last = null;  // keep the last read while switching pages

export default {
  async show(root) {
    root.innerHTML = `
      <header class="page-head">
        <div><h1 id="h-diagnostics">Diagnostics</h1><p>What the engine computer has stored: trouble codes, readiness and the conditions when a code was set.</p></div>
        <div class="actions"><button type="button" class="primary" id="dgRead">${icon('refresh')}Read from the car</button></div>
      </header>
      <div id="dgBody"></div>
      <section class="card mt-6" aria-labelledby="dgHistH"><div class="card-head"><div><h2 id="dgHistH">Clear history</h2>
        <p>Every time the trouble codes were cleared: from this app, or found in your recordings when another tool cleared them.</p></div></div>
        <div id="dgHist"><p class="hint">Reading recordings…</p></div></section>`;
    const history = async () => {
      const j = await api('/api/clears');
      const list = j.clears || [];
      $('#dgHist').innerHTML = list.length ? `<ul class="plain codes">${list.map(c => `<li class="code">
          <span class="id">${esc(c.when || 'unknown time')}</span>
          <p>${esc(clearWhat(c))}<br><span class="hint">${esc(clearHow(c))}${c.drive ? ` · <a href="${driveHref(c.drive)}">open drive</a>` : ''}</span></p>
          <span class="badge accent">cleared</span></li>`).join('')}</ul>`
        : '<p class="hint">No clears found yet.</p>';
    };
    history();
    const paint = () => {
      const b = $('#dgBody');
      if (!last) {
        const d = describe(live.status);
        b.innerHTML = `<div class="empty">${icon('wrench')}<h2>Nothing read yet</h2>
          <p>${d.kind === 'live' && live.status.state === 'live' ? 'The car is connected. Reading takes 10–30 seconds and does not change anything in the car.'
            : 'Connect to the car first (ignition on). Reading does not change anything in the car.'}</p>
          ${live.status.state !== 'live' ? '<a class="btn" href="#/connection">Set up the connection</a>' : ''}</div>`;
        return;
      }
      if (last.error) { b.innerHTML = `<div class="notice warn">${icon('alert')}<div><p><b>Could not read the car.</b></p><p>${esc(last.error)}</p></div></div>`; return; }
      const ecus = Object.entries(last.readiness && !last.readiness.error ? last.readiness : {});
      const main = ecus.find(([e]) => e === '7E8') || ecus[0];
      const mil = main ? main[1].mil : null;
      const codeRows = (list, kind) => list.length ? list.map(c => {
        const d = describeDtc(c);
        return `<div class="code"><span class="id">${esc(c)}</span><p>${esc(d.text)}</p><span class="badge ${kind === 'stored' ? 'bad' : 'warn'}">${kind}</span></div>`;
      }).join('') : `<p class="hint">No ${kind} codes.</p>`;
      const ff = last.freeze_frame && !last.freeze_frame.error ? Object.entries(last.freeze_frame).filter(([, r]) => r.length) : [];
      const tests = last.monitor_tests && !last.monitor_tests.error ? Object.entries(last.monitor_tests).flatMap(([e, t]) => t.map(x => ({...x, ecu: e}))) : [];
      b.innerHTML = `
        <div class="grid wide">
          <section class="card" aria-labelledby="dgMilH">
            <h2 id="dgMilH" class="sr-only">Check-engine light</h2>
            <div class="big-state"><span class="lamp ${mil ? 'on' : mil === false ? 'off' : ''}">${icon(mil ? 'alert' : 'check')}</span>
              <div><strong>${mil ? 'Check-engine light is on' : mil === false ? 'Check-engine light is off' : 'Light state unknown'}</strong>
              <span class="hint">${main ? `${main[1].dtc_count} stored code${main[1].dtc_count === 1 ? '' : 's'} reported · ECU ${esc(main[0])}` : ''}${last.protocol ? ` · ${esc(last.protocol)}` : ''}</span></div></div>
          </section>
          <section class="card" aria-labelledby="dgCodesH">
            <div class="card-head"><h2 id="dgCodesH">Trouble codes</h2>
              ${last.stored.length || last.pending.length ? '<button type="button" class="danger sm" id="dgClear">Clear codes…</button>' : ''}</div>
            <div class="codes">${codeRows(last.stored, 'stored')}${last.pending.length ? codeRows(last.pending, 'pending') : ''}</div>
            ${!last.pending.length ? '<p class="hint mt-2">No pending codes (faults seen once, not yet confirmed).</p>' : ''}
          </section>
        </div>
        ${ecus.length ? `<section class="card mt-4" aria-labelledby="dgReadyH"><div class="card-head"><h2 id="dgReadyH">Readiness monitors</h2>
          <p>Self-tests the ECU runs while you drive. "Not done" is normal right after codes are cleared or the battery was disconnected.</p></div>
          <ul class="monitors plain">${Object.entries(main[1].monitors).map(([n, v]) =>
            `<li><span>${esc(n)}</span>${v === 'complete' ? `<span class="badge ok">${icon('check')}Done</span>` : `<span class="badge warn">Not done</span>`}</li>`).join('')}</ul></section>` : ''}
        ${ff.length ? ff.map(([e, rows]) => `<section class="card mt-4" aria-labelledby="dgFfH-${esc(e)}"><div class="card-head"><h2 id="dgFfH-${esc(e)}">Freeze frame</h2>
          <p>Engine conditions at the moment the code was stored (ECU ${esc(e)}).</p></div>
          <div class="table-wrap"><table><thead><tr><th scope="col">Value</th><th scope="col" class="num">Reading</th></tr></thead><tbody>
          ${rows.map(r => `<tr><td>${esc(r.name)}</td><td class="num">${esc(r.value)} ${esc(r.unit)}</td></tr>`).join('')}</tbody></table></div></section>`).join('')
          : '<p class="hint mt-4">No freeze frame stored.</p>'}
        ${tests.length ? `<section class="card mt-4" aria-labelledby="dgTestsH"><div class="card-head"><h2 id="dgTestsH">On-board test results</h2>
          <p>The ECU's last result for each test, with the limits it must stay inside.</p></div>
          <div class="table-wrap" tabindex="0" role="region" aria-labelledby="dgTestsH"><table class="stackable"><thead><tr><th scope="col">Monitor</th><th scope="col">Test</th>
            <th scope="col" class="num">Result</th><th scope="col" class="num">Limits</th><th scope="col">Verdict</th></tr></thead><tbody>
          ${tests.map(t => `<tr><td data-label="Monitor">${esc(t.monitor)}</td><td data-label="Test">${esc(t.test)}</td>
            <td class="num" data-label="Result">${esc(t.value)} ${esc(t.unit)}</td><td class="num" data-label="Limits">${esc(t.min)} – ${esc(t.max)}</td>
            <td data-label="Verdict">${t.pass ? '<span class="badge ok">Pass</span>' : '<span class="badge bad">Fail</span>'}</td></tr>`).join('')}</tbody></table></div></section>` : ''}`;
      $('#dgClear')?.addEventListener('click', clear);
    };
    const read = async () => {
      const btn = $('#dgRead');
      btn.disabled = true; btn.innerHTML = '<span class="spinner"></span>Reading…';
      last = await api('/api/diag');
      btn.disabled = false; btn.innerHTML = `${icon('refresh')}Read again`;
      if (!last.error) dispatchEvent(new CustomEvent('obd:dtc', {detail: {stored: last.stored, pending: last.pending}}));
      paint();
    };
    const clear = async () => {
      const ok = await confirmBox('Clear the trouble codes?',
        'This erases the stored and pending codes, the freeze frame and the readiness monitors, and turns the check-engine light off. ' +
        'It does not fix anything: if the fault is still there, the code comes back. Write the codes down first if you need them.', 'Clear codes');
      if (!ok) return;
      const j = await post('/api/dtc/clear', {confirm: true});
      if (j.error) return toast(j.error, 'bad');
      toast(j.cleared ? 'Codes cleared. Reading again…' : 'The car did not confirm the clear.', j.cleared ? 'ok' : 'warn');
      read(); history();
    };
    root.querySelector('#dgRead').onclick = read;
    paint();
  },
};
