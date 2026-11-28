# obddash: configurable OBD dashboard

The web app here is served by the PC program (`obd-listener.exe`, built from `crates/`, see
[crates/README.md](../crates/README.md)). The Python server in this folder is the reference implementation the
parity harness compares against.

```powershell
obd-listener dash
```

Then open http://127.0.0.1:8780. Without a source option it reconnects to the adapter used last; on a fresh
install it waits until you choose one on the **Connection** page. Sources on the command line:

| Source | Command |
|---|---|
| BLE adapter | `--ble AA:BB:CC:DD:EE:FF` (or set it up on the Connection page, which can scan) |
| Bluetooth Classic / USB adapter | `--port COM5` |
| Wi-Fi ELM327 | `--tcp 192.168.0.10:35000` |
| Recorded log (dashboard, stream or Car Scanner CSV) | `--replay reports/headunit/drive-20261124-020946.csv --speed 5` |

You can also switch sources at runtime on the **Connection** page.

## Using it

- **Drive mode:** swipe or use ←/→ to change page. **Codes** reads stored and pending trouble codes (clearing
  asks for confirmation). **Rec** writes every value to `reports/dash/*.csv`. ⛶ goes full screen.
- **Edit mode:**
  - Add widgets from the palette, drag to move, drag the corner to resize (snaps to the grid), and use the
    arrow keys to nudge (Shift moves by a grid step).
  - The inspector edits channel, label, range, warn/alarm thresholds, colours and update rate.
  - Pages can be added, renamed, reordered and deleted. Layout settings cover canvas size, grid and theme colours.
  - Use Save / Save as for layouts on the server, and Export / Import for files.
- **Built-in layouts:** one everyday dashboard, and one layout per problem with every value needed to understand
  it on a single screen (charts share a time window, so cause and effect line up vertically). Each comes in a PC
  size (`name`, 1280×720) and a head-unit size (`name-headunit`, the usable 1024×420). The **ⓘ** button next to
  the picker explains what a layout is for and how to read it.

  | Layout | For | Shows |
  |---|---|---|
  | `drive` (default) | everyday driving | RPM, speed, gear, coolant, charging, economy; lamps for check engine, overheating, low charging, fault mode |
  | `hesitation` | stumbles, no response to the pedal, stalls | pedal vs throttle, RPM, upstream O2, short-term trim, fuel system state |
  | `o2-test` | the workshop O2 check (warm, hold 2000 rpm, blip) | both O2 sensors, switches per 10 s, trims, coolant, closed loop |
  | `rough-idle` | idle that hunts, dips or dies | RPM, manifold pressure, timing, trim, throttle, voltage |
  | `mixture` | lean / rich, P0171 / P0172 | short, long and total trims against load, O2, intake air, purge |
  | `throttle` | limp mode, P2135 / P2138 / P012x | both pedal sensors, commanded vs both throttle sensors, RPM, codes |
  | `overheating` | rising temperature | coolant, intake air and speed over 10 minutes |
  | `charging` | battery / alternator | voltage with the 13.2–14.8 V band, RPM, load |
  | `economy` | fuel use | km/L, L/h, speed, gear, RPM, load |

  Built-in layouts can't be overwritten or deleted: edit one and use **Save as** to keep your own copy. Layouts you
  save are never touched by updates. On start, the dashboard refreshes the built-in layouts in your data folder
  and removes copies of older built-in layouts you never edited (`obddash/retired_layouts.json` lists their
  hashes). `python -m obddash.make_layouts` regenerates the built-in files; `obd-listener check-layouts`
  checks every layout for widgets outside the canvas, overlaps and unknown channels.
