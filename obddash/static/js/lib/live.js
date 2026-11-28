// The one live connection to the dashboard server (Server-Sent Events). Pages subscribe to status and values.

const statusFns = new Set(), valueFns = new Set();
export const live = {status: {state: 'connecting'}, connected: false};

export function onStatus(fn) { statusFns.add(fn); fn(live.status); return () => statusFns.delete(fn); }
export function onValues(fn) { valueFns.add(fn); return () => valueFns.delete(fn); }

export function connect() {
  const es = new EventSource('/api/stream');
  es.onmessage = e => {
    const m = JSON.parse(e.data);
    live.connected = true;
    for (const fn of valueFns) fn(m.values, m.status);
    live.status = m.status;
    for (const fn of statusFns) fn(m.status);
  };
  es.onerror = () => {
    live.connected = false;
    live.status = {state: 'error', detail: 'The dashboard server is not reachable. Is OBD Listener still running?'};
    for (const fn of statusFns) fn(live.status);
  };
}

/** Plain-language summary of the source state for the sidebar and the Connection page. */
export function describe(s) {
  const state = s.state || 'connecting';
  const kind = state === 'live' || state === 'replay' ? 'live' : state === 'error' ? 'err' : state === 'no adapter' ? 'off' : 'wait';
  const label = {live: 'Live', replay: 'Replay', error: 'Not connected', starting: 'Starting',
    connecting: 'Connecting', 'waiting for ignition': 'Waiting for car', 'no adapter': 'No adapter'}[state] || state;
  let text = s.source || '';
  if (state === 'live') text = `${s.source || ''} · ${s.values_per_s || 0} values/s`;
  if (state === 'replay' && s.replay) text = s.replay.name;
  if (state === 'error') text = s.detail || 'connection failed';
  if (state === 'waiting for ignition') text = 'Turn the ignition on';
  if (state === 'no adapter') text = 'Choose one on the Connection page';
  return {kind, label, text};
}
