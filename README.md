# obd-listener

An OBD-II toolkit for cheap ELM327 adapters (BLE, classic Bluetooth, Wi-Fi or USB) and any OBD-II petrol car. It
was built to chase down an intermittent upstream O2 sensor fault, so the diagnosis tools lean that way:

| Part | What it is | Docs |
|---|---|---|
| **obd-listener** (Rust) | The PC program: one native exe with the dashboard server, replay, phone sync and the adapter tools. Workspace in `crates/` | [crates/README.md](crates/README.md) |
| **obdlisten** | Command-line listener: adapter capability probe, live stream, CAN sniff, small web dashboard, and the O2 / P0134 diagnosis tools | [obdlisten/README.md](obdlisten/README.md) |
| **obddash** | Web app: live dashboard with JSON layouts and a drag-and-drop editor, a Drives library with replay, Diagnostics (codes, readiness, freeze frame, on-board tests), Car health trends, adapter setup with scanning, and phone sync | [obddash/README.md](obddash/README.md), [layout schema](obddash/SCHEMA.md) |
| **android** | Native Android head-unit app (Android 5+, no libraries, ~100 KB). Renders the same layouts inside a safe area you set for each edge of the screen, talks BLE, classic Bluetooth or TCP, records every drive with a MARK button. The same APK has a phone mode that pairs with the head unit by QR code, for the [device sync design](docs/SYNC_DESIGN.md) | [android/README.md](android/README.md) |

```
  BLE / Bluetooth / Wi-Fi ELM327  ─┬─► obdlisten (CLI, probe, analysis)
                                   │
                                   ├─► obddash (web app :8780) ◄── layouts ──► android head-unit app
  recorded CSV logs (replay) ──────┘                          ◄── drives (via the phone) ──┘
```

## Downloads

Ready-built files are on this repo's [Releases](https://github.com/aadhi220/obd-listener/releases) page.

- **`obd-listener-<version>-windows-x64.exe`:** one native file (no Python) containing the dashboard and the
  adapter tools.
  - Double-click to open the dashboard in your browser; choose the adapter on its Connection page.
  - Subcommands: `dash`, `listen` (scan, probe, stream, sniff, o2diag, term), `marks`, `check-layouts`.
  - Data folder: `Documents\OBD Listener`.
- **`obd-dash-<version>.apk`:** the head-unit / phone app, signed with the release key.
- **`SHA256SUMS.txt`:** checksums of both; the in-app updates check downloads against it.

### Updating

Neither program updates by itself. Each one has a **Check for updates** button that asks the GitHub API for the
latest release of the public repo and compares its tag with the installed version.

- **PC:** Settings & about → Updates. **Download** saves the new exe to your Downloads folder after checking its
  SHA-256; close the running one and start the new one. A daily check (on by default, switchable on that page)
  shows "Update available" in the sidebar.
- **Head unit and phone:** settings panel (head unit) or App updates (phone) → **Download and install x.y.z**.
  The app downloads the APK, checks its SHA-256 and hands it to Android's installer, which asks you to confirm.
  The first time, Android asks you to allow installs from OBD Dash. A daily check (only with a network) draws a
  ring around the status dot when a newer release exists.

## Building a release

```powershell
powershell -ExecutionPolicy Bypass -File packaging\build.ps1
```

