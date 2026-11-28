// Widget library. Each widget = { title, defaults, props, rate, draw(g, w, h, cfg, api) }.
// Drawing uses only: rect/roundRect fill, line, arc, text. Same primitives exist on Android Canvas,
// so the Android Auto / head-unit renderer can implement this file 1:1 from the same layout JSON.

const TAU = Math.PI * 2;

export function zoneColor(cfg, v, T) {
  if (typeof v !== 'number') return T.ink;
  if ((cfg.alarmHigh !== '' && cfg.alarmHigh != null && v >= +cfg.alarmHigh) || (cfg.alarmLow !== '' && cfg.alarmLow != null && v <= +cfg.alarmLow)) return T.alarm;
  if ((cfg.warnHigh !== '' && cfg.warnHigh != null && v >= +cfg.warnHigh) || (cfg.warnLow !== '' && cfg.warnLow != null && v <= +cfg.warnLow)) return T.warn;
  return cfg.color || T.ink;
}

export function fmt(v, cfg, ch) {
  if (v === undefined || v === null) return '–';
  if (typeof v === 'boolean') return v ? 'ON' : 'OFF';
  if (typeof v !== 'number') return String(v);
  const d = cfg.decimals !== '' && cfg.decimals != null ? +cfg.decimals : (ch ? ch.decimals : 0);
  return v.toFixed(d);
}

function text(g, s, x, y, size, color, align = 'center', weight = 600, base = 'middle') {
  g.font = `${weight} ${Math.max(6, size)}px ui-sans-serif, system-ui, "Segoe UI", Roboto, sans-serif`;
  g.fillStyle = color; g.textAlign = align; g.textBaseline = base; g.fillText(s, x, y);
}
function panel(g, w, h, T, cfg) {
  if (cfg.panel === false) return;
  g.fillStyle = T.panel; g.beginPath(); g.roundRect(1, 1, w - 2, h - 2, Math.min(14, w / 12)); g.fill();
}
function lim(cfg, ch, k) { const v = cfg[k]; return v !== '' && v != null ? +v : (ch ? ch[k] : (k === 'min' ? 0 : 100)); }
const COMMON = [
  {key: 'channel', label: 'Channel', type: 'channel'},
  {key: 'label', label: 'Label', type: 'text'},
  {key: 'unit', label: 'Unit (blank = channel)', type: 'text'},
  {key: 'rate', label: 'Update rate (Hz)', type: 'number', step: 0.5},
];
const RANGE = [
  {key: 'min', label: 'Min (blank = channel)', type: 'number'},
  {key: 'max', label: 'Max (blank = channel)', type: 'number'},
  {key: 'decimals', label: 'Decimals (blank = channel)', type: 'number'},
  {key: 'warnLow', label: 'Warn below', type: 'number'}, {key: 'warnHigh', label: 'Warn above', type: 'number'},
  {key: 'alarmLow', label: 'Alarm below', type: 'number'}, {key: 'alarmHigh', label: 'Alarm above', type: 'number'},
  {key: 'color', label: 'Colour (blank = theme)', type: 'color'},
  {key: 'panel', label: 'Panel background', type: 'bool'},
];

