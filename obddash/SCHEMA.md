# Dashboard layout schema (v1)

A layout is one JSON file in `obddash/layouts/`. The browser dashboard renders it now. The Android Auto /
head-unit app will render the **same file**, so anything designed in the editor carries over.

```json
{
  "schema": 1,
  "name": "Daily",
  "canvas": {"w": 1280, "h": 720},
  "grid": 10,
  "theme": {"bg": "#0b0e13", "panel": "#141922", "ink": "#e8ecf2", "muted": "#8a93a4", "line": "#262d39",
            "accent": "#4c9aff", "ok": "#3ecf8e", "warn": "#f5b74a", "alarm": "#ff5d5d"},
  "pages": [{"name": "Drive", "widgets": [ ... ]}]
}
```

- **canvas:** the design resolution. Renderers scale it uniformly to fit the screen (letterboxed), so positions
  are in canvas units, not device pixels. Presets: 1280x720, 1024x600, 800x480, 1920x720.
- **theme:** colour tokens. A widget `color` / `onColor` left blank means "use the theme".
- **pages:** swiped left/right in drive mode.

## Common widget fields

| Field | Type | Meaning |
|---|---|---|
| `id` | string | unique within the layout |
| `type` | `dial` `bar` `number` `chart` `lamp` `text` `dtc` | renderer |
| `x`,`y`,`w`,`h` | number | rectangle in canvas units |
| `channel` | string | channel id (see `/api/channels`) |
| `label`, `unit` | string | blank means the channel's name / unit |
| `rate` | number (Hz) | how often this widget wants the value; the backend polls each PID at the highest rate any widget on the open page asks for |
| `min`,`max`,`decimals` | number or "" | "" means the channel default |
| `warnLow`,`warnHigh`,`alarmLow`,`alarmHigh` | number or "" | value colour turns warn/alarm; dials and bars draw the zones |
| `color` | "#rrggbb" or "" | accent override |
| `panel` | bool | draw the rounded panel background |

## Widget-specific fields

- **dial:** `style` (`needle` or `arc`), `sweep` in degrees (default 240), `ticks` (approximate count, rounded to 1/2/2.5/5 steps).
- **bar:** `orient` (`h` or `v`).
- **number:** `align` (`center` or `left`). Text channels (`gear`, `fuel_status`) show as text, bools as ON/OFF.
- **chart:** `channels` (comma list, up to 3, plotted on the first channel's scale unless `ymin`/`ymax` are set),
  `window` in seconds, `ref` (dashed reference line, e.g. 0.45 for O2). Lines break across gaps longer than 3 s.
- **lamp:** `op` (`truthy`, `>`, `<`, `>=`, `<=`, `==`, `!=`), `threshold` (number or text), `onColor`, `blink`.
- **text:** `text` (`{channel}` placeholders insert live values), `size` (fraction of height), `align`.
- **dtc:** shows stored/pending codes after they are read from the top bar.

## Drawing contract for other renderers

Widgets only use: filled rounded rectangles, stroked lines, stroked arcs (butt or round caps), filled circles,
dashed lines, and single-line text with left/centre/right alignment. All sizes derive from the widget's `w`/`h`.
On Android, `widgets.js` maps directly onto `Canvas.drawRoundRect`, `drawLine`, `drawArc`, `drawCircle`,
`DashPathEffect` and `drawText`. Angles: dials start at 90° + (360° − sweep)/2 and run clockwise.

## Channels

Raw channels map to one Service 01 PID. Derived channels are computed by the backend:
`mil`, `dtc_count`, `closed_loop`, `fault_mode`, `gear` (speed/rpm matched to the gear ratios in Settings → Your car), `boost`,
`trim_total`, `fuel_lph` and `kmpl` (speed-density estimate from the engine size and fuel in Settings; both empty
until those are set), `o2_activity` (0.45 V crossings per 10 s) and
`o2_dead` (inside 0.39-0.49 V for 5 s with the engine warm and running). The full list with units and ranges is
at `GET /api/channels`.
