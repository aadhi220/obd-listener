"""Does a dead O2 signal drive the fuel trim (and the engine) lean?

    python -m obdlisten.leanout carscanner-export

The ECU compares O2 sensor 1 against ~0.45 V. A broken signal floats to the ECU's bias (~0.43-0.47 V).
If the bias sits just above 0.45 V the ECU reads 'rich' forever and keeps removing fuel while in closed loop.
This compares short-term fuel trim when the sensor is alive vs dead, in closed loop vs open loop,
and checks the trim right before each stall.
"""
from __future__ import annotations

import bisect
import statistics as st
import sys
from pathlib import Path

from .carscanner import load


def num(s):
    return [(t, v) for t, v in s if isinstance(v, float)]


def nearest(series, keys, t, dt):
    i = bisect.bisect_left(keys, t)
    best = None
    for j in (i - 1, i):
        if 0 <= j < len(series) and abs(series[j][0] - t) <= dt:
            if best is None or abs(series[j][0] - t) < abs(best[0] - t):
                best = series[j]
    return None if best is None else best[1]


def main(argv=None):
    folder = Path((argv or sys.argv[1:] or ["carscanner-export"])[0])
    groups: dict[str, list] = {}
    o2_dead_by_v: dict[str, list] = {"above 0.45": [], "below 0.45": []}
    for f in sorted(folder.glob("*.csv")):
        d = load(f)
        o2 = num(d.get("Oxygen sensor 1 Bank 1 Voltage", []))
        stft = num(d.get("Short term fuel % trim - Bank 1", []))
        fs = num(d.get("Fuel economizer (based on fuel system status and throttle position)", []))
        rpm = num(d.get("Engine RPM", []))
        if not o2 or not stft:
            continue
        ko, kf, kr = [x[0] for x in o2], [x[0] for x in fs], [x[0] for x in rpm]
        # dead = this and the neighbouring O2 samples all in the bias window
        dead_at = {}
        for i, (t, v) in enumerate(o2):
            win = o2[max(0, i - 1): i + 2]
            dead_at[t] = all(0.43 <= x <= 0.47 for _, x in win) and len(win) == 3
        for t, s in stft:
            if (nearest(rpm, kr, t, 3) or 0) < 400:
                continue
            i = bisect.bisect_left(ko, t)
            cand = [o2[j] for j in (i - 1, i) if 0 <= j < len(o2) and abs(o2[j][0] - t) < 3]
            if not cand:
                continue
            ot, ov = min(cand, key=lambda x: abs(x[0] - t))
            dead = dead_at.get(ot, False)
            st_code = nearest(fs, kf, t, 3)
            loop = {1.0: "closed", -1.0: "status -1", 0.0: "status 0", 2.0: "status 2"}.get(st_code, "unknown")
            key = f"O2 {'DEAD ' if dead else 'alive'} | {loop}"
            groups.setdefault(key, []).append(s)
            if dead and loop == "closed":
                o2_dead_by_v["above 0.45" if ov > 0.45 else "below 0.45"].append(s)
    print("Short-term fuel trim by O2 state and Car Scanner fuel status code:")
    for k in sorted(groups):
        v = groups[k]
        print(f"  {k:<28} n={len(v):5d}  median {st.median(v):+6.1f}%  5th pct {sorted(v)[len(v) // 20]:+6.1f}%  "
              f"share <= -10%: {sum(x <= -10 for x in v) / len(v) * 100:4.0f}%  share >= +10%: "
              f"{sum(x >= 10 for x in v) / len(v) * 100:4.0f}%")
    print("\nDead O2 in closed loop, split by which side of 0.45 V the stuck value sits:")
    for k, v in o2_dead_by_v.items():
        if v:
            print(f"  stuck {k}: n={len(v)}, median trim {st.median(v):+.1f}%, min {min(v):+.1f}%, max {max(v):+.1f}%")


if __name__ == "__main__":
    main()
