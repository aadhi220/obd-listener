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
2. Open **OBD Dash**. On Android 12+, allow the Nearby devices permission: a Bluetooth adapter only connects once
   it is given. On Android 6-11 only **Find** needs a permission (Location, which is how Bluetooth LE scans work
   there; the app never uses location): a saved or paired adapter connects without it. If it is refused,
   a panel says "Bluetooth permission is off" with **Allow** (or **Open app settings** once Android stops asking);
   the app connects by itself when you come back with it allowed. A Wi-Fi adapter needs no permission.
3. Choose your adapter: tap the status dot (top right) or long-press anywhere to open settings, then use **Find**
   and pick it. Find lists the adapters already paired with the unit, then scans for Bluetooth LE ones (Location
   must be switched on for scanning on Oreo-era Android). Cheap ELM327 dongles often show up as **OBDBLE**,
   **OBDII** or **V-LINK**. A classic Bluetooth adapter must be paired in Android's Bluetooth settings first (PIN
   usually 1234 or 0000). Until then the status says "No adapter chosen yet. Open Settings and tap Find". If Find
   asks for the permission, answering the dialog leaves the link and any replay as they are; tap Find again.

## Updating

Open settings (tap the status dot). **App updates** at the top shows the installed version and **Check for
updates**. When a newer release exists it offers **Download and install x.y.z** with its notes: the app
downloads `obd-dash-<version>.apk` from the public releases over HTTPS, checks its SHA-256 against the release's
`SHA256SUMS.txt`, then Android's installer asks you to confirm. On Android 8+ the first update asks you to
allow installs from OBD Dash (**Allow installs** opens that switch). Your settings and recordings are kept.

Nothing is downloaded or installed without a tap. A quiet check runs at most once a day when there is a network
and only draws a ring around the status dot. On the phone the same panel is in Settings (the gear on the home
screen), and the home screen shows a short notice when an update is ready; tapping it opens Settings.

An install signed with another key (a debug build) can't take the update; Android refuses it and the panel says
so.

## Using it

- **Swipe left/right** to change page.
- **Status dot:** green = live, amber = connecting or waiting for ignition, red = error. Tap it for settings.
  The settings panel's first line says the state in words and which adapter is chosen. **Save** reconnects only
  when the adapter changed (or nothing is running); a layout or car change just redraws. **Close** or Back with
  unsaved changes asks: Save, Discard or Keep editing. Save refuses an address or car number that can't work and
  says why under the buttons; an empty adapter address keeps the adapter as it was.
