# Rust backend: plan

Goal: the PC side of OBD Listener ships as one small native exe (`obd-listener.exe`) that serves the same web app,
the same HTTP API and the same phone-sync protocol as the Python `obddash` server. The pages in `obddash/static/`
and the layout JSON files stay as they are.

Work happens on the branch `rust-backend` (a git worktree at `.claude/worktrees/rust-backend`, so the main checkout
stays on `main`). Nothing is pushed or released without asking.

## 1. Crate layout

A Cargo workspace at the repo root (`Cargo.toml`, `crates/`, `target/` gitignored):

| Crate | Kind | Holds | Main deps |
|---|---|---|---|
| `obdl-core` | lib, no I/O deps | `Value` type, PID decoders, DTC decoding, channel registry and derived channels, ELM reply parser (strict CAN, ISO-TP), the four recording loaders, drive summaries, overview, health report, Python-compatible helpers (rounding, `float()`, `fromisoformat`, local time) | `csv`, `chrono`, `serde_json` |
| `obdl-adapter` | lib | `Transport` trait with TCP, serial and BLE; `Elm327` session (init, connect, supported PIDs, batched reads, DTCs, clear); diag services (readiness, freeze frame, monitor tests); BLE scan; COM port list | `serialport`, `btleplug`, `tokio` (BLE only) |
| `obd-listener` | bin | data paths and layout refresh, settings, hub, live and replay sources, dashboard HTTP server and SSE, sync listener, QR encoder, mDNS advert, CLI | `axum`/`hyper`, `tokio`, `socket2`, `hmac`, `sha2`, `mdns-sd`, `include_dir`, `winresource` (build) |

The core crate has no network or OS code, so the parity-sensitive logic (decoders, derived channels, analysis)
is unit-tested fast and in isolation. The ELM parser lives in core too, because it is pure and the strict-CAN
rules need the most tests.

Threading follows the Python design: the hub is a `Mutex` + `Condvar`; live and replay sources run on their own
OS threads with blocking adapter I/O; HTTP runs on a small tokio runtime. BLE bridges btleplug's async API into the
blocking `Transport` with a runtime handle, like `BleTransport` does with its asyncio loop.

Static files and the bundled layouts are embedded in the exe. A dev build run from the checkout serves
`obddash/static/` from disk instead, so frontend edits show without a rebuild.

## 2. What moves and what stays

**Moves to Rust (same behaviour, same files on disk):**

| Python | Rust |
|---|---|
| `obddash/server.py` | `obd-listener::http` (every route below, same JSON, status codes and headers) |
| `obddash/sources.py` | `hub`, `source::{idle,live,replay}`, `obdl-core::recording` |
| `obddash/channels.py` | `obdl-core::channels` |
| `obddash/analysis.py` | `obdl-core::analysis` (reads and writes the same `cache/drives.json`, version 3) |
| `obddash/sync.py`, `syncproto.py` | `obd-listener::sync` (same `sync/state.json`, `received.json`) |
| `obddash/qr.py` | `obd-listener::qr` (checked module-for-module against the Python SVG) |
| `obddash/marks.py` | `obd-listener marks <file|folder>` |
| `obddash/check_layouts.py` | `obd-listener check-layouts`, plus a `cargo test` over the bundled layouts |
| `obdlisten/transport.py`, `elm.py`, `decoders.py`, `diag.py` | `obdl-adapter`, `obdl-core::{elm,decoders}` |
| `obdlisten/paths.py`, `netutil.py` | `obd-listener::paths`, exclusive-bind helper |
| `obdlisten/carscanner.py` (loader only) | `obdl-core::recording` |
| `packaging/obd_listener.py` | the binary's `main` (no args = dashboard + open browser) |

**Stays Python:**

- `obddash/make_layouts.py`: a dev-time generator for the layout JSON, not shipped.
- `tools/sync_client.py`, `tools/sync_test_listener.py`: protocol test tools. `sync_client.py check-laptop` becomes
  one of the Rust listener's acceptance tests.
- `tools/mechanic_report.py` and the one-off analysis scripts in `obdlisten/` (`carscan_analysis`, `combined`,
  `leanout`, `o2report`, `pedal_events`, `stalls`, `etc_check`).
- The Python `obddash` server itself, for now: the parity harness needs it as the reference. Removing it is a
  later decision, after the Rust exe has shipped once.

