"""Combined analysis of every CSV log in a folder (long and wide formats).

    python -m obdlisten.combined reports

Merges all readings into one time series per PID, then reports:
engine runs, O2 sensor 1 dropouts and their conditions, healthy O2 behaviour, the downstream
sensor as a cross-check, fuel trims, idle stability and charging voltage.
"""
from __future__ import annotations

import bisect
import csv
import statistics as st
import sys
from datetime import datetime
from pathlib import Path

SKIP = {"sim-stream.csv"}


def load(folder: Path):
    s: dict[str, dict[float, object]] = {}

    def put(pid, t, v):
        s.setdefault(pid, {})[t] = v

    for f in sorted(folder.glob("*.csv")):
        if f.name in SKIP:
            continue
        rows = list(csv.reader(open(f, encoding="utf-8")))
        if not rows:
            continue
        if rows[0][:3] == ["time", "ecu", "pid"]:
            for r in rows[1:]:
                if len(r) < 7 or r[1] != "7E8":
                    continue
                t = datetime.fromisoformat(r[0]).timestamp()
                pid, val, raw = r[2], r[4], r[6]
                if pid in ("14", "15") and raw:
                    put(pid, t, int(raw[:2], 16) / 200)
                elif pid == "03":
                    put(pid, t, val)
                else:
                    try:
                        put(pid, t, float(val))
                    except ValueError:
                        pass
        else:  # wide: one column per ECU:PID
            cols = {}
            for i, h in enumerate(rows[0][1:], 1):
                k = h.split(" ")[0]
                if k.startswith("7E8:"):
                    cols[k[4:]] = i
            for r in rows[1:]:
                t = datetime.fromisoformat(r[0]).timestamp()
                for pid, i in cols.items():
                    v = r[i] if i < len(r) else ""
                    if not v:
                        continue
                    if pid == "03":
                        put(pid, t, v)
                    else:
                        try:
                            put(pid, t, float(v.split(" ")[0]))
                        except ValueError:
                            pass
    return {p: sorted(d.items()) for p, d in s.items()}


_KEYS: dict[int, list] = {}


def at(series, t, max_age=15.0):
    """Most recent value at or before t (within max_age seconds)."""
    if not series:
        return None
    keys = _KEYS.get(id(series))
    if keys is None:
        keys = _KEYS[id(series)] = [x[0] for x in series]
    i = bisect.bisect_right(keys, t) - 1
    if i < 0 or t - series[i][0] > max_age:
        return None
    return series[i][1]


def fmt(t):
    return datetime.fromtimestamp(t).strftime("%H:%M:%S")


def engine_runs(rpm, gap=20):
    """Split into runs where rpm > 300, separated by gaps or rpm 0."""
    runs, cur = [], None
    for t, v in rpm:
        if v > 300:
            if cur and t - cur[1] > gap:
                runs.append(cur)
                cur = None
            cur = [cur[0] if cur else t, t]
        elif cur:
            runs.append(cur)
            cur = None
    if cur:
        runs.append(cur)
    return runs


