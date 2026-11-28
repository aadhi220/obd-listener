"""Full capability probe: what the adapter supports and what the car exposes through it.

Every command sent here is read-only or a volatile setting that ATD/ATZ undoes.
Nothing writes EEPROM (no ATPP..ON, ATSD), changes baud (ATBRD), sleeps the
adapter (ATLP) or clears codes (service 04).
"""
from __future__ import annotations

import statistics
import time

from .decoders import decode_pid, is_support_pid, pid_name, printable
from .elm import ELM327, PROTOCOLS

# (command, roughly the ELM327 firmware version that introduced it, what it tells you)
AT_TESTS = [
    ("ATI", "1.0", "version string"),
    ("AT@1", "1.0", "device description"),
    ("ATRV", "1.0", "battery voltage at OBD pin 16"),
    ("ATDP", "1.0", "describe protocol"),
    ("ATDPN", "1.0", "protocol number"),
    ("ATCS", "1.0", "CAN tx/rx error counters"),
    ("ATBD", "1.0", "buffer dump"),
    ("ATPPS", "1.1", "programmable parameter summary (read only)"),
    ("ATAT2", "1.2", "aggressive adaptive timing"),
    ("ATKW", "1.3", "ISO keywords (non-CAN)"),
    ("ATD1", "1.3", "show CAN DLC"),
    ("ATD0", "1.3", "hide CAN DLC"),
    ("ATCRA7E8", "1.3", "CAN receive address filter"),
    ("ATAR", "1.3", "automatic receive"),
    ("ATFE", "1.3", "forget events"),
    ("AT@2", "1.4", "device identifier"),
    ("ATIGN", "1.4", "ignition input level"),
    ("ATRD", "1.4", "read stored data byte"),
    ("ATCSM1", "1.4", "CAN silent monitoring"),
    ("ATCEA", "1.4", "CAN extended addressing off"),
    ("ATAMC", "2.0", "activity monitor count"),
    ("ATCTM1", "2.1", "CAN timer multiplier"),
    # Non-ELM chips answer these; a plain clone should say '?'.
    ("STI", "STN", "OBDLink/STN chip id"),
    ("STDI", "STN", "STN device id"),
]
GENUINE_VERSIONS = {"1.0", "1.0a", "1.1", "1.2", "1.2a", "1.3", "1.3a", "1.4", "1.4b", "2.0", "2.1", "2.2", "2.3"}

UDS_DIDS = {
    0xF186: "Active diagnostic session", 0xF187: "Spare part number", 0xF188: "ECU software number",
    0xF189: "ECU software version", 0xF18A: "System supplier id", 0xF18B: "ECU manufacturing date",
    0xF18C: "ECU serial number", 0xF190: "VIN", 0xF191: "ECU hardware number", 0xF192: "Supplier HW number",
    0xF193: "Supplier HW version", 0xF194: "Supplier SW number", 0xF195: "Supplier SW version",
    0xF197: "System name / engine type", 0xF19E: "ODX file id",
}
MODE09_NAMES = {0x02: "VIN", 0x04: "Calibration ID", 0x06: "Calibration verification number",
                0x08: "In-use performance tracking", 0x0A: "ECU name", 0x0B: "In-use perf tracking (CI)",
                0x0D: "ESN", 0x0F: "Exhaust regulation / type approval"}
ECU_NAMES = {"7E8": "Engine (ECM)", "7E9": "Transmission (TCM)", "7EA": "ECU #3 (often hybrid/ABS)",
             "7EB": "ECU #4", "7EC": "ECU #5", "7ED": "ECU #6", "7EE": "ECU #7", "7EF": "ECU #8"}


# Commands that must return data. A bare "OK" means a clone is pretending to support them.
DATA_CMDS = {"ATI", "AT@1", "ATRV", "ATDP", "ATDPN", "ATCS", "ATBD", "ATPPS", "ATKW", "AT@2", "ATIGN", "ATRD",
             "ATAMC", "STI", "STDI"}


def _ok(resp: str) -> bool:
    r = resp.upper()
    return bool(r) and "?" not in r and "<TIMEOUT>" not in r


def _faked(cmd: str, resp: str) -> bool:
    return cmd in DATA_CMDS and resp.strip().upper() == "OK"