**Dropped:** `obdlisten/dashboard.py` + `dashboard.html` (`listen dashboard`), the old single-page dashboard that
`obddash` replaced. PyInstaller spec, `version_info.txt` and `requirements-build.txt` once packaging moves.

## 3. API surface (unchanged)

`/`, `/static/*`, `/api/channels`, `/api/stream` (SSE, ~20 updates/s per client), `/api/layouts` +
`/api/layouts/<name>` GET/PUT/DELETE (built-in protection, `layout_info`), `/api/source` GET/POST,
`/api/subscribe`, `/api/record`, `/api/dtc`, `/api/dtc/clear`, `/api/diag`, `/api/replay` (+ `/overview`,
`/history`), `/api/drives` (+ `/overview`, `/file`, `/delete` to `reports/.trash`), `/api/health`, `/api/info`,
`/api/ports`, `/api/scan/ble`, `/api/upload`, `/api/sync`, `/api/sync/{pair,cancel,unpair,name}`. Local-only
checks stay on `/api/sync*` and `/api/drives/delete`.

Sync listener: `GET /sync/v1/hello`, `/manifest`, `/drives/<name>` (Range), `PUT /sync/v1/drives/<name>?source=`,
HMAC-SHA256 over `OBDSYNC1\nMETHOD\ntarget\ncounter\nnonce\nsha256(body)` with the request target exactly as
sent, the 64-entry replay window restored from the saved counter, state saved (temp file, fsync, rename) before
answering, trust-on-first-use pairing only while the QR is up, `Connection: close` with a graceful close, port
8790 → 8791-8799 → 18790-18799 → any free port, remembered and put in the `obdsync://pair` QR.

## 4. Parity details I'll match on purpose

These are the places where a straight rewrite would drift from Python's output:

- **Int vs float.** `analysis.load` only applies the plausibility filter to floats, `window()` only rounds floats,
  and live-decoded PIDs give ints (speed, coolant) while head-unit CSVs give floats. `Value` keeps `Int`, `Float`,
  `Text` and `Bool` apart, and the analysis code does the same `isinstance` checks.
- **`round()`** is round-half-even on the exact binary value. `py_round(x, n)` reproduces it and is tested against
  a table generated by Python.
- **`statistics.mean`/`pstdev`** compute exactly, then round once. They get exact summation (fsum-style), so idle
  rpm means don't flip on a .5.
- **`float()`** accepts surrounding whitespace, `inf`/`nan`, and `_` separators; **`datetime.fromisoformat`** and
  **`fromtimestamp`** use local time. Both get small Python-compatible parsers.
- **Truthiness** in derived channels: `baro or 99`, `rpm or 0`, `if g("monitor")`.
- **Ordering:** JSON keys in insertion order (`serde_json` `preserve_order`), recordings newest first with name
  ties reversed, `min()` keeping the first minimum for the gear match.
- **Error strings** (bad files in `/api/drives`) will read differently. The harness checks that an `error` is
  present, not its text.

## 5. Parity harness