def main(argv=None):
    folder = Path((argv or sys.argv[1:] or ["reports"])[0])
    S = load(folder)
    o2, o2b, rpm, loop = S.get("14", []), S.get("15", []), S.get("0C", []), S.get("03", [])
    ect, stft, ltft, volt, mapk = S.get("05", []), S.get("06", []), S.get("07", []), S.get("42", []), S.get("0B", [])
    runt = S.get("1F", [])
    print(f"Data: {len(o2)} O2-1 samples, {len(rpm)} rpm samples, {fmt(o2[0][0])} -> {fmt(o2[-1][0])}\n")

    print("== Logged engine running periods ==")
    for a, b in engine_runs(rpm):
        rt = at(runt, a + 60, 120)
        print(f"  {fmt(a)} -> {fmt(b)}  ({(b - a) / 60:.1f} min logged)" +
              (f"  run-time counter ~{rt - 60:.0f} s at log start" if rt is not None else ""))

    # ---- dropouts: >= 3 s flat inside the ECU bias window -----------------
    print("\n== O2 sensor 1 dropouts (flat at 0.43-0.47 V bias for >= 3 s, engine warm) ==")
    drops, cur = [], []
    for t, v in o2:
        warm = (at(ect, t, 120) or 0) >= 70
        if 0.43 <= v <= 0.47 and warm and (not cur or t - cur[-1][0] < 2):
            cur.append((t, v))
        else:
            if cur and cur[-1][0] - cur[0][0] >= 3:
                drops.append(cur)
            cur = [(t, v)] if (0.43 <= v <= 0.47 and warm) else []
    if cur and cur[-1][0] - cur[0][0] >= 3:
        drops.append(cur)
    times = [x[0] for x in o2]
    for d in drops:
        s, e = d[0][0], d[-1][0]
        i, j = times.index(s), times.index(e)
        prev_v = o2[i - 1][1] if i else None
        next_v = o2[j + 1][1] if j + 1 < len(o2) and o2[j + 1][0] - e < 2 else None
        prev_gap = (s - o2[i - 1][0]) if i else None
        ended = "engine/log stopped" if next_v is None else f"snapped back to {next_v:.3f} V"
        run_start = next((a for a, b in engine_runs(rpm) if a <= s <= b), None)
        print(f"  {fmt(s)} for {e - s:5.0f} s | entered from {prev_v:.3f} V in {prev_gap * 1000:.0f} ms, {ended}")
        print(f"      rpm {at(rpm, s):.0f}, coolant {at(ect, s, 120)}, MAP {at(mapk, s, 120)}, "
              f"module V {at(volt, s, 120)}, loop '{at(loop, s, 60)}', "
              f"{(s - run_start) / 60:.1f} min into the logged run" if run_start else "")

    dropped = lambda t: any(d[0][0] <= t <= d[-1][0] for d in drops)

    # ---- healthy O2 behaviour (warm, closed loop, not dropped) ------------
    good = [(t, v) for t, v in o2 if (at(ect, t, 120) or 0) >= 75 and "closed" in str(at(loop, t, 60))
            and not dropped(t)]
    if good:
        vs = [v for _, v in good]
        dur = sum(min(b[0] - a[0], 1) for a, b in zip(good, good[1:]))
        cr = sum(1 for a, b in zip(good, good[1:]) if b[0] - a[0] < 1 and (a[1] - .45) * (b[1] - .45) < 0)
        frac_rich = sum(v > 0.45 for v in vs) / len(vs)
        print(f"\n== O2 sensor 1 when working (warm, closed loop, {dur / 60:.1f} min) ==")
        print(f"  range {min(vs):.2f}-{max(vs):.2f} V, 5th-95th pct {sorted(vs)[len(vs) // 20]:.2f}-"
              f"{sorted(vs)[len(vs) * 19 // 20]:.2f} V, median {st.median(vs):.2f} V")
        print(f"  {cr / dur * 10:.1f} crossings per 10 s; time spent rich (>0.45 V): {frac_rich * 100:.0f}%")

    # ---- downstream sensor cross-check -----------------------------------
    if o2b:
        warm_b = [v for t, v in o2b if (at(ect, t, 120) or 0) >= 80]
        print(f"\n== O2 sensor 2 (downstream, after catalyst), engine warm: {len(warm_b)} samples ==")
        if warm_b:
            print(f"  range {min(warm_b):.2f}-{max(warm_b):.2f} V, median {st.median(warm_b):.2f} V, "
                  f"stdev {st.pstdev(warm_b):.3f} V")

    # ---- fuel trims --------------------------------------------------------
    def warm_closed(series):
        return [(t, v) for t, v in series if (at(ect, t, 120) or 0) >= 75
                and "closed" in str(at(loop, t, 60)) and not dropped(t)]
    print("\n== Fuel trims (warm, closed loop, sensor working) ==")
    for name, ser in (("Short term", stft), ("Long term", ltft)):
        w = [v for _, v in warm_closed(ser)]
        if w:
            print(f"  {name}: median {st.median(w):+.1f}%, 5th-95th pct {sorted(w)[len(w) // 20]:+.1f}% .. "
                  f"{sorted(w)[len(w) * 19 // 20]:+.1f}% (n={len(w)})")
    lt = warm_closed(ltft)
    if lt:
        by = {}
        for t, v in lt:
            by.setdefault(fmt(t)[:4] + "0", []).append(v)
        print("  Long term trim by 10 min: " + ", ".join(f"{k}: {st.median(v):+.1f}%" for k, v in by.items()))

    # ---- idle stability ----------------------------------------------------
    print("\n== Hot idle stability (rpm < 900, coolant >= 80, no throttle) ==")
    groups = {}
    for t, v in rpm:
        if v >= 900 or (at(ect, t, 120) or 0) < 80:
            continue
        lp = str(at(loop, t, 60))
        m = at(mapk, t, 30)
        ld = "loaded (MAP>=45)" if m and m >= 45 else "unloaded"
        key = ("fault" if "fault" in lp else "closed" if "closed" in lp else "other") + ", " + ld
        groups.setdefault(key, []).append((t, v))
    for k, pts in sorted(groups.items()):
        bins = {}
        for t, v in pts:
            bins.setdefault(int(t // 5), []).append(v)
        sds = [st.pstdev(b) for b in bins.values() if len(b) >= 5]
        print(f"  {k:<28} median {st.median(v for _, v in pts):.0f} rpm, typical 5-s wobble sd "
              f"{st.median(sds) if sds else 0:.0f} rpm, worst {max(sds) if sds else 0:.0f} rpm ({len(pts)} samples)")

    # ---- charging ----------------------------------------------------------
    if volt:
        running = [v for t, v in volt if (at(rpm, t, 10) or 0) > 400]
        if running:
            print(f"\n== Charging voltage (engine running) == min {min(running):.2f} V, median "
                  f"{st.median(running):.2f} V, max {max(running):.2f} V (n={len(running)})")


if __name__ == "__main__":
    main()