def probe_adapter(elm: ELM327, say) -> dict:
    rep = {"version_reported": elm.version}
    say(f"Adapter reports: {elm.version}")
    matrix = []
    for c, ver, what in AT_TESTS:
        r = elm.at(c)
        fake = _faked(c, r)
        sup = _ok(r) and not fake
        matrix.append({"cmd": c, "since": ver, "purpose": what, "reply": r, "supported": sup, "faked": fake})
        say(f"  {c:<10} {'OK  ' if sup else 'FAKE' if fake else '--  '} {r[:60]}")
    elm.cmd("ATAR")
    elm.cmd("ATD0")
    elm.cmd("ATAT1")
    rep["at_matrix"] = matrix

    ver = elm.version.upper().split("V")[-1].strip() if "V" in elm.version.upper() else ""
    passed = {m["since"] for m in matrix if m["supported"]}
    order = ["1.0", "1.1", "1.2", "1.3", "1.4", "2.0", "2.1"]
    # Highest version for which most of its commands work (clones often skip a few).
    behaves = "below 1.0"
    for v in order:
        tests = [m for m in matrix if m["since"] == v]
        if tests and sum(m["supported"] for m in tests) * 2 >= len(tests):
            behaves = v
        elif tests:
            break
    notes = []
    try:
        claimed = float(ver.rstrip("ab")) if ver else None
    except ValueError:
        claimed = None
    if claimed:
        missing = [f"{m['cmd']} (v{m['since']})" for m in matrix
                   if not m["supported"] and m["since"] != "STN" and float(m["since"]) <= claimed]
        if missing:
            notes.append(f"Missing commands that a real v{ver} has: {', '.join(missing)}")
    rep["missing_for_claimed_version"] = missing if claimed else []
    fakes = [m["cmd"] for m in matrix if m["faked"]]
    if fakes:
        notes.append(f"Answers a bare 'OK' to commands that should return data ({', '.join(fakes)}): "
                     "it acknowledges them without implementing them.")
    if ver and ver.lower() not in GENUINE_VERSIONS:
        notes.append(f"Version '{ver}' was never released by Elm Electronics, so this is a clone chip.")
    if "STN" in passed:
        notes.append("Responds to ST commands, so it uses an STN chip (OBDLink-class), not a basic clone.")
    try:
        if ver and float(ver.rstrip("ab")) > float(behaves) + 0.05:
            notes.append(f"Claims v{ver} but only behaves like v{behaves}: some commands it advertises are missing.")
    except ValueError:
        pass
    rep["behaves_like"] = behaves
    rep["notes"] = notes
    rep["voltage"] = elm.at("ATRV")
    return rep


def probe_vehicle(elm: ELM327, say, sniff_seconds: float = 0) -> dict:
    rep: dict = {}
    say("Connecting to the car (protocol auto-search, can take ~10 s)...")
    ok, lines = elm.connect_vehicle()
    rep["connected"] = ok
    rep["first_reply"] = lines
    if not ok:
        say(f"  No reply from the car: {' | '.join(lines)}")
        say("  Ignition must be ON (engine running or position II) and the adapter fully seated.")
        return rep
    rep["protocol"] = {"number": elm.protocol, "name": PROTOCOLS.get(elm.protocol, elm.protocol_name),
                       "adapter_says": elm.protocol_name}
    say(f"  Protocol: {rep['protocol']['name']}")

    # --- Service 01: live data ---
    sup = elm.supported(0x01)
    rep["ecus"] = {ecu: ECU_NAMES.get(ecu, "ECU") for ecu in sup}
    say(f"  ECUs answering OBD: {', '.join(f'{e} ({n})' for e, n in rep['ecus'].items())}")
    live = {}
    for ecu, pids in sup.items():
        data_pids = [p for p in pids if not is_support_pid(p)]
        say(f"  {ecu}: {len(data_pids)} live-data PIDs")
        rows = []
        for p in data_pids:
            v = elm.read_pids([p]).get(p, {}).get(ecu)
            val, unit = decode_pid(p, v) if v is not None else ("(no reply)", "")
            rows.append({"pid": f"{p:02X}", "name": pid_name(p), "value": val, "unit": unit,
                         "raw": v.hex(" ").upper() if v else None})
        live[ecu] = rows
    rep["service01"] = live

    # --- Service 09: vehicle info ---
    info = {}
    for ecu, pids in elm.supported(0x09).items():
        info[ecu] = {"supported": [f"{p:02X}" for p in pids]}
        for p in pids:
            if p in (0x02, 0x04, 0x06, 0x0A, 0x0D, 0x0F, 0x08, 0x0B):
                v = elm.vehicle_info(p).get(ecu, b"")
                txt = v.hex(" ").upper() if p in (0x06, 0x08, 0x0B) else printable(v)
                info[ecu][MODE09_NAMES.get(p, f"09{p:02X}")] = txt
    rep["service09"] = info
    for ecu, d in info.items():
        if "VIN" in d:
            say(f"  VIN ({ecu}): {d['VIN']}")

    # --- DTCs ---
    for svc, label in ((0x03, "stored"), (0x07, "pending"), (0x0A, "permanent")):
        codes, r = elm.dtcs(svc)
        rep[f"dtc_{label}"] = codes if r.ok else {"error": r.errors or r.lines}
        say(f"  DTCs {label}: {codes if r.ok else 'not supported / no reply'}")

    # --- Service 02 freeze frame / Service 06 on-board monitors ---
    ff = elm.supported(0x02, extra=b"\x00")
    rep["service02_freeze_frame_pids"] = {e: [f"{p:02X}" for p in v] for e, v in ff.items()}
    mids = elm.supported(0x06) if elm.is_can else {}
    rep["service06_monitor_ids"] = {e: [f"{p:02X}" for p in v] for e, v in mids.items()}
    say(f"  Freeze-frame PIDs: {sum(len(v) for v in ff.values())}, on-board monitor tests (06): "
        f"{sum(len(v) for v in mids.values())}")

    # --- Throughput ---
    rep["throughput"] = throughput(elm, say)

    # --- UDS (manufacturer/ECU identification, read only) ---
    if elm.is_can and not elm.is_29bit:
        uds = {}
        for ecu in sup:
            req = f"{int(ecu, 16) - 8:03X}"
            found = {}
            for did, name in UDS_DIDS.items():
                v, nrc = elm.uds_read(req, did)
                if v is not None:
                    found[f"{did:04X} {name}"] = printable(v)
            uds[ecu] = found
            say(f"  UDS 0x22 on {ecu}: {len(found)} identification DIDs readable")
        elm.reset_header()
        rep["uds_identification"] = uds

    if sniff_seconds and elm.is_can:
        rep["bus_monitor"] = sniff(elm, sniff_seconds, say)
    return rep


