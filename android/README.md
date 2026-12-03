# OBD Dash for the head unit (Android)

This is a native app that runs **on the head unit itself** and talks straight to the BLE OBD adapter. It renders
the same layout JSON as the PC dashboard (`obddash`).

- **Light:** no libraries, plain Canvas. The release APK is about 100 KB, aimed at a 1 GB RAM / slow-CPU unit.
- **Android support:** 5.0 and up, including Oreo units that report themselves as Android 11.
- **Safe area:** the dashboard, its buttons and every settings panel stay inside a box you set for each side of
  the screen; nothing is drawn outside it, and a touch that starts outside it is ignored. The default leaves out
  the bottom 30 %. Settings → **Edit safe area** opens a full-screen editor: drag an edge of the box, or use the
  − / + buttons for each side (1 % steps), then Save.
- **Default layout:** `drive-headunit` (1024×420 = the top 70 % of 1024×600). The other built-in layouts each
  target one problem (hesitation, O2 test, rough idle, mixture, throttle, overheating, charging, economy).

## Install on the head unit

Releases from 0.1.0 are signed with the release key. A unit that has an older debug-signed build refuses the
update ("App not installed"). Upload its recordings first, uninstall the old app, then install the new one.
Settings and recordings on the unit are lost in that one-time reinstall.

1. Copy `obd-dash-<version>.apk` (from the releases page) or `ObdDash.apk` to a USB stick or the unit's storage, open it with the file manager, and allow
   "install from unknown sources" when asked.
   Or with adb over Wi-Fi: `adb connect <unit-ip>:5555` then `adb -s <unit-ip>:5555 install -r ObdDash.apk`.
2. Open **OBD Dash**. Allow the location/Bluetooth permission. On Android 6-11 that is how BLE access works;
   the app never uses location.
3. Choose your adapter: tap the status dot (top right) or long-press anywhere to open settings, then use **Scan**
   (Location must be switched on for scanning on Oreo-era Android) and pick it (cheap ELM327 dongles often
   show up as **OBDBLE**, **OBDII** or **V-LINK**). Until then the status says no adapter is chosen.

## Updating

Open settings (tap the status dot). **App updates** at the top shows the installed version and **Check for
updates**. When a newer release exists it offers **Download and install x.y.z** with its notes: the app
downloads `obd-dash-<version>.apk` from the public releases over HTTPS, checks its SHA-256 against the release's
`SHA256SUMS.txt`, then Android's installer asks you to confirm. On Android 8+ the first update asks you to
allow installs from OBD Dash (**Allow installs** opens that switch). Your settings and recordings are kept.

Nothing is downloaded or installed without a tap. A quiet check runs at most once a day when there is a network
and only draws a ring around the status dot. On the phone the same panel is at the bottom of the phone screen.

An install signed with another key (a debug build) can't take the update; Android refuses it and the panel says
so.

## Using it

- **Swipe left/right** to change page.
- **Status dot:** green = live, amber = connecting or waiting for ignition, red = error. Tap it for settings.
- **Settings:**
  - Data source: the Bluetooth adapter (with **Scan**), or a Wi-Fi adapter (`host:port`).
  - Layout picker, and **Sync layouts** from the PC dashboard (start `obddash` with `--host 0.0.0.0` and enter
    `http://<PC-IP>:8780`).
  - Safe area: which part of each edge (left, top, right, bottom) the app leaves alone.
  - Read codes, and Clear codes (asks for confirmation).
- **Trouble-codes widget:** tap it to read codes.

## Recording

- **When:** every drive is recorded automatically, one CSV per ignition cycle: recording starts when the car
  answers. If the adapter drops out and the car answers again within 2 minutes, the same file continues (the REC
  pill hides meanwhile); after a longer silence the drive is finished and the next one gets a new file.
- **Bad replies are dropped:** a reply that lost characters or a frame on the way from the adapter is thrown
  away rather than decoded into an impossible value (the same rule applies in the PC tools).
- **Where:** `Android/data/com.obdl.dash/files/rec/` on the unit, so it's reachable over USB or a file manager.
  The oldest files are deleted beyond 300 files or 300 MB (about 100 hours of driving).
- **What:** every value the adapter delivers, plus a 1 Hz core set of 17 channels (rpm, speed, MAP, load,
  temperatures, trims, both O2 sensors, pedal, throttle, timing, voltage, fuel status), whatever page is open.
- **REC · MARK** pill (top-left): shows the recording time. **Tap it the moment a hesitation or stall happens.**
  It writes a `mark` row, flashes "MARKED #n" and saves to storage immediately.
- **Upload:** in settings, **Upload recordings to PC dashboard** sends finished drives to `obddash`
  (`http://<PC-IP>:8780`, started with `--host 0.0.0.0`). They land in `reports/headunit/` and show up in the PC
  dashboard's **Source → replay** list. Uploaded files move to `rec/uploaded/`.
- **On the PC:** `python -m obddash.marks reports/headunit` prints every MARK with ±10 s of rpm, speed, pedal,
  throttle, MAP, trims, O2 and fuel status.