export const WIDGETS = {
  dial: {
    title: 'Dial gauge', rate: 8,
    defaults: {w: 300, h: 300, channel: 'rpm', label: 'RPM', style: 'needle', sweep: 240, ticks: 7, panel: true},
    props: [...COMMON, ...RANGE,
      {key: 'style', label: 'Style', type: 'select', options: ['needle', 'arc']},
      {key: 'sweep', label: 'Sweep (deg)', type: 'number'}, {key: 'ticks', label: 'Major ticks', type: 'number'}],
    draw(g, w, h, c, api) {
      const T = api.theme, ch = api.channel(c.channel), v = api.value(c.channel);
      panel(g, w, h, T, c);
      const min = lim(c, ch, 'min'), max = lim(c, ch, 'max'), r = Math.min(w, h) * 0.42, cx = w / 2, cy = h / 2 + r * 0.08;
      const sw = (+c.sweep || 240) * Math.PI / 180, a0 = Math.PI / 2 + (TAU - sw) / 2;
      const ang = x => a0 + sw * Math.max(0, Math.min(1, (x - min) / (max - min || 1)));
      const lw = r * 0.09;
      g.lineCap = 'butt'; g.lineWidth = lw; g.strokeStyle = T.line;
      g.beginPath(); g.arc(cx, cy, r, a0, a0 + sw); g.stroke();
      const band = (from, to, col) => { if (from === '' || to === '' || from == null || to == null) return;
        g.strokeStyle = col; g.lineWidth = lw * 0.45; g.beginPath(); g.arc(cx, cy, r + lw * 0.27, ang(+from), ang(+to)); g.stroke(); };
      band(c.warnHigh, c.alarmHigh !== '' && c.alarmHigh != null ? c.alarmHigh : max, T.warn); band(c.alarmHigh, max, T.alarm);
      band(min, c.alarmLow, T.alarm); band(c.alarmLow !== '' && c.alarmLow != null ? c.alarmLow : min, c.warnLow, T.warn);
      // round tick steps (1/2/2.5/5 x 10^n) close to the requested count
      const raw = (max - min) / Math.max(1, (+c.ticks || 7) - 1), mag = Math.pow(10, Math.floor(Math.log10(raw)));
      const step = [1, 2, 2.5, 5, 10].map(m => m * mag).find(s => s >= raw * 0.95) || raw;
      for (let x = Math.ceil(min / step) * step; x <= max + step * 1e-6; x += step) {
        const a = ang(x), co = Math.cos(a), si = Math.sin(a);
        g.strokeStyle = T.muted; g.lineWidth = Math.max(1, r * 0.015);
        g.beginPath(); g.moveTo(cx + co * (r - lw * 0.6), cy + si * (r - lw * 0.6)); g.lineTo(cx + co * (r - lw * 1.3), cy + si * (r - lw * 1.3)); g.stroke();
        const lab = Math.abs(max) >= 1000 ? +(x / 1000).toFixed(2) : (step < 1 ? +x.toFixed(2) : Math.round(x));
        text(g, String(lab), cx + co * (r - lw * 2.3), cy + si * (r - lw * 2.3), r * 0.11, T.muted, 'center', 500);
      }
      const col = zoneColor(c, v, T) === T.ink ? (c.color || T.accent) : zoneColor(c, v, T);
      if (typeof v === 'number') {
        if (c.style === 'arc') {
          g.strokeStyle = col; g.lineWidth = lw; g.beginPath(); g.arc(cx, cy, r, a0, ang(v)); g.stroke();
        } else {
          const a = ang(v); g.strokeStyle = col; g.lineWidth = Math.max(2, r * 0.035); g.lineCap = 'round';
          g.beginPath(); g.moveTo(cx - Math.cos(a) * r * 0.12, cy - Math.sin(a) * r * 0.12); g.lineTo(cx + Math.cos(a) * (r - lw * 0.2), cy + Math.sin(a) * (r - lw * 0.2)); g.stroke();
          g.fillStyle = col; g.beginPath(); g.arc(cx, cy, r * 0.06, 0, TAU); g.fill();
        }
      }
      text(g, fmt(v, c, ch), cx, cy + r * 0.42, r * 0.3, zoneColor(c, v, T), 'center', 700);
      const lbl = c.label || (ch && ch.name) || c.channel, un = (c.unit || (ch ? ch.unit : '')).trim();
      text(g, un && lbl.toLowerCase() !== un.toLowerCase() ? `${lbl} · ${un}` : lbl, cx, cy + r * 0.72, r * 0.11, T.muted, 'center', 500);
    },
  },
  bar: {
    title: 'Bar', rate: 4,
    defaults: {w: 300, h: 90, channel: 'coolant', label: 'Coolant', orient: 'h', panel: true},
    props: [...COMMON, ...RANGE, {key: 'orient', label: 'Orientation', type: 'select', options: ['h', 'v']}],
    draw(g, w, h, c, api) {
      const T = api.theme, ch = api.channel(c.channel), v = api.value(c.channel);
      panel(g, w, h, T, c);
      const min = lim(c, ch, 'min'), max = lim(c, ch, 'max'), f = typeof v === 'number' ? Math.max(0, Math.min(1, (v - min) / (max - min || 1))) : 0;
      const col = zoneColor(c, v, T) === T.ink ? (c.color || T.accent) : zoneColor(c, v, T), p = Math.min(w, h) * 0.12;
      const label = (c.label || (ch && ch.name) || c.channel), unit = c.unit || (ch ? ch.unit : '');
      if (c.orient === 'v') {
        const bx = w * 0.3, bw = w * 0.4, by = p + h * 0.12, bh = h - by - h * 0.2;
        g.fillStyle = T.line; g.fillRect(bx, by, bw, bh); g.fillStyle = col; g.fillRect(bx, by + bh * (1 - f), bw, bh * f);
        text(g, fmt(v, c, ch) + ' ' + unit, w / 2, p + h * 0.04, Math.min(w * 0.16, h * 0.09), zoneColor(c, v, T), 'center', 700, 'top');
        text(g, label, w / 2, h - p, Math.min(w * 0.11, h * 0.06), T.muted, 'center', 500, 'bottom');
      } else {
        const bx = p, bw = w - 2 * p, bh = h * 0.22, by = h - p - bh;
        g.fillStyle = T.line; g.fillRect(bx, by, bw, bh); g.fillStyle = col; g.fillRect(bx, by, bw * f, bh);
        text(g, label, p, p, h * 0.2, T.muted, 'left', 500, 'top');
        text(g, fmt(v, c, ch) + ' ' + unit, w - p, p, h * 0.26, zoneColor(c, v, T), 'right', 700, 'top');
      }
    },
  },
  number: {
    title: 'Number', rate: 2,
    defaults: {w: 220, h: 130, channel: 'speed', label: 'Speed', panel: true, align: 'center'},
    props: [...COMMON, ...RANGE, {key: 'align', label: 'Align', type: 'select', options: ['center', 'left']}],
    draw(g, w, h, c, api) {
      const T = api.theme, ch = api.channel(c.channel), v = api.value(c.channel);
      panel(g, w, h, T, c);
      const left = c.align === 'left', x = left ? w * 0.08 : w / 2, a = left ? 'left' : 'center';
      const s = fmt(v, c, ch), size = Math.min(h * 0.5, (w * 1.6) / Math.max(3, s.length + 1));
      text(g, c.label || (ch && ch.name) || c.channel, x, h * 0.2, Math.min(h * 0.15, w * 0.09), T.muted, a, 500);
      text(g, s, x, h * 0.56, size, zoneColor(c, v, T), a, 700);
      const unit = c.unit || (ch ? ch.unit : '');
      if (unit) text(g, unit, x, h * 0.86, Math.min(h * 0.13, w * 0.08), T.muted, a, 500);
    },
  },
  chart: {
    title: 'Chart', rate: 6,
    defaults: {w: 600, h: 240, channels: 'o2_b1s1', label: 'O2 sensor 1', window: 60, ymin: '', ymax: '', ref: '', panel: true},
    props: [{key: 'channels', label: 'Channels (comma separated, up to 3)', type: 'channels'},
      {key: 'label', label: 'Label', type: 'text'}, {key: 'window', label: 'Window (s)', type: 'number'},
      {key: 'ymin', label: 'Y min (blank = channel)', type: 'number'}, {key: 'ymax', label: 'Y max (blank = channel)', type: 'number'},
      {key: 'ref', label: 'Reference line', type: 'number'}, {key: 'rate', label: 'Update rate (Hz)', type: 'number', step: 0.5},
      {key: 'panel', label: 'Panel background', type: 'bool'}],
    channelsOf: c => String(c.channels || '').split(',').map(s => s.trim()).filter(Boolean).slice(0, 3),
    draw(g, w, h, c, api) {
      const T = api.theme, ids = WIDGETS.chart.channelsOf(c), win = +c.window || 60, now = api.now();
      panel(g, w, h, T, c);
      const ch0 = api.channel(ids[0]);
      let ymin = c.ymin !== '' && c.ymin != null ? +c.ymin : (ch0 ? ch0.min : 0), ymax = c.ymax !== '' && c.ymax != null ? +c.ymax : (ch0 ? ch0.max : 1);
      const axisLabel = v => Math.abs(ymax - ymin) < 5 ? v.toFixed(2) : Math.round(v).toString();
      g.font = `500 ${h * 0.065}px ui-sans-serif, system-ui, sans-serif`;
      const labW = Math.max(g.measureText(axisLabel(ymin)).width, g.measureText(axisLabel(ymax)).width);
      const p = Math.min(w, h) * 0.06, top = h * 0.17, bot = h - p * 1.6, left = Math.max(p * 2.4, labW + 8), right = w - p;
      const Y = v => bot - (bot - top) * (v - ymin) / ((ymax - ymin) || 1), X = t => left + (right - left) * (1 - (now - t) / win);
      g.strokeStyle = T.line; g.lineWidth = 1;
      for (const v of [ymin, (ymin + ymax) / 2, ymax]) { g.beginPath(); g.moveTo(left, Y(v)); g.lineTo(right, Y(v)); g.stroke();
        text(g, axisLabel(v), left - 4, Y(v), h * 0.065, T.muted, 'right', 500); }
      if (c.ref !== '' && c.ref != null) { g.strokeStyle = T.warn; g.setLineDash([4, 4]); g.beginPath(); g.moveTo(left, Y(+c.ref)); g.lineTo(right, Y(+c.ref)); g.stroke(); g.setLineDash([]); }
      const cols = [c.color || T.accent, T.warn, T.ok];
      let lx = left;
      ids.forEach((id, k) => {
        const pts = api.history(id, win);
        g.strokeStyle = cols[k]; g.lineWidth = Math.max(1.5, h * 0.008); g.lineJoin = 'round'; g.beginPath();
        let prevT = null;
        for (const [t, v] of pts) { if (typeof v !== 'number') continue; const x = X(t), y = Y(Math.max(ymin, Math.min(ymax, v)));
          if (prevT === null || t - prevT > 3) g.moveTo(x, y); else g.lineTo(x, y);  // break the line across data gaps
          prevT = t; }
        g.stroke();
        const ch = api.channel(id), lv = api.value(id), s = `${(ch && ch.name) || id}: ${fmt(lv, {}, ch)} ${ch ? ch.unit : ''}`;
        const fs = Math.min(h * 0.07, 18);
        text(g, s, lx, top * 0.5, fs, cols[k], 'left', 600);
        lx += g.measureText(s).width + fs * 1.5;  // legends laid out by measured width, never overlapping
      });
      if (c.label) {
        const fs = Math.min(h * 0.07, 18); g.font = `500 ${fs}px ui-sans-serif, system-ui, sans-serif`;
        if (right - g.measureText(c.label).width > lx) text(g, c.label, right, top * 0.5, fs, T.muted, 'right', 500);
      }
    },
  },
  lamp: {
    title: 'Indicator lamp', rate: 1,
    defaults: {w: 170, h: 70, channel: 'mil', label: 'Check engine', op: 'truthy', threshold: '', onColor: '', blink: false, panel: true},
    props: [{key: 'channel', label: 'Channel', type: 'channel'}, {key: 'label', label: 'Label', type: 'text'},
      {key: 'op', label: 'Lit when', type: 'select', options: ['truthy', '>', '<', '>=', '<=', '==', '!=']},
      {key: 'threshold', label: 'Threshold / text', type: 'text'}, {key: 'onColor', label: 'Lit colour (blank = alarm)', type: 'color'},
      {key: 'blink', label: 'Blink when lit', type: 'bool'}, {key: 'rate', label: 'Update rate (Hz)', type: 'number', step: 0.5},
      {key: 'panel', label: 'Panel background', type: 'bool'}],
    lit(c, v) {
      if (v === undefined || v === null) return false;
      const t = c.threshold, num = typeof v === 'number', tv = num ? +t : String(t);
      switch (c.op) { case '>': return num && v > tv; case '<': return num && v < tv; case '>=': return num && v >= tv; case '<=': return num && v <= tv;
        case '==': return num ? v === tv : String(v) === tv; case '!=': return num ? v !== tv : String(v) !== tv; default: return !!v && v !== 'off'; }
    },
    draw(g, w, h, c, api) {
      const T = api.theme, v = api.value(c.channel), on = WIDGETS.lamp.lit(c, v), blinkOff = c.blink && on && (Math.floor(api.now() * 2) % 2);
      panel(g, w, h, T, c);
      const r = Math.min(h * 0.28, w * 0.14), col = on && !blinkOff ? (c.onColor || T.alarm) : T.line;
      g.fillStyle = col; g.beginPath(); g.arc(h * 0.5, h / 2, r, 0, TAU); g.fill();
      text(g, c.label || c.channel, h * 0.5 + r * 1.8, h / 2, Math.min(h * 0.28, w * 0.1), on ? T.ink : T.muted, 'left', on ? 700 : 500);
    },
  },
  text: {
    title: 'Text', rate: 0,
    defaults: {w: 300, h: 60, text: 'Title', size: 0.5, align: 'left', panel: false, color: ''},
    props: [{key: 'text', label: 'Text ({channel} inserts a value)', type: 'text'}, {key: 'size', label: 'Size (fraction of height)', type: 'number', step: 0.05},
      {key: 'align', label: 'Align', type: 'select', options: ['left', 'center', 'right']}, {key: 'color', label: 'Colour', type: 'color'},
      {key: 'panel', label: 'Panel background', type: 'bool'}],
    draw(g, w, h, c, api) {
      const T = api.theme; panel(g, w, h, T, c);
      const s = String(c.text || '').replace(/\{(\w+)\}/g, (_, id) => fmt(api.value(id), {}, api.channel(id)));
      const x = c.align === 'center' ? w / 2 : c.align === 'right' ? w - 8 : 8;
      text(g, s, x, h / 2, h * (+c.size || 0.5), c.color || T.ink, c.align || 'left', 600);
    },
  },
  dtc: {
    title: 'Trouble codes', rate: 0,
    defaults: {w: 320, h: 160, label: 'Trouble codes', panel: true},
    props: [{key: 'label', label: 'Label', type: 'text'}, {key: 'panel', label: 'Panel background', type: 'bool'}],
    draw(g, w, h, c, api) {
      const T = api.theme, d = api.dtc(); panel(g, w, h, T, c);
      text(g, c.label || 'Trouble codes', 12, h * 0.16, h * 0.12, T.muted, 'left', 500);
      if (!d) { text(g, 'read them on the Diagnostics page', 12, h * 0.5, h * 0.1, T.muted, 'left', 500); return; }
      if (d.error) { text(g, d.error, 12, h * 0.5, h * 0.1, T.warn, 'left', 500); return; }
      const rows = [...(d.stored || []).map(x => [x, 'stored']), ...(d.pending || []).map(x => [x, 'pending'])];
      if (!rows.length) { text(g, 'No codes', 12, h * 0.5, h * 0.18, T.ok, 'left', 700); return; }
      rows.slice(0, 4).forEach(([code, kind], i) => {
        const y = h * (0.42 + i * 0.17);
        text(g, code, 12, y, h * 0.15, kind === 'stored' ? T.alarm : T.warn, 'left', 700);
        text(g, kind, w * 0.45, y, h * 0.1, T.muted, 'left', 500);
      });
    },
  },
};