`parity/` in the repo (code only; its output and data copies are gitignored, and it never reads from or writes
into the repo's `reports/` or `carscanner-export/`):

1. `parity/run.py --data <folder>...` copies the given recordings (default: `reports/`, `carscanner-export/`, and
   `Documents\OBD Listener\reports\`) into two temp data folders with `shutil.copy2`, so names and mtimes match.
2. Starts `python -m obddash --no-sync` and `obd-listener dash --no-sync` on free ports (picked by binding port 0,
   so the Windows reserved ranges don't matter), each with its own `OBDL_HOME`.
3. Compares parsed JSON (numbers by value, `5 == 5.0`; `mtime` within 1 µs; `generated` and `/api/info` skipped):
   `/api/channels`, `/api/layouts` and every layout, `/api/drives`, `/api/drives/overview` for every recording,
   `/api/health`, `/api/source`.
4. Replays every recording on both: compares `/api/replay/overview`, `/api/replay/history` at several `to`/`span`
   points and channel filters, and the full SSE snapshot (raw + derived channels) after pause + seek to fixed
   positions. A paused seek is deterministic: it replays the 90 s pre-roll instantly.
5. **Derived-channel trace:** a small Python script and a hidden `obd-listener dev derive <file>` both push every
   event of a recording through `Derived` and print each output as JSON lines; the harness diffs them. This covers
   gear, boost, trims, fuel rate, km/L, O2 activity and O2 dead on every sample, not just at seek points.
6. Writes a summary to the console and a diff report to `parity/out/` (gitignored). Exit code 0 only if everything
   matches.

Committed Rust unit tests use small synthetic fixtures, never your drives.

## 6. Milestones

Each one ends with `cargo test` green and the harness passing for everything built so far. I'll commit at each
milestone on `rust-backend`.

1. **Skeleton.** Workspace, data paths (`OBDL_HOME`, Documents when packaged, repo when run from the checkout),
   layout refresh into the user folder (built-in/retired-hash rules), settings.json, exclusive bind, static
   serving, `/api/channels`, `/api/layouts*`, `/api/info`. Harness scaffold.
2. **Core data.** Decoders, channels and `Derived`, the four recording formats, the Python-compat helpers, the
   derived-trace comparison.
3. **Drives and health.** Summaries with the shared cache, overview, health report, `/api/drives*`,
   `/api/health`, `/api/upload`. Harness: full drives and health comparison over all your recordings.
4. **Hub and replay.** Hub, SSE, subscriptions, recording to CSV, replay with pause, speed, seek, pre-roll,
   overview and history, `/api/source`, `/api/replay*`. Harness: replay comparisons.
5. **Adapter.** TCP, serial and BLE transports, ELM327 with strict CAN parsing, the priority scheduler (up to 6
   PIDs per CAN request, idle keepalive, 8 misses = car gone), DTC read/clear, diag, `/api/ports`,
   `/api/scan/ble`. Tested against a fake ELM327 over TCP that answers from the exchanges in your adapter logs
   (local only), then by you in the car with the BLE adapter.
6. **Phone sync.** Protocol, QR, listener, port fallback, durable state, mDNS advert, `/api/sync*`. Tested with
   `tools/sync_client.py check-laptop` against the Rust listener, then with your phone.
7. **CLI, packaging, docs.** The `listen` subcommands per decision B below, `marks`, `check-layouts`;
   `packaging/build.ps1` building `cargo build --release` with a Windows version resource; READMEs updated. I'll
   report exe size and start-up time against the 10.8 MB PyInstaller exe.

## 7. Decisions (my defaults; say if you want otherwise)

**A. Dashboard port fallback.** Try the remembered port (default 8780). If the bind fails because Windows reserved
it (WSAEACCES), fall back to 18780-18789, then any free port, and remember the one that worked in
`settings.json` so the head unit's saved URL keeps working. If the bind fails because the port is in use
(WSAEADDRINUSE) and it's another OBD Listener (checked with `/api/info`), open the browser on it and exit
instead of starting a second copy. The console and the browser always use the real port. An explicit
`--http-port` is used as given, with no fallback.

**B. `obdlisten` CLI.** Port `scan`, `o2diag`, `sniff` and `term` now: once the adapter layer exists they are thin
glue. Port `probe` and `stream` in milestone 7 as well, so the Rust exe can replace the Python one in a release
without losing `obd-listener listen probe`. Drop `listen dashboard`. Leave the analysis scripts and `tools/` in
Python. (The alternative is shipping the Rust exe without `listen` and pointing people at the Python checkout
for adapter tools until later.)

**C. The "Running on … Python x.y" line.** The Settings page prints `Python ${info.python}`. Unchanged, the Rust
build would show something like "Python native". I suggest a one-line change in `pages/settings.js` that prints
`info.runtime` when present (`Rust 1.100, native`), with `python` still returned for older pages. That's the only
frontend edit in the plan; say no and I'll leave the file alone.

**D. mDNS on the laptop.** The Python listener doesn't advertise (`SYNC_DESIGN.md` milestone 6 says so); the phone
finds the laptop by last address or by scanning the /24. The Rust listener would advertise `_obdsync._tcp` with
`id` and `v=1`, which the phone app already looks for. That makes discovery faster on Wi-Fi with no app change.
Default: add it, and update `SYNC_DESIGN.md`.

## 8. Risks

- **BLE on Windows** with btleplug instead of bleak: connect retries, write-with/without-response and notify
  behave differently enough that this needs a run with your adapter before release.
- **Graceful close on the sync port.** Python shuts down the write side and drains the socket so the phone always
  reads the end of a response. hyper's close is close to that; `check-laptop` and a real phone upload will
  confirm it, or the sync listener gets a small hand-written HTTP/1.1 loop for exact control.
- **Timezone-dependent fields** in health (`day`, `when`) use local time; the harness runs both servers on the same
  PC, so they compare like for like.
