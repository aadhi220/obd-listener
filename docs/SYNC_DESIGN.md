# Device sync design (no server)

Status: milestones 1 (pairing), 3 (head-unit listener), 4 (phone discovery and drive pull) and 6 (laptop listener and phone upload) are built; the dedicated phone sync screen (2), layout sync (5) and cleanup (7) are not. Written 2026-11-24, revised
after review the same day (QR deep-link pairing, counter-based replay protection, sync-only port on the laptop,
phone screen, answers to the open questions).

## Goal

Keep drive recordings and dashboard layouts in sync between a user's **head unit**, **phone** and **laptop**
without any server, cloud account or always-on background service, so the toolkit can be shared or published
and every user's car data stays on their own devices.

## Decisions already made

- **No server.** No hosted backend, no home server, no port forwarding. Devices sync directly on a local network.
- **Sync only while the app is open.** No background services, no always-listening phone app.
- **The phone starts every sync.** It is the courier: head unit → phone → laptop for drives, the reverse for
  layouts.
- **Same Android app on head unit and phone**, with a mode picked on first launch ("Head unit" / "Phone").
- Nothing needs typing on the head unit (its keyboard area is unusable) and it has **no adb**, so pairing and
  installs must work by tapping, QR codes and APK files.
- **The head unit runs Android 8 (Oreo) but reports itself as Android 11.** Code must work on API 26 whatever
  `Build.VERSION.SDK_INT` says; the app already supports API 21+.
- **Sync starts automatically when the phone app opens**, with a Sync button kept for retries.
- **Phone retention:** the phone keeps a drive until a laptop has confirmed it holds the same sha256, then deletes
  it after a 14-day grace period (configurable).
- **Port 8790**, mDNS service name `_obdsync._tcp`. On Windows, Hyper-V/WSL can reserve port ranges that include 8790 (seen on the dev PC: 8784-8883, later 8684-8783), so the laptop listener must fall back to a free port and put the real one in its QR code and mDNS record.

## Roles

| Device | Role | When it can sync |
|---|---|---|
| Head unit (app in head-unit mode) | **Listens** for sync requests while the app is running (same lifetime as the OBD poller, so it keeps working while Open Head Unit is in front) | Any time the car is on |
| Laptop (`obddash`) | **Listens** for sync requests while obddash is running | When obddash is open |
| Phone (app in phone mode) | **Connects** to the others; never listens | While the user has the app open |

Typical networks:

- **In the car:** the head unit is a client of the phone's hotspot. The phone is the hotspot gateway.
- **At home:** phone and laptop are on the same Wi-Fi.

## User flow

1. Phone app opens → discovers paired devices on the current network (see Discovery).
2. Every paired device found is synced automatically. Each is listed with what moved ("3 new drives from head
   unit · 1 layout changed") and a **Sync** button for retries.
3. Sync runs while the app is in the foreground with a progress bar; leaving the app may cancel it, and the next
   sync resumes where it stopped.

### Phone screen

Phone mode needs its own portrait UI (the dashboard screens are built for a landscape head unit):

- Paired devices: name, last seen network/IP, last sync time, status (found / not found / syncing / error).
- Per device: **Sync** button, progress bar, summary of what moved.
- Drives held on the phone, with "confirmed on laptop" marks.
- **Pair new device** (explains "scan the QR on the head unit with your camera") and **Unpair**.
- Optional: open a drive in a simple read-only dashboard view later; not in v1.

## Pairing (one time per device pair)

- The listening device shows a **QR code**: head unit on its screen (top 70 %, see safe area), laptop in the
  obddash web page.
- QR content is a **deep link**, not raw JSON:
  `obdsync://pair?v=1&id=<device-id>&name=<url-encoded name>&key=<base64url 32 bytes>&port=8790`.
- **The phone needs no QR scanner of its own.** The user points the phone's normal camera app (or Google Lens) at
  the QR. It recognises the link and opens our app through an intent filter for the `obdsync` scheme, and the
  app stores `id → key`. This avoids writing a QR decoder or adding a camera/ML library.
- **The head unit needs a small QR encoder** (byte mode, error correction M, versions up to about 10; a few
  hundred lines of Kotlin, no library) to draw the code on its Canvas. obddash draws its QR in the browser with
  the same algorithm in JS, or the Python side renders it as SVG.
- The listener stores the phone's id after the first authenticated request ("trust on first use" of that key).
  Anyone who can see the QR can pair, which is acceptable on a private LAN; the QR is only shown on demand
  ("Pair a phone" in settings) and closes after 2 minutes.
- Devices can be unpaired from either side; the key is then discarded.
- Device id: random 128-bit value generated on first launch, stored in app settings.
- **Fallback if the camera won't open the link:** not every camera app opens custom-scheme links (some only show
  the text). The phone app has a **Paste pairing link** button for that case: copy the text in the camera app,
  then paste.
