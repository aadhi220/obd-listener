"""Analyse O2 sensor behaviour from a dashboard CSV (long format: time,ecu,pid,name,value,unit,raw).

    python -m obdlisten.o2report reports/warmup-live.csv [--pid 14]

Looks at closed-loop periods only (the ECU ignores the sensor in open loop) and reports
switching rate, voltage range, lean->rich / rich->lean transition times, and any
'flat' stretches where the sensor stopped switching, which is what P0134 describes.
"""
from __future__ import annotations

import argparse
import csv
import statistics
from datetime import datetime

FLAT_S = 10.0       # swing below SWING_MIN for this long in closed loop = inactive stretch
SWING_MIN = 0.25    # V; a working narrowband sensor swings ~0.1-0.9 V within a few seconds
LOW, HIGH = 0.3, 0.6


def load(path, pid):
    o2, loop, rpm, ect, speed, stft = [], [], [], [], [], []
    with open(path, encoding="utf-8") as f:
        header = f.readline()
    if not header.startswith("time,ecu,pid"):
        return load_wide(path, pid)
    for r in csv.DictReader(open(path, encoding="utf-8")):
        t = datetime.fromisoformat(r["time"]).timestamp()
        p = r["pid"]
        if p in ("0C", "05", "0D", "06"):
            try:
                float(r["value"])
            except ValueError:
                continue  # truncated/garbled reading
        if p == pid and r["raw"]:
            o2.append((t, int(r["raw"][:2], 16) / 200))
        elif p == "03":
            loop.append((t, "closed" in r["value"]))
        elif p == "0C":
            rpm.append((t, float(r["value"])))
        elif p == "05":
            ect.append((t, float(r["value"])))
        elif p == "0D":
            speed.append((t, float(r["value"])))
        elif p == "06":
            stft.append((t, float(r["value"])))
    return o2, loop, rpm, ect, speed, stft


def load_wide(path, pid):
    """CSV written by `stream --csv`: one column per ECU:PID."""
    o2, loop, rpm, ect, speed, stft = [], [], [], [], [], []
    rows = list(csv.reader(open(path, encoding="utf-8")))
    cols = {h.split(" ")[0].split(":")[-1]: i for i, h in enumerate(rows[0][1:], 1)}
    for r in rows[1:]:
        t = datetime.fromisoformat(r[0]).timestamp()

        def num(p):
            try:
                return float(r[cols[p]].split(" ")[0]) if p in cols and r[cols[p]] else None
            except ValueError:
                return None
        if (v := num(pid)) is not None:
            o2.append((t, v))
        if "03" in cols and r[cols["03"]]:
            loop.append((t, "closed" in r[cols["03"]]))
        for p, lst in (("0C", rpm), ("05", ect), ("0D", speed), ("06", stft)):
            if (v := num(p)) is not None:
                lst.append((t, v))
    return o2, loop, rpm, ect, speed, stft