- **Settings:**
  - Data source: a Bluetooth adapter or a Wi-Fi adapter; only the chosen kind's fields show. For Bluetooth,
    **Find** fills in the address and the kind; a typed address uses the Classic / Bluetooth LE choice (Classic
    by default). The Wi-Fi address is `host:port` (most adapters use `192.168.0.10:35000`).
  - Layout picker, and **Sync layouts** from the PC dashboard (optional; start `obddash` with `--host 0.0.0.0`
    and enter `<PC-IP>:8780`, `http://` is added when missing). Failures are said in plain words, and the chosen
    layout stays chosen after a sync. The list shows the head unit's own layouts with plain names (Everyday
    driving, Fuel economy, ...), not their PC-size twins. When the PC sends car numbers, the car fields fill in
    with them at once, so Save keeps them.
  - Your car (optional): gears as km/h at 1000 rpm (gearbox ratios are refused), engine size in litres or cc,
    and the fuel (no ethanol, up to 10 % or up to 20 % ethanol). Until they are set, gear gauges say "Add gears
    in Settings" and fuel-rate and economy gauges say "Add engine size in Settings" (settings are behind the
    status dot). The gears help points to **Measure from my drives** on a phone. The note shrinks to fit small gauges; real values show as soon as the numbers are saved, live
    or in a replay.
  - Safe area: which part of each edge (left, top, right, bottom) the app leaves alone.
  - Read codes (stored, pending and permanent, each with a short title and how urgent it is, plus the freeze
    frame), and Clear codes (asks for confirmation).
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
- **REC · Tap to mark** pill (top-left): shows the recording time. **Tap it the moment a hesitation or stall
  happens.** It writes a `mark` row, flashes "Marked #n" and saves to storage immediately. If the storage is full
  or removed, recording stops and the screen says so instead of crashing; the drive itself carries on (also when a
  new recording can't be created).
- **Upload:** in settings, **Upload recordings to PC dashboard** sends finished drives to `obddash`
  (`http://<PC-IP>:8780`, started with `--host 0.0.0.0`). They land in `reports/headunit/` and show up in the PC
  dashboard's **Source → replay** list. Uploaded files move to `rec/uploaded/`.
- **On the PC:** `python -m obddash.marks reports/headunit` prints every MARK with ±10 s of rpm, speed, pedal,
  throttle, MAP, trims, O2 and fuel status.
- Recording can be switched off in settings, or with `--es record 0`.

## Replay

Settings → **Replay a drive** lists the unit's recordings (newest first, uploaded ones included). Pick one and
the dashboard plays it, with a replay bar at the bottom of the usable area (never in the dead strip).

- **Buttons:** play/pause, −10 s / +10 s, **Next mark** (starting 5 s before it; shown only when the drive has
  marks), the speed (taps cycle 1×, 2×, 4×, 8×, ½×), and ✕ to go back to live data. Labels shrink to fit narrow
  phone screens.
- **Timeline:** tap or drag it to seek. It shows the drive's speed (blue) and RPM (orange) with MARKs in red. The
  time shows the position, the length and the recording's clock time.
- **After a seek:** gauges, charts and derived channels (gear, O2 dead...) are rebuilt from the preceding 2
  minutes, so the screen matches that moment.
- **Live data:** polling and recording pause while replaying, and a replay is never written into a new
  recording. Connecting from another screen (Trouble codes, adapter setup) ends the replay: live data wins.
  Leaving the replay (✕, Back or Close) clears the replay clock and badge. On a phone the link comes
  back by itself if it was on when the replay began.
- **Testing:** `--es replay drive-20261124-020946.csv` (or `latest`) starts a replay from adb.

## Phone mode and pairing

The same APK also runs on a phone, and a phone is the default. On first launch a phone goes straight to the
phone's home screen. A device with no phone radio and a landscape screen (most likely a head unit) is asked how it
is used: **Car head unit** (everything above) or **Phone or tablet** (the question says to choose phone or tablet when
unsure; either can be changed later in Settings). Phone mode is a full scanner of its own, and also carries
drives from the head unit to a laptop with no server (see [docs/SYNC_DESIGN.md](../docs/SYNC_DESIGN.md)).

**Home screen:** follows the system light or dark setting, in portrait or landscape.

- **OBD adapter:** the adapter connection, with **Connect** / **Disconnect**. While connected it shows speed, engine
  rpm, coolant and battery voltage, how many values a second it reads, and whether the drive is being recorded.
  Before an adapter is chosen it offers **Set up adapter**. Next to **Connect**, **Change adapter** opens setup
  again. With Bluetooth off it says so and offers **Turn on Bluetooth** above **Connect**. While the adapter waits for the car, the card says to switch the ignition on (the engine can stay off) and
  offers **Check adapter**, which runs the adapter check on the saved adapter straight away (Back goes to the
  adapter list; with Bluetooth off or the permission missing it opens setup at the first step); the adapter's own replies ("SEARCHING...") and the protocol name are not shown.
  - **Set up adapter** is a short guide: Bluetooth or Wi-Fi; then the adapter from a list (adapters paired with the
    phone, OBD-looking names first, then a Bluetooth LE scan) or the Wi-Fi address; then the **adapter check**.
    The Bluetooth step explains the permission in the words of the dialog that follows (Nearby devices on Android
    12+, Location on Android 6-11). If Android stops asking after a refusal, the card says so and offers **Open app
    settings**. With Bluetooth off it offers **Turn on Bluetooth**; on a device with no Bluetooth it points to the
    Wi-Fi adapter; on Android 6-11 with Location off it offers **Open Location settings** (LE scans find nothing
    then). Coming back from any of these settings refreshes the list, so an adapter just paired shows at once;
    switching Bluetooth or Location on from quick settings refreshes it too. A device with no Bluetooth gets the
    Wi-Fi pointer straight away, without a permission dialog. On Android 6-11 a refused Location permission still
    lists the paired adapters (saved one first), so a paired classic adapter can be tapped; a card at the top says
    Location is needed only to scan for Bluetooth LE adapters. The adapter saved in settings is listed first under **Your adapter**,
    so it can always be checked again. Opening setup drops the app's own link, so a Bluetooth LE adapter the app was
    connected to shows up again. The scan stops as soon as you tap an adapter (an LE connect during a scan fails on
    many phones). A device that can't scan for LE adapters says so and points to pairing a classic one. An empty
    scan says what to check next. Android 7+ ignores a sixth scan started within 30 s, so the app waits until
    another is allowed (it says "Scanning…" meanwhile). A scan already running is not restarted, and coming back to
    the screen only scans again if Bluetooth, the permission or Location changed, or the last scan is over a minute
    old. A scan that fails to start says "The Bluetooth scan didn't start. Turn Bluetooth off and on, then tap Scan
    again."
  - The **Wi-Fi step** keeps the typed address if you leave the app and come back. It tidies common typos
    (`http://`, a trailing `/`, a space instead of `:`; no port means 35000). An address that can't work shows
    "Enter the address as numbers and a port, like 192.168.0.10:35000." under the field, and the check doesn't
    start. The Wi-Fi address in Settings shows the same line while it is wrong. If the check still finds the
    address wrong (a name that can't be looked up), it shows only that line, not the network tips.
  - **Wi-Fi adapters with mobile data on:** the adapter's network has no internet, so Android may keep mobile data
    as the default network. The app sends the adapter's traffic over Wi-Fi anyway. If the phone isn't on any Wi-Fi
    network, the error says "The phone isn't on the adapter's Wi-Fi network. Join it in Wi-Fi settings". If the
    adapter still can't be reached (no answer in time, or nothing answers), the check suggests turning mobile data
    or a VPN off and checking again. A VPN that runs over the adapter's Wi-Fi is not counted as Wi-Fi, so the
    traffic still goes to the adapter's network. On Android 5 the socket comes from the Wi-Fi network's own socket
    factory, so it goes over Wi-Fi too.
  - The **adapter check** tests, step by step: the link, the adapter's ELM327 answer (and warns about "v2.1"
    clones), the car's answer and protocol, how many live values the car offers, and how fast the adapter answers
    (10 timed requests). It ends in one plain sentence. **Use this adapter** saves it and connects. The app's own
    connection pauses during the check; leaving setup without choosing reconnects the previous adapter.
    **Stop** (or Back) ends the check at once, even while the link is still opening, and returns to the list. If
    the last check or the app's own link still holds the adapter, a new one shows "Waiting for the last connection
    to the adapter to close…" and starts when it has let go. A link that is stopped while still opening lets go of
    the adapter at once and never starts a recording.
  - **If the link drops**, the app reconnects by itself, waiting 3, 6, 12, 24 and then 30 s between tries, and the
    card says why in plain words ("The link to the adapter dropped. Trying again in 6 s."). It also offers **Try
    again now**, **Check adapter** (the adapter check on the saved adapter), **Turn on Bluetooth** when Bluetooth is off or
    **Open Wi-Fi settings** for a Wi-Fi adapter, and **Disconnect**. Errors in plain words include a missing
    permission, a Bluetooth device that isn't an OBD adapter, and an address that isn't valid.
  - A saved device that opens a link but doesn't answer like an ELM327 adapter shows an error ("The adapter didn't
    answer. Unplug it for 10 s and plug it back in") instead of "Waiting for ignition".
  - **Connect when the app opens** (Settings, on after setup) connects once each time the app is opened, without
    asking for permissions on its own.
  - If the Bluetooth permission was refused, the card (and Trouble codes) says why it is needed; once Android
    won't ask again (a dialog closed with Back doesn't count as a refusal), it shows **Open app settings** instead of a Connect button that would do nothing. With
    Bluetooth off, a Bluetooth LE link fails at once with "Bluetooth is off" instead of waiting for a timeout.
  - One connection serves every screen: the home screen, the dashboard and Trouble codes share it.
  - Leaving the app from the home screen disconnects. **Disconnect**, leaving the app or replaying a drive also
    finishes the drive recording, so the next sync can send it. A short dropout only pauses it: a reconnect within
    2 minutes carries on in the same file. Replaying a drive pauses the link; it reconnects when the replay closes
    if it was on before.
  - Switching between light and dark mode keeps every screen where it was: setup stays on its step and a running
    adapter check keeps going, and a link you disconnected stays off.
  - Turning the phone redraws the screen to fit at once (the home tiles go to four per row when it is wide enough).
    Setup keeps its step and what you typed; Settings keeps the form as it is, unsaved edits included.
  - The adapter takes one connection, so the phone can't use it while the head unit is connected.
