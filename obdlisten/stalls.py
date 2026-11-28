"""Stalls and sustained pedal-track faults in Car Scanner logs.

    python -m obdlisten.stalls carscanner-export

- Read order of pedal D vs E (decides which direction a timing-skew mismatch can take).
- Sustained pedal faults: two or more consecutive D readings pressed while E stays at rest (cannot be skew).
- Stalls: rpm falls to 0 after running, followed by a restart within 2 minutes (a key-off ends with no restart).
  For each, the 60 s before the stall with every relevant PID.
"""
from __future__ import annotations

import statistics as st
import sys
from datetime import datetime
from pathlib import Path

from .carscanner import load

PSI_KPA = 6.89476
SHOW = [("Engine RPM", "rpm", "{:.0f}"), ("Vehicle speed", "spd", "{:.0f}"),
        ("Absolute pedal position D", "pedD", "{:.0f}"), ("Absolute pedal position E", "pedE", "{:.0f}"),
        ("Commanded throttle actuator", "cmd", "{:.0f}"), ("Relative throttle position", "thr", "{:.0f}"),
        ("Intake manifold absolute pressure", "MAP", "{:.0f}"), ("Calculated engine load value", "load", "{:.0f}"),
        ("Timing advance", "tim", "{:.1f}"), ("Short term fuel % trim - Bank 1", "stft", "{:+.0f}"),
        ("Long term fuel % trim - Bank 1", "ltft", "{:+.0f}"), ("Oxygen sensor 1 Bank 1 Voltage", "o2", "{:.2f}"),
        ("Control module voltage", "V", "{:.1f}"), ("Engine coolant temperature", "ect", "{:.0f}"),
        ("Intake air temperature", "iat", "{:.0f}"), ("Commanded evaporative purge", "purge", "{:.0f}"),
        ("Fuel economizer (based on fuel system status and throttle position)", "fs", "{:.0f}")]


def hm(t):
    return datetime.fromtimestamp(t).strftime("%H:%M:%S")


def num(series):
    return [(t, v) for t, v in series if isinstance(v, float)]


def main(argv=None):
    folder = Path((argv or sys.argv[1:] or ["carscanner-export"])[0])
    for f in sorted(folder.glob("*.csv")):
        d = load(f)
        D, E = num(d.get("Absolute pedal position D", [])), num(d.get("Absolute pedal position E", []))
        rpm = num(d.get("Engine RPM", []))
        if len(rpm) < 20:
            continue
        print(f"\n### {f.name}")
        if D and E:
            signed = []
            for t, _ in D[:400]:
                n = min(E, key=lambda x: abs(x[0] - t))
                signed.append(n[0] - t)
            print(f"  E is read {st.median(signed) * 1000:+.0f} ms after D (median)")
            # sustained: consecutive D readings pressed with the matching E at rest
            streak, worst = [], []
            for t, dv in D:
                ev = min(E, key=lambda x: abs(x[0] - t))[1]
                if dv > 23.7 and ev < 8.1:
                    streak.append((t, dv, ev))
                else:
                    if len(streak) >= 2:
                        worst.append(streak)
                    streak = []
            print(f"  sustained pedal faults (>=2 consecutive D pressed with E at rest): {len(worst)}")
            for s in worst:
                print("    " + ", ".join(f"{hm(t)} D {dv:.0f} E {ev:.1f}" for t, dv, ev in s))
        # stalls
        stalls = []
        for (t0, v0), (t1, v1) in zip(rpm, rpm[1:]):
            if v0 > 300 and v1 == 0:
                restart = next((t for t, v in rpm if t1 < t < t1 + 120 and v > 300), None)
                if restart:
                    stalls.append((t1, restart))
        print(f"  stalls (rpm -> 0 then restarted within 2 min): {len(stalls)}")
        for ts, tr in stalls:
            print(f"   * stall at {hm(ts)}, restarted {hm(tr)}")
            cols = {short: num(d.get(name, [])) for name, short, _ in SHOW}
            for k in range(-45, 6, 5):
                t = ts + k
                cells = []
                for name, short, fm in SHOW:
                    s = [(x, v) for x, v in cols[short] if t - 2.5 <= x < t + 2.5]
                    if s:
                        v = s[-1][1] * (PSI_KPA if short == "MAP" else 1)
                        cells.append(f"{short} {fm.format(v)}")
                print(f"       {k:+4d}s " + "  ".join(cells))


if __name__ == "__main__":
    main()