def throttle_tests(o2, rpm):
    """Find throttle blips and steady holds in the RPM trace and grade the O2 response."""
    out = {"snaps": [], "holds": []}
    i = 0
    while i < len(rpm):
        t0, r0 = rpm[i]
        if r0 < 1300:
            # blip: rpm climbs >= 800 above this idle sample within 2 s
            j = i + 1
            while j < len(rpm) and rpm[j][0] - t0 <= 2 and rpm[j][1] < r0 + 800:
                j += 1
            if j < len(rpm) and rpm[j][0] - t0 <= 2:
                k = j
                while k + 1 < len(rpm) and rpm[k + 1][1] >= rpm[k][1] * 0.97:
                    k += 1  # ride up to the peak / through a short hold
                t_peak, r_peak = rpm[k]
                # release = rpm starts dropping after the peak
                after_up = [(t, v) for t, v in o2 if t0 <= t <= t_peak + 0.5]
                rich = next((t for t, v in after_up if v >= 0.6), None)
                after_rel = [(t, v) for t, v in o2 if t_peak <= t <= t_peak + 4]
                lean = next((t for t, v in after_rel if v <= 0.3), None)
                out["snaps"].append({
                    "time": datetime.fromtimestamp(t0).strftime("%H:%M:%S"), "rpm_from": round(r0),
                    "rpm_peak": round(r_peak),
                    "o2_max": round(max((v for _, v in after_up), default=0), 3),
                    "o2_min_after_release": round(min((v for _, v in after_rel), default=1), 3),
                    "to_rich_ms": round((rich - t0) * 1000) if rich else None,
                    "to_lean_ms": round((lean - t_peak) * 1000) if lean else None,
                })
                while k < len(rpm) and rpm[k][1] > r0 + 300:
                    k += 1  # skip until back near idle
                i = k
                continue
        i += 1
    # holds: 1800-3200 rpm continuously for >= 10 s
    start = None
    for (t, r), nxt in zip(rpm, rpm[1:] + [(None, 0)]):
        inside = 1800 <= r <= 3200
        if inside and start is None:
            start = t
        if start is not None and (not inside or nxt[0] is None):
            if t - start >= 10:
                vs = [(ts, v) for ts, v in o2 if start + 3 <= ts <= t]  # skip transition
                cr = sum(1 for a, b in zip(vs, vs[1:]) if (a[1] - 0.45) * (b[1] - 0.45) < 0)
                if vs:
                    dur = vs[-1][0] - vs[0][0]
                    out["holds"].append({"time": datetime.fromtimestamp(start).strftime("%H:%M:%S"),
                                         "seconds": round(t - start),
                                         "rpm": round(statistics.median(r for ts, r in rpm if start <= ts <= t)),
                                         "o2_min": round(min(v for _, v in vs), 3),
                                         "o2_max": round(max(v for _, v in vs), 3),
                                         "crossings_per_10s": round(cr / dur * 10, 1) if dur else 0})
            start = None if not inside else start
    return out


def print_throttle(res):
    print("\n== Throttle tests ==")
    if not res["snaps"] and not res["holds"]:
        print("No blips or 2000-3000 rpm holds found in this log.")
        return
    for s in res["snaps"]:
        rich_ok = s["o2_max"] >= 0.8
        lean_ok = s["o2_min_after_release"] <= 0.2
        print(f"  Snap {s['time']}: {s['rpm_from']}->{s['rpm_peak']} rpm | O2 max {s['o2_max']} V "
              f"({'ok' if rich_ok else 'LOW, should exceed 0.8'}), to rich {s['to_rich_ms']} ms | "
              f"after release min {s['o2_min_after_release']} V ({'ok' if lean_ok else 'HIGH, should drop below 0.2'})"
              f", to lean {s['to_lean_ms']} ms")
    for h in res["holds"]:
        print(f"  Hold {h['time']}: {h['seconds']} s at ~{h['rpm']} rpm | O2 {h['o2_min']}-{h['o2_max']} V, "
              f"{h['crossings_per_10s']} crossings/10 s")
    print("  Healthy guide: snap reaches >0.8 V and drops <0.2 V on release, both within ~300 ms of the "
          "sample interval;\n  at 2500 rpm a good sensor crosses 0.45 V more often than at idle.")