- **Replay** (**Play** on the Drives page, or `--replay FILE`): plays any recording with a timeline bar at the bottom.
  - **The timeline** shows the drive's speed (blue area) and RPM (orange line), so you can see where the action
    is. Red ticks are MARK presses.
  - **Controls:** click or drag the timeline to seek; play/pause, ±10 s, previous/next MARK (jumps 5 s before
    the mark), and speed from ¼× to 16×.
  - **Keys:** Space play/pause, `[` `]` ±10 s, `M` / `Shift+M` next/previous MARK. **Drives** goes back to the list.
  - **After a seek**, the dashboard shows exactly that moment: gauges, the charts' history and the derived
    channels (gear, fuel rate, O2 activity / O2 dead) are rebuilt from the preceding 90 s.
  - **Charts** follow the recording's own clock, so they show the recorded time window at any speed.
  - **When it ends**, playback stops at the end, and Play starts it again.
  - **API:** `POST /api/replay` with `{"paused"}`, `{"speed"}`, `{"seek": seconds}` or `{"step": ±seconds}`.
    `GET /api/replay/overview` returns the timeline data, and `GET /api/replay/history?to=&span=` returns chart
    history.
- **Head-unit recordings:** the head-unit app uploads drives to `POST /api/upload`. They are saved in
  `reports/headunit/` and appear on the **Drives** page. `obd-listener marks reports/headunit` lists every
  MARK press with the surrounding data.

## Phone sync (drives from the car)

The head-unit app records every drive. A phone running the same app in **Phone** mode collects them in the car
over its hotspot, and at home sends them here.

1. Click **Phone sync → Pair a phone**. A QR code appears for 2 minutes.
2. On the phone, point the camera at it, tap the `obdsync` link, then **Pair**.
3. Windows may ask whether OBD Listener may use private networks. Allow it, or the phone can't reach
   this PC.

From then on, opening the app on the phone while it's on the same Wi-Fi sends any new drives to
`reports/headunit/`, ready to play from **Drives**.

- **When it listens:** only while the dashboard runs, and only once a phone is paired. `--no-sync` turns it off.
- **Exposure:** only the sync port (8790, or a fallback if Windows has reserved it) is opened to the
  network; it is advertised over mDNS so the phone finds it quickly. The dashboard stays local.
- **Pairing and unpairing** are available only from this PC.
- **Uploads are checked:** every request is signed with the pairing key, and each upload is checked against its
  sha256.

## How data flows

Each open page tells the server which channels it shows and how often (`rate`). The live source polls each PID at
the highest requested rate and packs up to 6 PIDs per CAN request. The BLE clone manages ~6.5 requests/s, which
gives ~20-40 values/s in total, so put fast channels (RPM, O2) on a high rate and slow ones (coolant, voltage)
on 1 Hz. Values reach the browser over Server-Sent Events (`/api/stream`). Derived channels (gear, fuel rate,
O2 activity, O2 dead, ...) are computed on the server.

The layout format is documented in [SCHEMA.md](SCHEMA.md); the Android Auto / head-unit app will render the same files.

**Phones and head units on your Wi-Fi:** start with `--host 0.0.0.0` and open `http://<PC-IP>:8780`. This exposes
the dashboard, including the clear-codes button, to your local network, so use a network you trust.

## Code-clear tracking

Clearing codes erases the evidence (codes, freeze frame, self-test results), so every clear is kept:

- **From this app** (PC, head unit or phone): the codes are read first, then cleared, and a `dtc_clear` row
  (`codes=…;pending=…;by=…`) goes into the running recording. The PC also appends to
  `reports/code-clears.jsonl`, so a clear made while nothing records is still listed.
- **From any other tool** (a garage scanner, another app): found in recordings from the car's monitor status
  (PID 01): the stored-code count drops from at least one to zero with the check-engine light off, confirmed by
  the next reading. A clear between two recordings is found the same way.
- **Where it shows:** a marker on the drive's charts and a list on the drive page, the **Clear history** on
  Diagnostics, Car health, and a "codes cleared" badge on Drives (`GET /api/clears` lists them all).
- **Stalls:** switching the engine off to clear codes looks like a stall, so a stop followed by a clear within
  two minutes is not counted as one.