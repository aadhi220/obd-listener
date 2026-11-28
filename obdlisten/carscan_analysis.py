"""Fault hunt across Car Scanner exports.

    python -m obdlisten.carscan_analysis carscanner-export

Per log: running time, O2 sensor 1 dead time, pedal-vs-throttle disagreements (ECU not following the pedal),
pedal track D/E disagreement, throttle sensor disagreement, module voltage dips/spikes while running,
physically impossible readings, and long-term fuel trim. Each PID is sampled at a different moment, so
values are paired with the nearest reading of the other PID within MAX_DT seconds.
"""
from __future__ import annotations

import bisect
import statistics as st
import sys
from datetime import datetime
from pathlib import Path

from .carscanner import load

MAX_DT = 2.0
PSI_KPA = 6.89476
N = {  # short names
    "rpm": "Engine RPM", "spd": "Vehicle speed", "pd": "Absolute pedal position D", "pe": "Absolute pedal position E",
    "cmd": "Commanded throttle actuator", "rel": "Relative throttle position", "tpa": "Throttle position",
    "tpb": "Absolute throttle position B", "o2": "Oxygen sensor 1 Bank 1 Voltage", "o2b": "Oxygen sensor 2 Bank 1 Voltage",
    "volt": "Control module voltage", "map": "Intake manifold absolute pressure", "tim": "Timing advance",
    "ltft": "Long term fuel % trim - Bank 1", "stft": "Short term fuel % trim - Bank 1",
    "ect": "Engine coolant temperature", "fs": "Fuel economizer (based on fuel system status and throttle position)",
    "load": "Calculated engine load value", "mil": "Distance traveled with MIL on",
}


class Series:
    def __init__(self, pts):
        self.p = [(t, v) for t, v in pts if isinstance(v, float)]
        self.t = [x[0] for x in self.p]

    def near(self, t, dt=MAX_DT):
        i = bisect.bisect_left(self.t, t)
        best = None
        for j in (i - 1, i):
            if 0 <= j < len(self.p) and abs(self.p[j][0] - t) <= dt:
                if best is None or abs(self.p[j][0] - t) < abs(best[0] - t):
                    best = self.p[j]
        return None if best is None else best[1]

    def __len__(self):
        return len(self.p)


def hm(t):
    return datetime.fromtimestamp(t).strftime("%H:%M:%S")