def at(series, t, default=None):
    """Most recent value at or before t."""
    v = default
    for ts, x in series:
        if ts > t:
            break
        v = x
    return v


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("csv")
    ap.add_argument("--pid", default="14", help="O2 PID, 14 = bank 1 sensor 1")
    ap.add_argument("--since", help="only look for throttle tests after this time, HH:MM:SS")
    a = ap.parse_args(argv)
    o2, loop, rpm, ect, speed, stft = load(a.csv, a.pid)
    if not o2:
        print("No O2 samples in file")
        return
    closed = [(t, v) for t, v in o2 if at(loop, t, False)]
    print(f"Samples: {len(o2)} total, {len(closed)} in closed loop, "
          f"{datetime.fromtimestamp(o2[0][0]):%H:%M:%S}-{datetime.fromtimestamp(o2[-1][0]):%H:%M:%S}")
    if len(closed) < 20:
        print("Not enough closed-loop data yet")
        return
    vs = [v for _, v in closed]
    dur = closed[-1][0] - closed[0][0]

    # split into continuous segments (gaps = restarts / dropouts)
    segs, cur = [], [closed[0]]
    for p, q in zip(closed, closed[1:]):
        if q[0] - p[0] > 3:
            segs.append(cur)
            cur = []
        cur.append(q)
    segs.append(cur)

    crossings, flats, l2r, r2l = 0, [], [], []
    for seg in segs:
        for p, q in zip(seg, seg[1:]):
            if (p[1] - 0.45) * (q[1] - 0.45) < 0:
                crossings += 1
        # Inactive = the voltage swing stays small. A dead sensor sits near its 0.45 V bias and
        # 'crosses' 0.45 V on noise alone, so crossings can't detect it; swing can.
        bins: dict[int, list] = {}
        for t, v in seg:
            bins.setdefault(int((t - seg[0][0]) // 5), []).append(v)
        run_start = None
        for b in range(max(bins) + 2):
            vals = bins.get(b)
            flat = bool(vals) and max(vals) - min(vals) < SWING_MIN
            t_b = seg[0][0] + b * 5
            if flat and run_start is None:
                run_start = t_b
            elif not flat and run_start is not None:
                if min(t_b, seg[-1][0]) - run_start >= FLAT_S:
                    flats.append((run_start, min(t_b, seg[-1][0])))
                run_start = None
        # transition times between LOW and HIGH thresholds (limited by ~0.3 s sampling)
        state, t_leave = None, None
        for t, v in seg:
            if v <= LOW:
                if state == "high" and t_leave:
                    r2l.append(t - t_leave)
                state, t_leave = "low", None
            elif v >= HIGH:
                if state == "low" and t_leave:
                    l2r.append(t - t_leave)
                state, t_leave = "high", None
            elif t_leave is None:
                t_leave = t
    covered = sum(s[-1][0] - s[0][0] for s in segs)
    hz = crossings / 2 / covered if covered else 0
    print(f"Closed-loop time analysed: {covered:.0f} s in {len(segs)} segment(s)")
    print(f"Voltage: min {min(vs):.3f} V, max {max(vs):.3f} V, median {statistics.median(vs):.3f} V")
    print(f"Switching: {crossings} crossings of 0.45 V = {hz:.2f} cycles/s "
          f"({crossings / covered * 10:.1f} crossings per 10 s)")
    if l2r:
        print(f"Lean->rich transition ({LOW}->{HIGH} V): median {statistics.median(l2r) * 1000:.0f} ms "
              f"(max {max(l2r) * 1000:.0f} ms, n={len(l2r)})")
    if r2l:
        print(f"Rich->lean transition ({HIGH}->{LOW} V): median {statistics.median(r2l) * 1000:.0f} ms "
              f"(max {max(r2l) * 1000:.0f} ms, n={len(r2l)})")
    print("  (sampling is ~300 ms, so anything under ~300 ms just means 'fast')")
    if stft:
        st = [v for t, v in stft if at(loop, t, False)]
        if st:
            print(f"Short term fuel trim in closed loop: {min(st):+.1f}% .. {max(st):+.1f}%, "
                  f"median {statistics.median(st):+.1f}%")
    print(f"\nInactive stretches (swing < {SWING_MIN} V for >= {FLAT_S:.0f} s in closed loop): {len(flats)}")
    for s, e in flats:
        mid = (s + e) / 2
        seg_v = [v for t, v in closed if s <= t <= e]
        print(f"  {datetime.fromtimestamp(s):%H:%M:%S} for {e - s:.0f} s at "
              f"{min(seg_v):.2f}-{max(seg_v):.2f} V | rpm {at(rpm, mid)} speed {at(speed, mid)} "
              f"coolant {at(ect, mid)}")
    verdict = []
    if max(vs) - min(vs) < 0.2:
        verdict.append("Sensor is flat in closed loop: consistent with an active P0134.")
    elif flats:
        verdict.append("Sensor switches but has flat stretches: look at what rpm/speed they happen at.")
    else:
        verdict.append("Sensor switches normally through the whole closed-loop log; fault not reproduced.")
    if max(vs) < 0.75 or min(vs) > 0.2:
        verdict.append("Voltage swing is narrow (should reach <0.2 V and >0.75 V): possible ageing sensor.")
    if l2r and statistics.median(l2r) > 0.5 or r2l and statistics.median(r2l) > 0.5:
        verdict.append("Transitions slower than 0.5 s: sensor may be lazy.")
    print("\nVerdict: " + " ".join(verdict))
    if a.since:
        cut = datetime.fromisoformat(f"{datetime.fromtimestamp(o2[0][0]):%Y-%m-%d}T{a.since}").timestamp()
        o2, rpm = [x for x in o2 if x[0] >= cut], [x for x in rpm if x[0] >= cut]
    print_throttle(throttle_tests(o2, rpm))


if __name__ == "__main__":
    main()