- **One pending key at a time:** a new QR replaces any unused key, and the head unit can cancel it. The phone
  rejects malformed links, unknown link versions, and a code from its own device id, and asks before pairing.
- **Each device keeps two separate lists:** the listeners a phone syncs with, and the phones a listener accepts.
  Switching a device's mode never mixes the two lists.

## Discovery

- Listeners advertise with mDNS / DNS-SD as `_obdsync._tcp` with TXT records `id=<device-id>`, `v=1`.
  Android: `NsdManager` (API 16+, fine on the Oreo head unit). Laptop: `zeroconf` Python package, or a small built-in
  mDNS responder to avoid a dependency.
- **Fallbacks**, because mDNS is flaky on some hotspots and routers:
  - In the car the phone is the hotspot host and the head unit is one of a handful of clients, so the phone can
    probe its own hotspot subnet for port 8790 with short timeouts. Android 10+ hides the ARP table, so probing is
    the practical way; take the subnet from the phone's hotspot interface (it varies by vendor).
  - Remember the last IP each paired device answered on and try it first.
- Some hotspots/routers enable client isolation; show a clear "found nothing — client isolation?" message.

## Data model

### Drives (immutable once finished)

- One CSV per drive, as today (`time,channel,value`), named `drive-YYYYMMDD-HHMMSS.csv`.
- Identity: `"<source-device-id>/<filename>"` plus `sha256` of the content. The head unit's clock can be wrong
  (no internet in the car), so never rely on the timestamp alone for identity; the device id + name is unique.
- Sync rule: **set union.** Each side lists what it has; copy what's missing. No conflicts are possible.
- Deletions: a tombstone list `{id, deleted_at}` so a drive deleted on one device isn't re-copied back. Tombstones
  are kept for 180 days.
- Head unit storage: it may delete a drive locally only after at least one paired device has confirmed it holds
  the same sha256 (keep the existing rotation as the last resort when storage is full).

### Layouts (mutable)

- JSON layouts as today. Each carries `rev` metadata: `{"updated_at": <unix ms>, "updated_by": "<device-id>",
  "counter": n}`.
- Sync rule: **last writer wins** by `counter`, then `updated_at`, then `updated_by` as a tiebreak. Using a
  per-layout counter that increments on every save avoids depending on the head unit's clock.
- Built-in layouts are never deleted by sync; user layouts use tombstones like drives.

### Settings

Not synced in v1 (adapter address, safe area etc. are per device).

## Protocol (HTTP/1.1 + JSON, port 8790)

All requests are signed (see Security). Paths are versioned.

**Signed request format (built in milestone 3):**

| Header | Value |
|---|---|
| `X-Sync-Device` | the phone's device id (32 lowercase hex) |
| `X-Sync-Counter` | per-listener counter, starts at 1, +1 per request |
| `X-Sync-Nonce` | 128-bit random, hex |
| `X-Sync-Sig` | lowercase hex `HMAC-SHA256(key, "OBDSYNC1\n" + METHOD + "\n" + target + "\n" + counter + "\n" + nonce + "\n" + hex(sha256(body)))`; `target` is the path with its query exactly as in the request line; `key` is the 32 raw bytes from the pairing link |
| `X-Sync-Name` | optional, URL-encoded phone name; used when the listener binds the pairing key |

Responses are not signed in v1; drive downloads are checked against the sha256 in the manifest and in
`X-Content-SHA256`. Signing responses is a v2 option.

`tools/sync_client.py` implements this format from a PC (pair with a link, hello, manifest, get, and a `check`
command that runs the protocol and security checks against a listener).