The script runs the Rust tests, then writes the exe, the APK and `SHA256SUMS.txt` to `release\<version>\`
(gitignored).

- **Exe:** `cargo build --release -p obd-listener`. The web app (`obddash/static/`) and the bundled layouts are
  built into the exe; `reports/` and `carscanner-export/` never are.
- **APK signing:** release signing reads `android\signing.properties` (gitignored), which points at the keystore
  in `..\obd-listener-signing\`.
  - **Back up that folder.** Losing the key means users must uninstall to get updates.
  - Without the file, the APK is signed with the debug key and the script warns.
- **Version:** bump `version` in the root `Cargo.toml` (`[workspace.package]`; the script takes it from there),
  `__version__` in `obddash\__init__.py`, and `versionCode`/`versionName` in `android\app\build.gradle.kts`.
- **Publishing:** tag the release commit and run
  `gh release create v<version> --repo aadhi220/obd-listener --notes-file <notes>` with the three files. The
  in-app update check reads this repo's latest release and expects these asset names.

## Requirements

- **Windows 10/11**: everything was developed and tested there.
- **Rust** (stable, via [rustup](https://rustup.rs); tested with 1.100) and the MSVC build tools, for the PC program.
- **Python 3.10+** (tested on 3.13), only for the parity harness, the layout generator and the analysis scripts.
  The Python parts are plain Python plus `bleak`.
- **Bluetooth** for a BLE or classic adapter (BLE needs a Bluetooth 4.0+ radio). Replaying recordings needs nothing.
- **Android app only:** Android Studio (for its bundled JDK and the Android SDK platform 36). The Gradle wrapper
  in `android/` downloads Gradle 9.3.1 and the Android Gradle plugin 9.1 on first build.

## Setup

```powershell
git clone git@github.com:aadhi220/obd-listener.git
cd obd-listener
cargo build --release
```

Check the build: the tests, and the layout checker over every bundled layout (expected: `OK` for each).

```powershell
cargo test --workspace
```

```powershell
.\target\release\obd-listener.exe check-layouts
```

For the Python tools (parity harness, layout generator, analysis scripts):

```powershell
python -m venv .venv
```

```powershell
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
```

## Quick starts

### 1. The dashboard

```powershell
cargo run --release -- dash
```

Open http://127.0.0.1:8780 (the console prints the real address if Windows has reserved that port). On the **Connection** page pick the adapter type, press **Scan** (Bluetooth LE) or
**List ports** (COM), and **Connect**. The dashboard reconnects to that adapter on its next start. Pick a layout
top-left on the **Dashboard**; **Edit** changes it. Without a car, play a recording from **Drives**.

**Your car.** Nothing car-specific is built in. The estimated gear and the fuel estimate stay empty until you
fill in **Settings → Your car**:

- **Gear ratios:** km/h at 1000 rpm in each gear, first gear first. **Measure from my drives** works them out from
  your recordings (it looks for the speed-to-rpm ratios you hold most often), so record a few drives that use every
  gear first, then check the numbers and save.
- **Engine size and fuel** (petrol, E10 or E20) for the speed-density fuel estimate.
- **Name**, optional, shown in reports.

These are saved in the dashboard's `settings.json`. The head-unit app has the same fields in its settings panel,
and **Sync layouts** copies them from the PC.

### 2. The real car from the command line

1. Plug in the adapter and switch the ignition on.
2. Find it:
   ```powershell
   .\target\release\obd-listener.exe listen scan
   ```
3. Probe the adapter and the car (writes a report to `reports/`):
   ```powershell
   .\target\release\obd-listener.exe listen probe --ble AA:BB:CC:DD:EE:FF
   ```
4. Dashboard on the real adapter:
   ```powershell
   .\target\release\obd-listener.exe dash --ble AA:BB:CC:DD:EE:FF
   ```

BLE adapters don't pair in Windows and have no PIN. Classic Bluetooth adapters must be paired first (PIN
`1234`/`0000`) and are then used with `--port COMx`.

### 3. Replay a recorded drive

```powershell
.\target\release\obd-listener.exe dash --replay reports\headunit\drive-YYYYMMDD-HHMMSS.csv --speed 4
```

This works with dashboard recordings, head-unit uploads, `listen stream --csv` logs and Car Scanner app exports.
You can also open **Drives** in the dashboard and press **Play**.

A timeline at the bottom shows the drive's speed and RPM, with MARK presses in red. Drag it to skip to the
part you want to show. Jumping to a point restores the gauges, the charts' history and the derived channels as
they were at that moment. The head-unit app has the same replay for drives recorded on the unit (Settings →
Replay a drive).

### 4. Head-unit app

Build it, using Android Studio's bundled JDK:

```powershell
cd android; $env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'; .\gradlew.bat assembleRelease
```

- **Output:** `android\app\build\outputs\apk\release\app-release.apk`.
- **Install:** copy it to the head unit and install it (allow unknown sources), or use `adb install -r <apk>`.
- **First run:** choose head unit or phone. On the head unit, tap the status dot (top right) for settings: the
  adapter (with **Scan**), layout, the safe area (an editor for all four edges), recording and upload.
- **Testing and the emulator:** [android/README.md](android/README.md) covers the `headunit` emulator profile
  (1024×600, 1 GB).

**Syncing layouts and uploading drives** between the head unit and the PC needs the dashboard reachable on your
Wi-Fi:

```powershell
.\target\release\obd-listener.exe dash --ble AA:BB:CC:DD:EE:FF --host 0.0.0.0
```

Then enter `http://<PC-IP>:8780` in the app's settings. This exposes the dashboard, including uploads and
clear-codes, to your local network, so only do it on a network you trust.

