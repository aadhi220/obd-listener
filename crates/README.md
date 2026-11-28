# The PC program (Rust)

`obd-listener.exe` is one native program: the dashboard server, replay of recorded drives, the phone-sync
listener and the adapter tools. It serves the web app in `obddash/static/` and the layouts in
`obddash/layouts/` with the same HTTP API the pages were written against.

| Crate | Holds |
|---|---|
| `obdl-core` | Python-compatible number and time rules (`py`), the channel value type, PID decoders, the channel registry and derived channels, the four recording formats, drive summaries, overview and the car-health report. No network or OS code. |
| `obdl-adapter` | Transports (TCP, serial, BLE via btleplug), the ELM327 command layer with strict CAN parsing, diagnostics (readiness, freeze frame, on-board tests), BLE scan, COM ports, and the `listen` subcommands. |
| `obdl-sync` | The phone-sync listener (`docs/SYNC_DESIGN.md`): signed requests, the replay window, durable state, uploads, the pairing QR, port fallback, mDNS. |
| `obd-listener` | The exe: data folders and layout refresh, settings, the hub, live and replay sources, the HTTP server and SSE stream, the command line. |

## Build and run

```powershell
cargo build --release
```

```powershell
cargo test --workspace
```

```powershell
cargo run --release -- dash
```

Run from the checkout (the exe sits under `target\`), the data folder is the repository and the web files are
read from `obddash\static\` on disk, so frontend edits show on reload. A copied exe uses `Documents\OBD Listener`
and the web files built into it. `OBDL_HOME` overrides the data folder either way.

Commands:

| Command | Does |
|---|---|
| `obd-listener` | dashboard on the adapter used last, opens the browser |
| `obd-listener dash [--tcp H:P \| --ble MAC \| --port COMx \| --replay FILE] [--speed X] [--host H] [--http-port N] [--no-sync]` | dashboard |
| `obd-listener listen scan \| probe \| stream \| sniff \| o2diag \| term ...` | adapter tools (`--help` on each) |
| `obd-listener marks FILE\|FOLDER [--window S]` | MARK presses in recordings and what the car was doing |
| `obd-listener check-layouts` | sanity-check the bundled layouts |
| `obd-listener dev derive FILE` | every derived-channel value of a recording, as JSON lines (for the parity harness) |

## Parity with the Python server

The Python server in `obddash/` stays in the repository as the reference. `parity/run.py` runs both servers
against copies of your recordings and compares their answers: channels, layouts and the layout save rules, error
answers, the drive list, every drive overview, the health report, replay overview and history, the live
snapshot after pause and seek, and the derived-channel trace of every recording.

```powershell
cargo build --release
```

```powershell
.\.venv\Scripts\python.exe parity\run.py
```

By default it reads the recordings in the main checkout (`reports\`, `carscanner-export\`) and in
`Documents\OBD Listener\reports\`; `--data FOLDER` picks others. The recordings are copied to a temporary folder
that is deleted afterwards. The full report goes to `parity\out\` (gitignored, as it holds values from your
drives).

Deliberate differences from the Python server:

- `/api/info` has `runtime` (and `python: null`); the Settings page shows the runtime.
- Only the Rust exe has the update check (`update.rs`): `GET /api/update` asks the GitHub API for the latest
  public release, `POST /api/update/download` saves its exe to Downloads after checking it against
  `SHA256SUMS.txt` (`GET /api/update/progress` while it runs), `POST /api/update/reveal` shows it in Explorer.
  Downloading and revealing are refused unless the request comes from this PC. A debug build takes
  `OBDL_UPDATE_AS=0.5.0` to pretend to be an older version.
- Both fall back the same way when Windows has reserved 8780 (requested, remembered, 8780, 18780-18789, any
  free port). The Rust exe also notices when OBD Listener already runs on a port and opens that copy instead.
- The sync listener advertises itself over mDNS and answers malformed requests with JSON errors instead of
  dropping the connection.
- Error texts for unreadable recordings read differently (the harness checks that there is an error, not its
  wording).
