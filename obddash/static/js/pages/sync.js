// Phone sync: pair phones by QR code and see what they have sent. Drives travel head unit → phone → this PC.
import {$, ago, api, ask, confirmBox, esc, icon, post, toast} from '../lib/ui.js';

export default {
  async show(root) {
    let timer = null, pairing = null;
    const stopPair = () => { clearInterval(timer); timer = null; };
    const load = async () => {
      const st = await api('/api/sync');
      if (st.error) {
        root.innerHTML = head() + `<div class="notice warn">${icon('alert')}<p>${esc(st.error)}</p></div>`;
        return;
      }
      if (!st.enabled) {
        root.innerHTML = head() + `<div class="notice">${icon('info')}<p>Phone sync is turned off for this dashboard (it was started with <code>--no-sync</code>).</p></div>`;
        return;
      }
      root.innerHTML = head() + `
        <div class="grid wide">
          <section class="card" aria-labelledby="syHowH"><h2 id="syHowH">How drives get here</h2>
            <ol class="mt-4" style="display:grid;gap:var(--sp-2);padding-inline-start:1.2rem">
              <li>The head-unit app records every drive by itself.</li>
              <li>Your phone collects them from the head unit over the car's Wi-Fi hotspot.</li>
              <li>At home, on the same Wi-Fi as this PC, the phone sends them here. They appear under <a href="#/drives">Drives</a>.</li>
            </ol>
            <p class="hint mt-4">Everything stays on your own network. Each phone pairs once with a code that is only shown on this PC; every request is signed with that key.</p>
          </section>
          <section class="card" aria-labelledby="syPcH"><div class="card-head"><h2 id="syPcH">This PC</h2></div>
            <dl class="kv"><dt>Name</dt><dd><span id="syName">${esc(st.name)}</span> <button type="button" class="sm ghost" id="syRename">${icon('edit')}Rename</button></dd>
              <dt>Listening</dt><dd>${st.running ? `<span class="badge ok">on</span> ${esc(st.addresses.map(a => `${a}:${st.port}`).join(', ') || `port ${st.port}`)}` : '<span class="badge">not yet</span> starts when you pair a phone'}</dd>
              ${st.error ? `<dt>Problem</dt><dd class="hint">${esc(st.error)}</dd>` : ''}</dl>
          </section>
        </div>
        <section class="card mt-4" aria-labelledby="syPhonesH"><div class="card-head"><h2 id="syPhonesH">Paired phones</h2>
          <button type="button" class="primary" id="syPair">${icon('phone')}Pair a phone</button></div>
          <div id="syPairBox"></div>
          ${st.phones.length ? `<div class="table-wrap"><table class="stackable"><thead><tr><th scope="col">Phone</th><th scope="col">Last sync</th><th scope="col" class="num">Drives received</th><th scope="col"><span class="sr-only">Actions</span></th></tr></thead>
            <tbody>${st.phones.map(p => `<tr><th scope="row">${esc(p.name || 'Phone')}</th><td data-label="Last sync">${esc(ago(p.last_seen))}${p.last_ip ? ` <span class="muted">${esc(p.last_ip)}</span>` : ''}</td>
              <td class="num" data-label="Drives received">${p.received}</td><td class="actions"><button type="button" class="sm danger" data-unpair="${esc(p.id)}" data-name="${esc(p.name)}">Unpair</button></td></tr>`).join('')}</tbody></table></div>`
            : '<p class="hint">No phone paired yet.</p>'}
        </section>`;
      return st;
    };
    const head = () => `<header class="page-head"><div><h1 id="h-sync">Phone sync</h1><p>Receive the head unit's drives from your phone over home Wi-Fi.</p></div></header>`;

    const pair = async before => {
      const j = await post('/api/sync/pair');
      if (j.error) return toast(j.error, 'bad');
      const known = new Set(before.phones.map(p => p.id));
      let left = j.seconds;
      pairing = true;
      $('#syPair').disabled = true;
      $('#syPairBox').innerHTML = `<div class="notice mt-2" style="display:block;margin-block-end:var(--sp-4)"><div class="pair">
        <div class="qr">${j.svg}</div>
        <div><ol>
          <li>On the phone, open OBD Dash in <b>Phone</b> mode.</li>
          <li>Point the phone's camera at this code, tap the <b>obdsync</b> link, then <b>Pair</b>.</li>
          <li>Keep the phone on the same Wi-Fi as this PC (${esc(j.addresses.join(', ') || 'this PC')}, port ${j.port}).</li></ol>
          <p class="hint mt-4">Code expires in <b id="syLeft" class="num">2:00</b>. If Windows asks whether to allow OBD Listener on private networks, allow it, or the phone cannot reach this PC.</p>
          <button type="button" class="mt-4" id="syCancel">Cancel</button></div></div></div>`;
      timer = setInterval(async () => {
        left--;
        const el = $('#syLeft'); if (el) el.textContent = `${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}`;
        if (left % 2 === 0) {
          const s = await api('/api/sync');
          const fresh = (s.phones || []).find(p => !known.has(p.id));
          if (fresh) { stopPair(); pairing = null; toast(`${fresh.name || 'The phone'} is paired. It sends drives whenever the app is open on this Wi-Fi.`); load(); }
        }
        if (left <= 0) { stopPair(); pairing = null; load(); }
      }, 1000);
    };
    let st = await load();
    root.onclick = async e => {
      const t = e.target.closest('button'); if (!t) return;
      if (t.id === 'syPair') pair(st);
      if (t.id === 'syCancel') { stopPair(); pairing = null; await post('/api/sync/cancel'); st = await load(); }
      if (t.id === 'syRename') {
        const n = await ask('Rename this PC', [{key: 'name', label: 'Name the phone shows', value: st.name}], 'Rename');
        if (n && n.name) { await post('/api/sync/name', {name: n.name}); st = await load(); }
      }
      if (t.dataset.unpair) {
        if (!(await confirmBox('Unpair this phone?', `${t.dataset.name || 'The phone'} will need a new code to send drives here again.`, 'Unpair'))) return;
        await post('/api/sync/unpair', {id: t.dataset.unpair}); st = await load();
      }
    };
    return () => { if (pairing) post('/api/sync/cancel'); stopPair(); };
  },
};