| Method & path | Purpose |
|---|---|
| `GET /sync/v1/hello` | device id, name, app version, protocol version, free storage |
| `GET /sync/v1/manifest` | `{drives: [{id, name, size, sha256}], layouts: [{name, rev}], tombstones: [...]}` |
| `GET /sync/v1/drives/<name>` | download a drive (supports `Range` for resume) |
| `PUT /sync/v1/drives/<name>` | upload a drive; body must hash to the sha256 in header `X-Content-SHA256` |
| `GET /sync/v1/layouts/<name>` | download a layout |
| `PUT /sync/v1/layouts/<name>` | upload a layout (server keeps it only if its `rev` wins) |
| `POST /sync/v1/tombstones` | send deletions |

Phone sync algorithm: hello → both manifests → compute diff → transfer drives (largest last, resumable) →
transfer layouts → exchange tombstones → show summary.

`obddash` already has `POST /api/upload` for head-unit drives; the sync endpoints replace it for the phone path.
Keep `/api/upload` for the direct "head unit on home Wi-Fi" case until sync ships.

## Security

- LAN only; nothing is exposed to the internet.
- Every request carries `X-Sync-Device: <device-id>`, `X-Sync-Counter: <n>`, `X-Sync-Nonce: <random 128-bit>`
  and `X-Sync-Sig: HMAC-SHA256(key, method + "\n" + path + "\n" + counter + "\n" + nonce + "\n" + sha256(body))`.
- **Replay protection uses no clock** (the head unit's clock may be wrong). The phone keeps a per-listener
  counter that goes up by one with every request it sends. The listener remembers, per paired device, the
  highest counter seen and which of the 64 counters below it have been used (a sliding bitmap, as in IPsec).
  A request is accepted only if its counter is above that highest value, or inside the window and not yet used.
  This allows parallel requests that arrive slightly out of order while rejecting every replay. The random nonce
  only makes signatures unique; it doesn't need to be stored.
- Listeners reject unknown devices and bad signatures with 401 and never say which check failed.
- **Binding (trust on first use):** a request from an unknown phone is checked against the pending key from the
  last pairing QR; if it verifies, the phone's id is bound to that key and the pending key is cleared. A paired
  phone that scanned a new code is re-bound the same way (its old key stops working).
- **Restarts:** the listener saves each phone's highest counter to storage before answering, and a window
  restored after a restart treats every counter up to that value as used, so a captured request can't be
  replayed after the app restarts.
- **Laptop exposure:** obddash binds the sync listener (port 8790) to the LAN, and only that listener. The
  dashboard UI on 8780 stays on `127.0.0.1`, so its clear-codes and upload endpoints are never exposed to the
  network for syncing. The sync endpoints can only read the manifest, read/write drives and layouts, and send
  tombstones; they cannot talk to the car.
- HMAC only needs `javax.crypto` on Android and `hmac` in Python's standard library (no new dependencies).
- v1 sends data unencrypted on the local network (authenticated, not confidential). Encrypting payloads with
  AES-GCM using the pairing key is a v2 option if published; Android 8 supports AES/GCM, Python would need
  the `cryptography` package.

## Platform notes

- **Cleartext HTTP:** the app targets SDK 36, so on Android 9+ phones cleartext HTTP is blocked by default.
  Allow it for the sync client (`android:usesCleartextTraffic="true"` or a network security config permitting
  local addresses). The head unit is covered below.
- **Head unit (Android 8, reports 11):** cleartext HTTP isn't blocked by default on API 26 (the app also sets
  `usesCleartextTraffic`). Old TLS roots, no adb and an unusable keyboard area mean everything above avoids TLS
  certificates and typing. Don't branch on `SDK_INT >= 30`-only APIs, since the reported version is spoofed.
- **Deep links on the phone:** an `<intent-filter>` with `android:scheme="obdsync"` on a pairing activity in phone
  mode. Camera apps on current Android open such links directly.
- **Listening on the head unit:** a small `ServerSocket`-based HTTP handler inside the app (no libraries, like the
  rest of the app), only while the activity is running.
- **iPhone:** not in scope; if ever added, "sync while the app is open" maps well to iOS limits.

## Milestones

1. **Done:** device id, mode picker (head unit / phone), QR encoder + "Pair a phone" screen on the head unit,
   `obdsync://` deep-link pairing on the phone (plus the paste fallback and a minimal phone screen).
