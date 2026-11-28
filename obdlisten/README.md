# obdlisten: ELM327 listener and diagnosis tools

Command-line tools for cheap ELM327 OBD-II adapters: Bluetooth Classic (COM port), BLE or Wi-Fi/TCP.

```powershell
.\.venv\Scripts\python.exe -m obdlisten <command> (--ble MAC | --port COMx | --tcp HOST:PORT)
```

| Command | What it does |
|---|---|
| `scan` | Lists COM ports (with the paired device's name) and nearby BLE devices, marking likely OBD adapters |
| `probe [--sniff 5]` | Full capability report for the adapter and the car (below) |
| `stream [--pids 0C,0D] [--csv f.csv]` | Live terminal table of supported PIDs; multi-PID batching on CAN |
| `dashboard [--csv f.csv]` | Small local web dashboard at http://127.0.0.1:8765 (O2 chart, speed and voltage gauges); logs to CSV |
| `sniff --seconds 10` | Raw CAN bus monitor (`ATMA`), if the adapter supports it |
| `o2diag` | Readiness monitors, stored/pending codes, freeze frame, O2 self-test results |
| `term` | Type raw AT/OBD commands |

## Finding the adapter

- **Classic adapters** (most cheap blue ones) must be paired in Windows Bluetooth settings first (PIN `1234` or
  `0000`). Windows then creates an outgoing COM port.
- **BLE adapters** ("OBDBLE", Vgate iCar BLE, ...) don't pair in Windows and don't use a PIN. `scan` lists them;
  connect with `--ble <MAC or name>`.
- The ignition must be on (engine running is best). With the key off the adapter answers but the car doesn't.

## What `probe` finds out

- **Adapter:** reported version versus real behaviour (AT command matrix), commands it fakes with a bare `OK`,
  clone detection (`v1.5` was never a real ELM release), STN chip detection, battery voltage.
- **Car:** protocol, which ECUs answer, and every supported Service 01 PID with a decoded snapshot.
  Also: VIN / calibration ID / ECU name (Service 09), stored / pending / permanent codes, freeze-frame and
  on-board-monitor support, UDS identification DIDs, request throughput and multi-PID support, and optionally
  raw CAN traffic.
- **Output:** `reports/probe-*.md` (readable), `.json`, and `.log` (every byte sent and received).

The probe only reads. It never clears codes, writes adapter EEPROM, changes the baud rate or opens diagnostic
sessions.

## Analysis tools (work on recorded logs)

| Module | Purpose |
|---|---|
| `o2report <csv>` | O2 switching, inactive stretches, transition times, throttle snap / hold tests |
| `combined reports` | All dashboard logs merged: dropouts, trims, idle stability, charging |
| `carscan_analysis`, `pedal_events`, `stalls`, `leanout` `<folder>` | Car Scanner exports: dead-O2 time, pedal/throttle consistency, stalls, fuel trim with a dead sensor |
| `etc_check reports` | Pedal tracks D/E and throttle sensors consistency |
| `carscanner <folder>` | Inventory of a Car Scanner export |

Run each as `python -m obdlisten.<module> ...`.