- Recording can be switched off in settings, or with `--es record 0`.

## Replay

Settings → **Replay a drive** lists the unit's recordings (newest first, uploaded ones included). Pick one and
the dashboard plays it, with a replay bar at the bottom of the usable area (never in the dead strip).

- **Buttons:** play/pause, −10 s / +10 s, **M ▶** (next MARK, starting 5 s before it), the speed (taps cycle
  1×, 2×, 4×, 8×, ½×), and ✕ to go back to live data.
- **Timeline:** tap or drag it to seek. It shows the drive's speed (blue) and RPM (orange) with MARKs in red. The
  time shows the position, the length and the recording's clock time.
- **After a seek:** gauges, charts and derived channels (gear, O2 dead...) are rebuilt from the preceding 2
  minutes, so the screen matches that moment.
- **Live data:** polling and recording pause while replaying, and a replay is never written into a new
  recording.
- **Testing:** `--es replay drive-20261124-020946.csv` (or `latest`) starts a replay from adb.

## Phone mode and pairing

The same APK also runs on a phone. On first launch it asks how the device is used: **Head unit** (everything
above) or **Phone**. Phone mode carries drives from the head unit to a laptop with no server (see
[docs/SYNC_DESIGN.md](../docs/SYNC_DESIGN.md)), and is a full dashboard of its own.

**Your car (phone screen):**

- **Live dashboard:** the same layouts as the head unit, full screen, with no dead strip. It defaults to the
  PC-size `drive` layout.
  - It connects to the OBD adapter itself and records drives like the head unit.
  - Settings (the dot, top right) cover the adapter, layout, recording, replay and codes.
  - The adapter takes one connection, so use it when the head unit isn't connected.
- **Replay a drive:** the timeline replay from the head unit, over the phone's own recordings and the drives it
  collected from head units.
- **Trouble codes:** reads stored and pending codes and shows them. If the car is still connecting, it asks
  again once the car answers. **Clear codes…** always asks first.
- **Back / ✕** return to the phone screen.

- **Upgrades:** an install that already has settings stays a head unit without asking.
- **On the head unit:** go to Settings → **Phone sync** → **Pair a phone**. A QR code appears in the top of the
  screen for 2 minutes. It holds an `obdsync://pair?v=1&id=…&name=…&key=…&port=8790` link with a fresh 32-byte
  key.
- **The key stays pending** until the phone's first sync, or until **Cancel code** or a newer code replaces it.
- **On the phone:** point the normal camera app or Google Lens at the code, tap the link, then tap **Pair**. If
  the camera shows the link only as text, copy it and tap **Paste pairing link** in the app.
- **Bad codes are refused:** malformed links, other app versions, and a code from the same device.
- **Two separate lists:** "listeners" on the phone and "phones" on the head unit, so switching a device's mode
  never mixes keys.
- **Sync listener (head-unit mode):**
  - Listens on port 8790 while the app runs, and advertises itself over mDNS as `_obdsync._tcp`.
  - Paired phones can ask for `hello` and the drive manifest, and download finished drives, resuming with
    `Range`.
  - Every request must be signed with the pairing key. Unknown devices, wrong keys and replayed requests get a
    bare 401.
  - A phone's first valid request binds the pending pairing code to it.
  - Settings → Phone sync shows the listener's addresses, its mDNS name, and each phone's last sync.
  - `tools/sync_client.py` tests the listener from a PC (`adb forward tcp:28790 tcp:8790` for the emulator).
- **Phone sync (phone mode):**
  - When the app opens, and right after pairing, the phone looks for each paired head unit. It tries the last
    address, then mDNS, then scans its own hotspot or Wi-Fi network.
  - It copies drives the phone doesn't have yet into `Android/data/com.obdl.dash/files/drives/<head unit id>/`.
  - Interrupted downloads resume, and every file is checked against the head unit's sha256 before it's kept.
  - Each paired device shows its status (looking, syncing n/m, done, not found, error) with Sync and Stop
    buttons.
  - **Laptops:** a paired laptop (obddash → Phone sync → Pair a phone) gets the drives instead. After pulling from
    head units, the phone sends every drive the laptop doesn't list, including the phone's own recordings, and
    counts the ones a laptop has confirmed.
  - **Testing:** `tools/sync_test_listener.py` plays the head unit from a PC. Use
    `adb reverse tcp:28791 tcp:28791` plus `--es synchost 127.0.0.1` on PhoneActivity, because the emulator's
    own route to the PC truncates responses.
- **Unpairing:** either side can unpair, which discards the key. **Switch to phone mode** / **Switch to
  head-unit mode** changes the mode later.

## Layouts

The built-in layouts (the `-headunit` ones are sized for the usable 1024×420 area) are `drive` for everyday
driving and one per problem: `hesitation`, `o2-test`, `rough-idle`, `mixture`, `throttle`, `overheating`, `charging`
and `economy`. See [obddash/README.md](../obddash/README.md) for what each shows. Pick one in settings, or design
your own in the PC dashboard and **Sync layouts**. Sync mirrors the PC: layouts removed there are removed here too.