2. Phone-mode portrait screen: paired devices, status, Sync buttons, progress.
3. **Done:** head unit listener: hello, manifest, drive download with `Range` resume, signed requests, counter window, pairing-key binding, mDNS advertising, status in settings. The drive being recorded is left out of the manifest until it is finished.
4. **Done:** phone discovery and drive pull.
   - **Discovery order:** the last address that answered, then mDNS (4 s), then probing the phone's own /24
     networks for the port (350 ms connect timeouts, 48 at a time). Each candidate is confirmed with a signed
     `hello` that must return the listener's id.
   - **Auto-sync:** starts when the phone app comes to the front and right after pairing. A request that arrives
     while a sync runs is queued, and the run goes round once more.
   - **Download:** drives go to `files/drives/<listener id>/`, smallest first. Each is written to `<name>.part`,
     resumed with `Range` after a drop, and kept only if its sha256 matches. Corrupt or short files are discarded
     and retried, up to 3 attempts per run.
   - **Counters:** each listener's counter is saved before the request is sent.
   - **Status:** per device, one of looking / syncing n/m / done / not found (with a client-isolation hint) /
     error, plus a Stop button.
   - **Testing:** `tools/sync_test_listener.py` serves a folder with the same protocol and can drop or corrupt a
     download on purpose.
   - **Emulator caveat:** the Android emulator's NAT to the PC (10.0.2.2) loses the last few bytes of TCP
     responses (shown with raw `nc` transfers too). The sha256 check caught every one, and tests use
     `adb reverse` instead.
   - **Not yet tested:** a real phone hotspot with the real head unit.
5. Layout sync both ways (rev counters, last-writer-wins).
6. **Done:** laptop listener (`crates/obdl-sync`) and phone → laptop upload.
   - **When it runs:** only while obddash runs, and only once a phone is paired or Phone sync → Pair a phone is
     opened. Anyone who doesn't use sync never gets a Windows firewall prompt. `--no-sync` turns it off.
   - **Exposure:** it binds the sync port on all interfaces; the dashboard stays on 127.0.0.1.
     - The `/api/sync*` endpoints (status, pair, unpair) answer only requests from this PC, even with
       `--host 0.0.0.0`.
   - **Port:** 8790 if free, otherwise 8791-8799 / 18790-18799 / any free port. The chosen port is remembered and
     goes into the QR.
     - Servers now use `SO_EXCLUSIVEADDRUSE` on Windows (`crates/obdl-sync/src/net.rs`), so a taken port fails the bind
       instead of being silently shared.
   - **Pairing:** the QR is drawn as SVG on the laptop (`crates/obdl-sync/src/qr.rs`, same encoder as the app). It's shown in the
     dashboard for 2 minutes, and on the laptop the pending key is only accepted while the QR is up.
   - **Uploads:** `PUT /sync/v1/drives/<name>?source=<head unit id>`.
     - The body must match `X-Content-SHA256` (and the signature covers it), and it must be a recording.
     - Drives go to `<data>/reports/headunit/`, and an identical drive is recognised and not stored twice.
     - Same name with different content is kept as `<name>-<sha8>.csv`.
     - `received.json` records where each came from.
   - **Phone:** a listener whose `hello` says `role: laptop` gets pushes instead of pulls, after the head units
     in the same run.
     - The phone sends every drive the laptop's manifest doesn't list, collected or recorded by the phone itself.
     - It records confirmations in `confirmed-on-laptop.json` (sha256 → time) for the milestone 7 cleanup.
   - **Keys:** stored in `<data>/sync/state.json` (gitignored), saved durably before each answer.
   - **Discovery:** the laptop advertises `_obdsync._tcp` over mDNS (TXT `id`, `v=1`, the real port) while the
     listener runs; the phone also tries its last address and scans the Wi-Fi /24.
   - **Tests:** `tools/sync_client.py check-laptop` runs 9 upload checks plus the 16 protocol checks.
     - Emulator end to end: 8 unique drives (15 files) arrived byte-identical.
     - A captured request is refused after a restart, and pairing from the LAN address gets 403.
7. Tombstones, head-unit and phone cleanup after confirmed copies (14-day phone grace period), error messages
   for client isolation.

## Decided after review

- Auto-sync on app open, with a Sync button kept for retries.
- The phone keeps drives until a laptop confirms the sha256, then deletes them after 14 days (configurable).
- Port 8790 and service name `_obdsync._tcp`.

## Open questions

None open. Answered during building:

- **Phone mode is more than a courier.** It has the full dashboard (live from the adapter, with recording), replay
  with the timeline, and trouble codes.
- **The laptop's QR is drawn in Python as SVG.**