def analyse(f: Path):
    raw = load(f)
    S = {k: Series(raw.get(v, [])) for k, v in N.items()}
    if len(S["rpm"]) < 20:
        print(f"\n### {f.name}: too short / no engine data, skipped")
        return None
    run = [(t, v) for t, v in S["rpm"].p if v > 400]
    dur = (S["rpm"].p[-1][0] - S["rpm"].p[0][0]) / 60
    ect_max = max((v for _, v in S["ect"].p), default=None)
    print(f"\n### {f.name}: {dur:.0f} min logged, engine running in {len(run)}/{len(S['rpm'])} rpm samples, "
          f"max speed {max((v for _, v in S['spd'].p), default=0):.0f} km/h, max coolant {ect_max}")
    res = {"file": f.name}

    # O2 dead (bias) time while running and warm
    o2 = [(t, v) for t, v in S["o2"].p if (S["rpm"].near(t, 6) or 0) > 400 and (S["ect"].near(t, 60) or 80) >= 70]
    if o2:
        dead = [0.43 <= v <= 0.47 for _, v in o2]
        # require 3 consecutive bias samples to count as dead (normal switching passes through briefly)
        runs, c = 0, 0
        dead_samples = 0
        for d in dead:
            c = c + 1 if d else 0
            if c == 3:
                runs += 1
                dead_samples += 3
            elif c > 3:
                dead_samples += 1
        pct = dead_samples / len(o2) * 100
        res["o2_dead_pct"] = pct
        print(f"  O2 sensor 1 (warm, running): {len(o2)} samples, dead at bias {pct:.0f}% of the time "
              f"({runs} dead stretches)")
    fs = [v for _, v in S["fs"].p]
    if fs:
        cnt = {k: sum(1 for v in fs if v == k) for k in sorted(set(fs))}
        print(f"  'Fuel economizer' status codes (car scanner): {cnt}")

    # Pedal vs commanded throttle: ECU ignoring the pedal
    ign = []
    for t, d in S["pd"].p:
        c = S["cmd"].near(t)
        r = S["rpm"].near(t)
        if c is None or r is None:
            continue
        if d >= 30 and c <= 8 and r > 400:
            ign.append((t, d, c, r, S["spd"].near(t, 3)))
    pairs = sum(1 for t, d in S["pd"].p if d >= 30 and S["cmd"].near(t) is not None)
    res["pedal_ignored"] = len(ign)
    print(f"  Pedal pressed (D>=30%) with commanded throttle <=8% (ECU not following pedal): {len(ign)} "
          f"of {pairs} pressed-pedal readings")
    for t, d, c, r, s in ign[:12]:
        print(f"     {hm(t)} pedal D {d:.0f}% -> commanded {c:.1f}%, rpm {r:.0f}, speed {s}")

    # Pedal D vs E (E ~ half of D's travel)
    bad_de = []
    for t, d in S["pd"].p:
        e = S["pe"].near(t, 0.3)  # D and E are requested together; tight window
        if e is None:
            continue
        if abs((d - 13.7) - 2 * (e - 7.06)) > 8:
            bad_de.append((t, d, e))
    res["pedal_DE_mismatch"] = len(bad_de)
    print(f"  Pedal tracks D/E disagree (>8%): {len(bad_de)}")
    for t, d, e in bad_de[:8]:
        print(f"     {hm(t)} D {d:.1f}% E {e:.1f}%")

    # Throttle sensors A vs B, actual vs commanded
    bad_ab = [(t, a, S["tpb"].near(t, 0.3)) for t, a in S["tpa"].p
              if S["tpb"].near(t, 0.3) is not None and abs(a - S["tpb"].near(t, 0.3)) > 10]
    res["throttle_AB_mismatch"] = len(bad_ab)
    print(f"  Throttle sensors A/B disagree (>10%): {len(bad_ab)}")
    for t, a, b in bad_ab[:6]:
        print(f"     {hm(t)} A {a:.1f}% B {b:.1f}%")
    bad_rc = [(t, r, S["cmd"].near(t, 0.5)) for t, r in S["rel"].p
              if S["cmd"].near(t, 0.5) is not None and abs(r - S["cmd"].near(t, 0.5)) > 15]
    res["throttle_vs_cmd"] = len(bad_rc)
    print(f"  Actual (relative) throttle vs commanded differ by >15%: {len(bad_rc)}")
    for t, r, c in bad_rc[:6]:
        print(f"     {hm(t)} actual {r:.1f}% commanded {c:.1f}% rpm {S['rpm'].near(t)}")

    # Voltage while running
    vr = [(t, v) for t, v in S["volt"].p if (S["rpm"].near(t, 3) or 0) > 500]
    if vr:
        lows = [(t, v) for t, v in vr if v < 12.5]
        highs = [(t, v) for t, v in vr if v > 15.5]
        res["volt_low"], res["volt_high"] = len(lows), len(highs)
        print(f"  Control module voltage while running: median {st.median(v for _, v in vr):.2f} V, "
              f"min {min(v for _, v in vr):.2f}, max {max(v for _, v in vr):.2f}; <12.5 V: {len(lows)}, >15.5 V: {len(highs)}")
        for t, v in (lows + highs)[:10]:
            print(f"     {hm(t)} {v:.2f} V  rpm {S['rpm'].near(t)} speed {S['spd'].near(t, 3)}")

    # Impossible readings
    imp = [(t, "MAP", v * PSI_KPA) for t, v in S["map"].p if v * PSI_KPA > 106 or v == 0 and (S["rpm"].near(t, 3) or 0) > 400]
    imp += [(t, "timing", v) for t, v in S["tim"].p if v < -30]
    res["impossible"] = len(imp)
    if imp:
        print(f"  Physically implausible readings: {len(imp)}")
        for t, k, v in imp[:8]:
            print(f"     {hm(t)} {k} {v:.1f}  rpm {S['rpm'].near(t)}  volt {S['volt'].near(t, 5)}  "
                  f"pedal {S['pd'].near(t, 5)}  cmd {S['cmd'].near(t, 5)}")

    lt = [v for _, v in S["ltft"].p if (S["rpm"].near(_, 5) or 0) > 400]
    if lt:
        res["ltft_max"] = max(lt)
        print(f"  Long-term fuel trim: median {st.median(lt):+.1f}%, max {max(lt):+.1f}%")
    mil = [v for _, v in S["mil"].p]
    if mil:
        print(f"  Distance with MIL on: {min(mil):.0f} -> {max(mil):.0f} km")
    return res


def main(argv=None):
    folder = Path((argv or sys.argv[1:] or ["carscanner-export"])[0])
    for f in sorted(folder.glob("*.csv")):
        analyse(f)


if __name__ == "__main__":
    main()