## Ports

| Port | Service |
|---|---|
| 8780 | dashboard; if Windows has reserved it, the remembered port, 18780-18789 or any free port; the one that worked is remembered in `settings.json` and printed at start |
| 8765 | the Python `obdlisten dashboard` (dev tool, not in the exe); falls back to 18765 or any free port |
| 8790 | sync listener for paired phones: on the head unit, and in the dashboard on the PC (only once a phone is paired); if taken or reserved, 8791-8799, 18790-18799 or any free port, remembered and put in the pairing QR. Advertised over mDNS as `_obdsync._tcp` |

Everything on the PC binds to `127.0.0.1` unless you pass `--host 0.0.0.0` (the sync listener binds all
interfaces). On Windows, Hyper-V/WSL can reserve port ranges (check with
`netsh interface ipv4 show excludedportrange protocol=tcp`); the dashboard and the sync listener fall back
automatically and print each port they skip. A port you pass with `--http-port` is tried first. If OBD Listener
is already running, a second start opens the running one in the browser instead.

## Repository layout

```
crates/       the PC program in Rust: obdl-core (decoders, channels, recordings, analysis),
              obdl-adapter (transports, ELM327, diagnostics, `listen` tools), obdl-sync (phone sync),
              obd-listener (the exe: HTTP server, live and replay sources, CLI)
parity/       harness comparing the Rust and Python servers on your recordings (output in parity/out/, gitignored)
obdlisten/    Python listener CLI, transports, ELM327 layer, decoders, analysis tools (reference and dev tools)
obddash/      the web app the exe serves: static/ (css/, js/pages/, js/lib/), layouts/ (bundled layouts),
              plus the Python reference server, make_layouts.py, check_layouts.py, marks.py
android/      head-unit app (Kotlin, Gradle wrapper)
tools/        sync_client.py (tests a listener as the phone would), sync_test_listener.py (plays the head unit for the phone),
              mechanic_report.py (a self-contained HTML O2-sensor report for a workshop, from your drives)
docs/         SYNC_DESIGN.md: device sync design and status
reports/      local only (gitignored): probe reports, logs, recordings, head-unit uploads
```

## Data and privacy

`reports/` and `carscanner-export/` hold your car's logs and recordings. Car Scanner exports also contain GPS
locations. Both folders, the dashboard's `settings.json` (your adapter address) and `sync/` (pairing keys) are
gitignored and never committed. Nothing is sent to the internet; the update check only asks the GitHub API for
the latest public release (and downloads it when you tap Download).

## Safety

The tools only read from the car, except **Clear codes**, which is offered in obddash and the head-unit app and
always asks for confirmation first. Don't operate the dashboard or tap MARK in a way that takes your attention
off the road.

## Licence

MIT: see [LICENSE](LICENSE).
