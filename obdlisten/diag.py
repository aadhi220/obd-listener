"""O2 sensor diagnosis from the ECU's own records (read only).

- Freeze frame (service 02, frame 0): conditions when the stored DTC was set.
- Readiness (service 01 PID 01): whether the O2 sensor / heater monitors have completed.
- On-board monitor test results (service 06): the ECU's O2 sensor tests with min/max limits.
"""
from __future__ import annotations

from .decoders import decode_dtc, decode_pid, pid_name
from .elm import ELM327

# Service 06 Unit-and-Scaling IDs (SAE J1979 appendix E), the common subset.
UAS = {0x01: (1, ""), 0x07: (0.25, "rpm"), 0x0A: (0.000122, "V"), 0x0B: (0.001, "V"), 0x0C: (0.01, "V"),
       0x0D: (0.00390625, "mA"), 0x0E: (0.001, "A"), 0x10: (1, "ms"), 0x11: (100, "ms"), 0x12: (1, "s"),
       0x13: (1, "mOhm"), 0x14: (1, "Ohm"), 0x15: (1, "kOhm"), 0x16: (0.1, "°C"), 0x24: (1, "counts"),
       0x2F: (0.01, "%"), 0x30: (0.001526, "%")}
O2_TIDS = {0x01: "Rich-to-lean threshold voltage", 0x02: "Lean-to-rich threshold voltage",
           0x03: "Low voltage for switch-time calc", 0x04: "High voltage for switch-time calc",
           0x05: "Rich-to-lean switch time", 0x06: "Lean-to-rich switch time", 0x07: "Minimum sensor voltage",
           0x08: "Maximum sensor voltage", 0x09: "Time between transitions", 0x0A: "Sensor period"}
MIDS = {0x01: "O2 sensor monitor bank 1 sensor 1", 0x02: "O2 sensor monitor bank 1 sensor 2",
        0x21: "Catalyst monitor bank 1", 0x41: "O2 heater monitor bank 1 sensor 1",
        0x42: "O2 heater monitor bank 1 sensor 2"}
SPARK_MONITORS = ["Catalyst", "Heated catalyst", "Evap system", "Secondary air", "A/C refrigerant",
                  "O2 sensor", "O2 sensor heater", "EGR/VVT"]


def readiness(elm: ELM327):
    v = elm.read_pids([0x01]).get(0x01, {})
    out = {}
    for ecu, d in v.items():
        if len(d) < 4:
            continue
        mons = {}
        for i, name in enumerate(SPARK_MONITORS):
            if d[2] & (1 << i):
                mons[name] = "INCOMPLETE" if d[3] & (1 << i) else "complete"
        out[ecu] = {"mil": bool(d[0] & 0x80), "dtc_count": d[0] & 0x7F, "monitors": mons}
    return out


def freeze_frame(elm: ELM327):
    sup = elm.supported(0x02, extra=b"\x00")
    out = {}
    for ecu, pids in sup.items():
        rows = []
        for p in pids:
            r = elm.query(0x02, bytes([p, 0x00]))
            for m in r.data.get(ecu, []):
                if len(m) >= 3 and m[1] == p:
                    data = m[3:]
                    val, unit = (decode_dtc(data[0], data[1]), "") if p == 0x02 and len(data) >= 2 \
                        else decode_pid(p, data)
                    rows.append({"pid": f"{p:02X}", "name": pid_name(p), "value": val, "unit": unit})
        out[ecu] = rows
    return out


def monitor_tests(elm: ELM327):
    sup = elm.supported(0x06)
    out = {}
    for ecu, mids in sup.items():
        tests = []
        for mid in mids:
            r = elm.query(0x06, bytes([mid]), timeout=3.0)
            for m in r.data.get(ecu, []):
                body = m[1:]
                for i in range(0, len(body) - 8, 9):
                    rec = body[i:i + 9]
                    if rec[0] != mid:
                        continue
                    tid, uas = rec[1], rec[2]
                    signed = uas >= 0x80
                    vals = [int.from_bytes(rec[j:j + 2], "big", signed=signed) for j in (3, 5, 7)]
                    scale, unit = UAS.get(uas & 0x7F, (None, f"UAS 0x{uas:02X}"))
                    val, lo, hi = vals
                    fmt = (lambda x: round(x * scale, 4)) if scale else (lambda x: x)
                    tname = O2_TIDS.get(tid, f"Manufacturer test 0x{tid:02X}") if mid < 0x20 or 0x40 < mid < 0x60 \
                        else f"Test 0x{tid:02X}"
                    tests.append({"mid": f"{mid:02X}", "monitor": MIDS.get(mid, f"Monitor 0x{mid:02X}"),
                                  "tid": f"{tid:02X}", "test": tname, "value": fmt(val), "min": fmt(lo),
                                  "max": fmt(hi), "unit": unit, "pass": lo <= val <= hi})
        out[ecu] = tests
    return out


def run(elm: ELM327, say=print):
    ok, lines = elm.connect_vehicle()
    if not ok:
        say("No reply from the car: " + " | ".join(lines))
        return {}
    rep = {"readiness": readiness(elm)}
    for ecu, r in rep["readiness"].items():
        say(f"\n== Readiness ({ecu}) == MIL {'ON' if r['mil'] else 'off'}, {r['dtc_count']} stored DTC(s)")
        for k, v in r["monitors"].items():
            say(f"  {k:<18} {v}")
    codes, _ = elm.dtcs(0x03)
    pend, _ = elm.dtcs(0x07)
    rep["dtc_stored"], rep["dtc_pending"] = codes, pend
    say(f"\nStored DTCs: {codes}   Pending: {pend}")
    rep["freeze_frame"] = freeze_frame(elm)
    for ecu, rows in rep["freeze_frame"].items():
        say(f"\n== Freeze frame ({ecu}): conditions when the code was set ==")
        for x in rows:
            say(f"  {x['pid']}  {x['name']:<38} {x['value']} {x['unit']}")
    rep["monitor_tests"] = monitor_tests(elm)
    for ecu, tests in rep["monitor_tests"].items():
        say(f"\n== On-board monitor tests ({ecu}) ==")
        for t in tests:
            say(f"  {t['mid']}/{t['tid']} {t['monitor']:<34} {t['test']:<34} {t['value']} {t['unit']} "
                f"[{t['min']} .. {t['max']}] {'PASS' if t['pass'] else 'FAIL'}")
    return rep
