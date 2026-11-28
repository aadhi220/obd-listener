// Lightweight SVG charts with a hover crosshair and tooltip. One y-scale per chart: different measures go in
// separate charts stacked on the same time axis (small multiples), never on a second axis.

const NS = 'http://www.w3.org/2000/svg';
const el = (tag, attrs = {}, parent) => {
  const e = document.createElementNS(NS, tag);
  for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
  if (parent) parent.append(e);
  return e;
};
const niceTicks = (lo, hi, n = 4) => {
  const span = hi - lo || 1, raw = span / n, mag = 10 ** Math.floor(Math.log10(raw));
  const step = [1, 2, 2.5, 5, 10].map(m => m * mag).find(s => s >= raw) || raw;
  const out = [];
  for (let v = Math.ceil(lo / step) * step; v <= hi + 1e-9; v += step) out.push(+v.toFixed(10));
  return out;
};

/**
 * series: [{name, cls ('s1'|'s2'|'s3'), points: [[x, y]], unit, decimals, area?}]
 * bands: [[x0, x1, 'fault'|'closed'|...]]  marks / stalls: [x]
 */
export function timeChart(host, {height = 160, xMin = 0, xMax, xFmt = String, tipFmt, yMin, yMax, yFmt, series, bands = [],
  marks = [], stalls = [], clears = [], label = 'Chart'} = {}) {
  host.classList.add('chart');
  host.innerHTML = '';
  const pts = series.flatMap(s => s.points.filter(p => p[1] !== null && p[1] !== undefined));
  if (xMax === undefined) xMax = Math.max(xMin + 1, ...pts.map(p => p[0]));
  if (yMin === undefined) yMin = Math.min(0, ...pts.map(p => p[1]));
  if (yMax === undefined) yMax = Math.max(yMin + 1, ...pts.map(p => p[1]));
  const ticks = niceTicks(yMin, yMax);
  const fmtY = yFmt || (v => String(v));
  const M = {l: 40, r: 8, t: 8, b: 22};
  const svg = el('svg', {role: 'img', 'aria-label': label, preserveAspectRatio: 'none'});
  host.append(svg);
  const tip = document.createElement('div');
  tip.className = 'tip'; tip.hidden = true; host.append(tip);

  const draw = () => {
    const W = Math.max(200, host.clientWidth), H = height;
    svg.setAttribute('viewBox', `0 0 ${W} ${H}`); svg.setAttribute('height', H);
    svg.replaceChildren();
    const X = x => M.l + (x - xMin) / (xMax - xMin || 1) * (W - M.l - M.r);
    const Y = y => M.t + (1 - (y - yMin) / (yMax - yMin || 1)) * (H - M.t - M.b);
    for (const [a, b, kind] of bands) el('rect', {x: X(a), y: M.t, width: Math.max(0.5, X(b) - X(a)), height: H - M.t - M.b, class: `band-${kind}`}, svg);
    const ax = el('g', {class: 'axis'}, svg);
    for (const v of ticks) {
      el('line', {x1: M.l, x2: W - M.r, y1: Y(v), y2: Y(v), class: v === yMin ? 'baseline' : 'gridline'}, ax);
      el('text', {x: M.l - 6, y: Y(v) + 4, 'text-anchor': 'end'}, ax).textContent = fmtY(v);
    }
    const xt = niceTicks(xMin, xMax, Math.max(2, Math.floor(W / 110)));
    for (const v of xt) el('text', {x: X(v), y: H - 6, 'text-anchor': 'middle'}, ax).textContent = xFmt(v);
    for (const m of marks) el('line', {x1: X(m), x2: X(m), y1: M.t, y2: H - M.b, class: 'mark'}, svg);
    for (const s of series) {
      let d = '', pen = false, area = '';
      for (const [x, y] of s.points) {
        if (y === null || y === undefined) { pen = false; continue; }
        d += `${pen ? 'L' : 'M'}${X(x).toFixed(1)},${Y(y).toFixed(1)}`;
        pen = true;
      }
      if (s.area && s.points.length) {
        const ok = s.points.filter(p => p[1] !== null && p[1] !== undefined);
        if (ok.length) area = `M${X(ok[0][0])},${Y(yMin)}` + ok.map(p => `L${X(p[0]).toFixed(1)},${Y(p[1]).toFixed(1)}`).join('') + `L${X(ok.at(-1)[0])},${Y(yMin)}Z`;
        el('path', {d: area, class: s.cls.replace('s', 'f'), opacity: 0.18}, svg);
      }
      el('path', {d, class: s.cls, fill: 'none', 'stroke-width': 2, 'stroke-linejoin': 'round', 'stroke-linecap': 'round'}, svg);
    }
    for (const m of stalls) el('line', {x1: X(m), x2: X(m), y1: M.t, y2: H - M.b, class: 'stall'}, svg);
    for (const m of clears) el('line', {x1: X(m), x2: X(m), y1: M.t, y2: H - M.b, class: 'clear'}, svg);
    const cross = el('line', {y1: M.t, y2: H - M.b, class: 'cross', visibility: 'hidden'}, svg);
    svg.onpointermove = e => {
      const r = svg.getBoundingClientRect(), px = (e.clientX - r.left) / r.width * W;
      const x = xMin + (px - M.l) / (W - M.l - M.r) * (xMax - xMin);
      if (x < xMin || x > xMax) { svg.onpointerleave(); return; }
      cross.setAttribute('x1', X(x)); cross.setAttribute('x2', X(x)); cross.setAttribute('visibility', 'visible');
      const rows = series.map(s => {
        let best = null;
        for (const p of s.points) if (p[1] !== null && p[1] !== undefined && (!best || Math.abs(p[0] - x) < Math.abs(best[0] - x))) best = p;
        return best ? `<span><i style="background:var(--series-${s.cls.slice(1)})"></i>${s.name}: ${Number(best[1]).toFixed(s.decimals ?? 1)} ${s.unit || ''}</span>` : '';
      }).filter(Boolean);
      const band = bands.find(b => x >= b[0] && x <= b[1]);
      tip.innerHTML = `<b>${(tipFmt || xFmt)(x)}</b>${rows.join('<br>')}${band ? `<br><span>Fuel system: ${band[2] === 'fault' ? 'open loop (fault)' : band[2] === 'closed' ? 'closed loop' : band[2]}</span>` : ''}`;
      tip.hidden = false;
      tip.style.insetInlineStart = `${Math.max(70, Math.min(r.width - 70, X(x) / W * r.width))}px`;
      tip.style.insetBlockStart = `${-tip.offsetHeight - 6}px`;
    };
    svg.onpointerleave = () => { cross.setAttribute('visibility', 'hidden'); tip.hidden = true; };
  };
  draw();
  const ro = new ResizeObserver(() => draw());
  ro.observe(host);
  return {redraw: draw, destroy: () => ro.disconnect()};
}