def throughput(elm: ELM327, say, n: int = 15) -> dict:
    out = {}

    def timed(**kw):
        ts = []
        for _ in range(n):
            t0 = time.perf_counter()
            v = elm.read_pids([0x0C], **kw)
            if 0x0C in v:
                ts.append(time.perf_counter() - t0)
        return ts

    plain = timed()
    hinted = timed(count_hint=1)
    if plain:
        out["single_pid_ms"] = round(statistics.median(plain) * 1000, 1)
        out["single_pid_hz"] = round(1 / statistics.median(plain), 1)
    if hinted:
        out["single_pid_with_count_hint_ms"] = round(statistics.median(hinted) * 1000, 1)
    if elm.is_can:
        v = elm.read_pids([0x0C, 0x0D, 0x05, 0x04, 0x11, 0x0F])
        out["multi_pid_request"] = len(v) > 1
        out["multi_pid_returned"] = [f"{p:02X}" for p in v]
    say(f"  Throughput: {out}")
    return out


def sniff(elm: ELM327, seconds: float, say) -> dict:
    say(f"  Listening to the raw CAN bus for {seconds:.0f} s (ATMA, silent)...")
    lines = elm.monitor(seconds)
    if lines and all(l.strip() == "?" for l in lines):
        say("  Adapter rejected ATMA ('?'): this adapter cannot monitor the raw bus.")
        return {"supported": False, "frames": 0, "frames_per_s": 0, "unique_ids": 0, "ids": {},
                "other_lines": lines, "buffer_full": False}
    hl = 8 if elm.is_29bit else 3
    ids: dict[str, int] = {}
    errors = []
    for l in lines:
        h = l.replace(" ", "")
        if len(h) > hl and all(c in "0123456789ABCDEFabcdef" for c in h):
            ids[h[:hl].upper()] = ids.get(h[:hl].upper(), 0) + 1
        else:
            errors.append(l)
    total = sum(ids.values())
    res = {"supported": True, "frames": total, "frames_per_s": round(total / seconds, 1), "unique_ids": len(ids),
           "ids": dict(sorted(ids.items(), key=lambda kv: -kv[1])), "other_lines": errors[:20],
           "buffer_full": any("BUFFER FULL" in e.upper() for e in errors)}
    say(f"  Bus: {total} frames, {len(ids)} unique IDs, {res['frames_per_s']} frames/s"
        + (" (adapter BUFFER FULL: it can't keep up with the whole bus)" if res["buffer_full"] else ""))
    return res
