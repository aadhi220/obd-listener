"""Inspect pedal track D/E disagreements in Car Scanner logs.

    python -m obdlisten.pedal_events carscanner-export

1. Timing: are D and E read in the same response (same timestamp)? If so, a mismatch is real, not skew.
2. For every mismatch, print the surrounding 20 s of pedal D/E, commanded throttle, rpm and speed.
3. Classify each mismatch: E stuck near rest while D pressed (pattern A), D near rest while E high (pattern B).
"""
from __future__ import annotations

import statistics as st
import sys
from datetime import datetime
from pathlib import Path

from .carscanner import load

REST_D, REST_E = 13.7, 7.06


def hm(t):
    return datetime.fromtimestamp(t).strftime("%H:%M:%S")


def main(argv=None):
    folder = Path((argv or sys.argv[1:] or ["carscanner-export"])[0])
    allA = allB = total_pairs = 0
    for f in sorted(folder.glob("*.csv")):
        d = load(f)
        D = [(t, v) for t, v in d.get("Absolute pedal position D", []) if isinstance(v, float)]
        E = [(t, v) for t, v in d.get("Absolute pedal position E", []) if isinstance(v, float)]
        if not D or not E:
            continue
        Et = {round(t, 3): v for t, v in E}
        same = [(t, v, Et[round(t, 3)]) for t, v in D if round(t, 3) in Et]
        gaps = []
        for t, _ in D[:300]:
            nearest = min(E, key=lambda x: abs(x[0] - t))
            gaps.append(abs(nearest[0] - t))
        print(f"\n### {f.name}: {len(D)} D / {len(E)} E readings; {len(same)} pairs share an identical timestamp; "
              f"median D-E time gap {st.median(gaps) * 1000:.0f} ms")
        pairs = same if len(same) > len(D) * 0.5 else [
            (t, v, min(E, key=lambda x: abs(x[0] - t))[1]) for t, v in D]
        total_pairs += len(pairs)
        cmd = [(t, v) for t, v in d.get("Commanded throttle actuator", []) if isinstance(v, float)]
        rpm = [(t, v) for t, v in d.get("Engine RPM", []) if isinstance(v, float)]
        spd = [(t, v) for t, v in d.get("Vehicle speed", []) if isinstance(v, float)]
        A = [(t, dv, ev) for t, dv, ev in pairs if dv - REST_D > 10 and ev - REST_E < 2]
        B = [(t, dv, ev) for t, dv, ev in pairs if ev - REST_E > 5 and dv - REST_D < 2]
        allA += len(A)
        allB += len(B)
        pressed = [(t, dv, ev) for t, dv, ev in pairs if dv - REST_D > 10]
        ratios = [(ev - REST_E) / (dv - REST_D) for t, dv, ev in pressed if ev - REST_E >= 2]
        print(f"  pressed (D > rest+10): {len(pressed)}; normal E/D travel ratio when both move: "
              f"{st.median(ratios):.2f}" if ratios else "  no pressed readings")
        print(f"  pattern A (D pressed, E stuck at rest): {len(A)}; pattern B (E pressed, D at rest): {len(B)}")
        for t, dv, ev in A:
            print(f"   - A at {hm(t)}: D {dv:.1f}% E {ev:.1f}%")
            win = lambda s: [(x, v) for x, v in s if t - 10 <= x <= t + 12]
            rows = sorted([(x, "D", v) for x, v in win(D)] + [(x, "E", v) for x, v in win(E)] +
                          [(x, "cmd", v) for x, v in win(cmd)] + [(x, "rpm", v) for x, v in win(rpm)] +
                          [(x, "spd", v) for x, v in win(spd)])
            line, cur = [], None
            for x, k, v in rows:
                s = hm(x)
                if s != cur:
                    if line:
                        print("       " + "  ".join(line))
                    line, cur = [s], s
                line.append(f"{k} {v:.0f}" if k in ("rpm", "spd") else f"{k} {v:.1f}")
            if line:
                print("       " + "  ".join(line))
    print(f"\nTOTAL: {total_pairs} pedal readings, pattern A {allA}, pattern B {allB}")


if __name__ == "__main__":
    main()