/** Horizontal bars with direct value labels. items: [{label, value, note?}] */
export function bars(host, items, {max = 100, fmt = v => `${v}%`, cls = ''} = {}) {
  host.innerHTML = items.map(it => it.value === null || it.value === undefined
    ? `<div class="bar-row"><span>${it.label}</span><div class="track"></div><span class="muted">no data</span></div>`
    : `<div class="bar-row" title="${it.note || ''}"><span>${it.label}</span><div class="track"><div class="fill ${cls}" style="inline-size:${Math.max(1, Math.min(100, it.value / max * 100))}%"></div></div><span>${fmt(it.value)}</span></div>`).join('');
}

/** Vertical bars over categories (one series) with a hover tooltip. items: [{label, value, tip}] */
export function columns(host, items, {height = 180, max = 100, yFmt = v => `${v}%`, label = 'Chart'} = {}) {
  host.classList.add('chart');
  host.innerHTML = '';
  const svg = el('svg', {role: 'img', 'aria-label': label});
  host.append(svg);
  const tip = document.createElement('div'); tip.className = 'tip'; tip.hidden = true; host.append(tip);
  const M = {l: 40, r: 8, t: 8, b: 22};
  const draw = () => {
    const W = Math.max(200, host.clientWidth), H = height;
    svg.setAttribute('viewBox', `0 0 ${W} ${H}`); svg.setAttribute('height', H); svg.replaceChildren();
    const Y = v => M.t + (1 - v / max) * (H - M.t - M.b);
    const ax = el('g', {class: 'axis'}, svg);
    for (const v of niceTicks(0, max)) {
      el('line', {x1: M.l, x2: W - M.r, y1: Y(v), y2: Y(v), class: v === 0 ? 'baseline' : 'gridline'}, ax);
      el('text', {x: M.l - 6, y: Y(v) + 4, 'text-anchor': 'end'}, ax).textContent = yFmt(v);
    }
    const n = items.length || 1, slot = (W - M.l - M.r) / n, bw = Math.min(36, slot * 0.7);
    const every = Math.ceil(n / Math.max(1, Math.floor((W - M.l) / 64)));
    items.forEach((it, i) => {
      const cx = M.l + slot * (i + 0.5), y = Y(Math.min(max, it.value));
      const r = el('path', {d: `M${cx - bw / 2},${Y(0)}V${y + 4}q0,-4 4,-4h${bw - 8}q4,0 4,4V${Y(0)}Z`, class: 'f1'}, svg);
      const hit = el('rect', {x: cx - slot / 2, y: M.t, width: slot, height: H - M.t - M.b, fill: 'transparent'}, svg);
      hit.onpointerenter = () => {
        r.setAttribute('opacity', 0.8);
        tip.innerHTML = it.tip; tip.hidden = false;
        tip.style.insetInlineStart = `${Math.max(70, Math.min(host.clientWidth - 70, cx / W * host.clientWidth))}px`;
        tip.style.insetBlockStart = `${-tip.offsetHeight - 6}px`;
      };
      hit.onpointerleave = () => { r.removeAttribute('opacity'); tip.hidden = true; };
      if (i % every === 0) el('text', {x: cx, y: H - 6, 'text-anchor': 'middle'}, ax).textContent = it.label;
    });
  };
  draw();
  const ro = new ResizeObserver(() => draw());
  ro.observe(host);
  return {destroy: () => ro.disconnect()};
}