- **Tiles**, two per row (four on a screen 600 dp or wider, such as a phone turned sideways). A build can add its own tiles through `Extension`.
  - **Dashboard:** the same layouts as the head unit, full screen, with no dead strip. It defaults to the PC-size
    `drive` layout.
    - Top right: a **gear** button with the status dot beside it (green live, amber connecting, red error) and the
      state in words when not live; when it can't connect, the reason too ("Can't connect · Bluetooth is off. Turn
      it on in quick settings."). The first visit with an adapter set up (or a replay) shows a short hint: swipe for more pages, tap the gear for
      settings, Back for the home screen (or for Drives, when a drive was opened from there). Any tap closes it.
    - The gear opens a short dashboard menu: **Layout** (changes straight away), **Replay a drive**, **Trouble
      codes** (the full codes screen), **All settings** (the phone's Settings screen; the dashboard picks up its
      changes on return) and **Back to the home screen**. The adapter, car and recording are set only in
      Settings. A codes widget on the dashboard also opens Trouble codes.
    - Before an adapter is set up, the tile says "Set up the adapter first" and opens setup. The dashboard itself
      never connects or asks for a permission without an adapter: it shows "No adapter set up yet" with **Set up
      adapter** and **Back to the home screen**.
    - It turns with the phone. Held upright, each page is reflowed into one column (`Reflow.kt`): the page is cut
      into bands and columns until only rows of widgets are left, and those rows are stacked in reading order,
      wrapped and scaled to the width. A tall page scrolls with a vertical drag; a sideways swipe still changes
      page. The replay bar takes two rows when upright.
  - **Trouble codes:** reads the codes as soon as it opens (connecting first if needed). If the car is still
    connecting, it asks again once the car answers. While it asks it shows the link state, never the protocol name;
    if the read fails before the car answers it says to switch the ignition on, then tap **Read codes**. With no adapter yet it offers **Set up adapter**; after setup
    it comes back here and reads the codes by itself. If the link keeps failing to reach the adapter, it stops
    asking and shows **Can't reach the adapter** with the reason, **Check adapter** (opens the adapter check) and
    **Try again** (connects again and reads).
    - Three kinds: **stored** (confirmed, they light the check-engine lamp), **pending** (seen once) and
      **permanent** (kept by the car until its own tests pass; clearing can't remove them; often empty before 2010).
    - Each code has a title, what it means and what to do, in our own plain words, and how urgent it is:
      **Act now**, **Check soon** or **Can wait**. The summary shows the most urgent one and the check-engine light.
    - The **freeze frame** (service 02) shows what the car measured when it stored the code: speed, rpm, coolant,
      load, fuel status and trims, manifold pressure, intake temperature, throttle, timing, voltage.
    - **Clear codes…** works only while the car answers, and always asks first. While it is greyed out, a line
      under it says clearing needs the car connected with the ignition on.
    - Descriptions live in `dash/src/main/assets/dtc/en.txt`, one line per code or family:
      `codes|severity|title|what it means|what to do`. A code without its own line gets its family's (P03xx is
      ignition and misfire), so every code gets an answer. `DtcInfoTest` checks the whole file. Other languages
      can be added as more files later.
  - **Drives:** the phone's own recordings and the drives collected from head units, newest first. Tap one to
    replay it on the dashboard with the timeline. Closing the replay returns here, and the car link comes back
    if it was on. The drive being recorded right now isn't listed until it is finished. If the drive can't be
    opened, the dashboard shows its drive list; **Close** or Back there returns here.
  - **Head unit & PC:** paired head units and PCs, Sync and Unpair, and pairing a new one (below). With nothing
    paired it says the screen is only needed for a car head unit or to get drives onto a PC; the phone works on its own.
    Below the list: how much drive data the phone holds (when it has any), and, until a PC is paired, how to pair one.