The app only reads the values the current layout shows, so a problem-specific layout also makes the recording
of those values faster (fewer values share the adapter's ~6 requests a second).

## Develop / test on the emulator

Point the app at a Wi-Fi adapter, or play recordings on it with **Replay a drive**.

```powershell
cd android; $env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'; .\gradlew.bat assembleDebug
```

Unit tests (version comparison and checksum checks) run on the PC:

```powershell
cd android; $env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'; .\gradlew.bat testDebugUnitTest
```
```powershell
C:\adb\adb.exe -s emulator-5554 install -r app\build\outputs\apk\debug\app-debug.apk
```
```powershell
C:\adb\adb.exe -s emulator-5554 shell am start -n com.obdl.dash/.MainActivity --es source tcp --es tcp 192.168.0.10:35000 --es safearea "0,0,0,30"
```

The emulator profile `headunit` (1024×600, 1 GB RAM, Android 10) mimics the unit (10.0.2.2 is the PC as seen
from the emulator). The same `--es` extras (`source`, `tcp`, `ble`, `layout`, `dash`, `mode` = `headunit` or `phone`) also work
on the real unit. `safearea` takes the left, top, right and bottom margins in percent; the older `safe` sets
the bottom one only. `--ez pair true` opens the pairing QR directly. A debug build also takes
`--es updateas 0.5.0` to pretend to be an older version and try the update flow against the real releases (an
empty value clears it); Android then refuses the release APK because its signing key differs from the debug key. To try the phone side on the
emulator:

```powershell
C:\adb\adb.exe -s emulator-5554 shell "am start -a android.intent.action.VIEW -d 'obdsync://pair?v=1&id=0123456789abcdef0123456789abcdef&name=Test&key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8&port=8790'"
```

Always pass `-s emulator-5554` when a phone is also plugged in, so adb doesn't pick the phone.

## Code map

Three Gradle modules:

| Module | What |
|---|---|
| `obd/` | Library, package `com.obdl.obd`. Talks to the adapter and the car. No screens. |
| `dash/` | Library, package `com.obdl.dash`. Every screen and feature, and the bundled layouts. |
| `app/` | The app this repo releases (`com.obdl.dash`): `dash` plus the in-app updater. Version, signing and the launcher icon live here. |

A build adds its own parts to the shared screens through `Extension` (`dash/.../Extension.kt`), registered in its
`Application` class. The updater is one: `app/.../DashApp.kt` registers it, and the screens call its hooks for the
daily check, the update notice and the App updates panel.

| File | Module | Role |
|---|---|---|
| `Transport.kt` | obd | BLE (FFF0/FFF1/FFF2 and other clone layouts, 20-byte writes) and TCP pipes |
| `Elm.kt`, `ElmParse.kt` | obd | ELM327 init, protocol search, ISO-TP reassembly, multi-PID reads, DTCs |
| `Channels.kt` | obd | channel registry, PID decoding, derived channels (same ids as `obddash`) |
| `Vehicle.kt` | obd | the car's gear ratios, engine size and fuel |
| `Poller.kt` | dash | connect / wait for ignition / priority scheduler (6 PIDs per CAN request) |
| `Store.kt` | dash | latest values + primitive ring-buffer history |
| `Recorder.kt` | dash | records every drive, MARK |
| `Layout.kt` | dash | layout JSON model, bundled and synced layouts |
| `Renderer.kt` | dash | widget drawing, a 1:1 port of `obddash/static/widgets.js` |
| `DashView.kt` | dash | draws inside the safe area, ~15 fps redraw, swipe/tap handling |
| `SafeArea.kt`, `SafeAreaEditor.kt` | dash | the four safe-area margins, and the full-screen editor for them |
| `MainActivity.kt` | dash | full screen, permissions, mode picker, settings panel and pairing QR fitted to the safe area |
| `PhoneActivity.kt` | dash | phone mode screen, `obdsync://pair` links, paste fallback |
| `Sync.kt` | dash | sync listener: signed-request check, replay window, drive index with sha256 cache, mDNS |
| `PhoneSync.kt` | dash | phone side: discovery (last IP, mDNS, subnet probe), signed client, resumable verified drive pull |
| `Pairing.kt` | dash | device ids, pairing keys, paired-device lists, link building and checking |
| `Replay.kt` | dash | recording loader (primitive arrays), replay player with seek / pre-roll / speed |
| `Qr.kt`, `QrView.kt` | dash | QR encoder (byte mode, level M, versions 1-10) and its drawing view |
| `Extension.kt` | dash | hooks a build uses to add its own parts to the shared screens |
| `DashApp.kt` | app | registers the updater as an extension |
| `UpdateCheck.kt` | app | version comparison and SHA-256 checks (unit tests in `app/src/test`) |
| `Updater.kt` | app | update check against the GitHub releases, verified download, `PackageInstaller` session, the App updates panel |