- **Settings** (the gear): **Set up adapter** (the guide above), **Connect when the app opens**, and by hand: adapter type, **Find** (paired classic or LE adapters, then an LE scan; it carries on by itself once the permission is given, and says when Bluetooth is off) or Wi-Fi address, a shortcut to Android's Bluetooth settings for pairing, the car's numbers, drive recording,
  dashboard layout and layout sync from the PC, the build's own sections (App updates on the GitHub build), and
  **Use this device as the head unit instead** (asks first). Changes are saved when you leave the screen.
  - An address typed by hand is saved only when it is a real address: an empty field, or one that can't work,
    keeps the adapter as it was, so tapping the other adapter type just to look changes nothing. A red line under
    the field says what is wrong while typing. A typed Bluetooth address uses the Classic / Bluetooth LE choice
    under it (Classic by default; Find sets it). Only the adapter in use has its address filled in.
  - Car numbers are optional. Gears are km/h at 1000 rpm in each gear; numbers that look like gearbox ratios
    (all under 5), words, or a comma decimal are not saved, and the old value stays. **Measure from my drives**
    fills the gears from the 20 newest recordings (this phone's and those collected from head units): it keeps
    moments above 12 km/h and 1100-4500 rpm where speed/rpm held steady for 3 s or more, and takes the peaks
    of their km/h-per-1000-rpm values (up to 6 gears, peaks within 8 % merged). It says how many gears and
    drives it used, and to measure again after driving in the top gears if the car has more. When there is too
    little, it asks for 10 more minutes of driving in every gear; with no recordings it says so, and says to turn
    on **Record every drive** first when that is off. The figures are saved as soon as it finishes, even if you
    left the screen. A sync from the PC fills the car fields only when the PC sent car numbers, so gears just
    measured or typed stay. Engine size takes litres
    (1.2 or 1,2) or cc (1197) and shows back rounded (1.2, 1.197). The fuel list says what E0, E10 and E20 mean. Until they are set, the dashboard's
    gear gauges say "Add gears in Settings" and fuel-rate and economy gauges say "Add engine size in Settings"
    instead of a dash.
  - The layout list shows plain names (Everyday driving, Fuel economy, Charging system, ...) and leaves out the
    `-headunit` copies the phone never uses. The PC dashboard address is empty until you enter one.
  - **Record every drive** off is kept after a restart: no drive is recorded until it is turned on again.
    **Use this device as the head unit instead** is only for a spare device that stays in the car; switching
    turns recording on, since a head unit records every drive.
- **Back** returns to the screen before. In the dashboard, **Back / ✕** return to the home screen.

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
  - Settings → Phone sync says in words whether phones can sync ("Ready for phones to sync", or why not), with
    the addresses, mDNS name and request count behind **Details**, and each phone's last sync. A phone's id shows
    only when two phones share a name.
  - `tools/sync_client.py` tests the listener from a PC (`adb forward tcp:28790 tcp:8790` for the emulator).
- **Phone sync (phone mode):**
  - When the app opens, and right after pairing, the phone looks for each paired head unit. It tries the last
    address, then mDNS, then scans its own hotspot or Wi-Fi network.
  - It copies drives the phone doesn't have yet into `Android/data/com.obdl.dash/files/drives/<head unit id>/`.
  - Interrupted downloads resume, and every file is checked against the head unit's sha256 before it's kept.
  - Each paired device shows its kind (Head unit or PC), its status (Looking…, Syncing n of m, Synced, Not found,
    Stopped, Sync failed) and a sentence on what happened or what to do, with Sync and Stop buttons.
  - **Laptops:** a paired laptop (obddash → Phone sync → Pair a phone) gets the drives instead. After pulling from
    head units, the phone sends every drive the laptop doesn't list, including the phone's own recordings, and
    counts the ones a laptop has confirmed.
  - **Testing:** `tools/sync_test_listener.py` plays the head unit from a PC. Use
    `adb reverse tcp:28791 tcp:28791` plus `--es synchost 127.0.0.1` on PhoneActivity (it hands it to the Paired
    devices screen), because the emulator's own route to the PC truncates responses.
- **Unpairing:** either side can unpair, which discards the key. **Switch to phone mode** / **Use this device as
  the head unit instead** changes the mode later; both ask first and say how to come back.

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

### Live values for other apps

Another app on the same head unit, such as a launcher, can show live values. The user allows each app once
(`ShareActivity`), and can stop it in settings. While an app is listening, OBD Dash connects to the adapter and
records the drive as usual, also without its dashboard on the screen. The protocol (a bound service and a
Messenger) is described at the top of `app/.../LiveShare.kt`. Head-unit mode only.

| File | Module | Role |
|---|---|---|
| `Transport.kt` | obd | BLE (FFF0/FFF1/FFF2 and other clone layouts, 20-byte writes), classic Bluetooth (SPP over RFCOMM, with fallbacks for clones) and TCP pipes |
| `Elm.kt`, `ElmParse.kt` | obd | ELM327 init, protocol search, ISO-TP reassembly, multi-PID reads, DTCs (stored, pending, permanent) and the freeze frame |
| `Channels.kt` | obd | channel registry, PID decoding, derived channels (same ids as `obddash`) |
| `Vehicle.kt` | obd | the car's gear ratios, engine size and fuel |
| `Poller.kt` | dash | connect / wait for ignition / priority scheduler (6 PIDs per CAN request) |
| `Store.kt` | dash | latest values + primitive ring-buffer history |
| `Recorder.kt` | dash | records every drive, MARK |
| `Layout.kt` | dash | layout JSON model, bundled and synced layouts |
| `Renderer.kt` | dash | widget drawing, a 1:1 port of `obddash/static/widgets.js` |
| `DashView.kt` | dash | draws inside the safe area, ~15 fps redraw, swipe/tap handling |
| `SafeArea.kt`, `SafeAreaEditor.kt` | dash | the four safe-area margins, and the full-screen editor for them |
| `Connection.kt` | dash | the app's one adapter connection (owns the `Poller`), shared by every screen; Bluetooth permissions |
| `AdapterScan.kt` | dash | paired Bluetooth adapters (classic or LE) and an 8-second Bluetooth LE scan |
| `Reflow.kt` | dash | turns a landscape layout into a scrolling portrait one for upright phones |
| `MainActivity.kt` | dash | the dashboard: full screen, mode picker, settings panel and pairing QR fitted to the safe area |
| `PhoneScreen.kt` | dash | base for the phone screens: light/dark, system-bar insets, top bar, live redraw |
| `PhoneActivity.kt` | dash | phone home screen: connection card and tiles; hands `obdsync://pair` links to Head unit & PC |
| `CodesActivity.kt` | dash | phone Trouble codes screen: kinds, plain descriptions, severity, freeze frame |
| `DtcInfo.kt` | dash | code descriptions from `assets/dtc/en.txt`, with family fallback |
| `FreezeText.kt` | dash | freeze-frame values as labels and values with units |
| `DrivesActivity.kt` | dash | phone Drives list, opens a replay |
| `DevicesActivity.kt` | dash | phone Head unit & PC: sync status, pairing links, paste fallback |
| `SetupActivity.kt` | dash | phone adapter setup guide: type, list or address, adapter check, use |
| `AdapterCheck.kt` | dash | the step-by-step adapter check on its own link |
| `PhoneSettingsActivity.kt` | dash | phone Settings |
| `Sync.kt` | dash | sync listener: signed-request check, replay window, drive index with sha256 cache, mDNS |
| `PhoneSync.kt` | dash | phone side: discovery (last IP, mDNS, subnet probe), signed client, resumable verified drive pull |
| `Pairing.kt` | dash | device ids, pairing keys, paired-device lists, link building and checking |
| `Replay.kt` | dash | recording loader (primitive arrays), replay player with seek / pre-roll / speed |
| `Qr.kt`, `QrView.kt` | dash | QR encoder (byte mode, level M, versions 1-10) and its drawing view |
| `Extension.kt` | dash | hooks a build uses to add its own parts to the shared screens |
| `DashApp.kt` | app | registers the updater as an extension |
| `UpdateCheck.kt` | app | version comparison and SHA-256 checks (unit tests in `app/src/test`) |
| `Updater.kt` | app | update check against the GitHub releases, verified download, `PackageInstaller` session, the App updates panel |
