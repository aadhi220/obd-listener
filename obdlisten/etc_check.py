"""Electronic throttle sanity check across all logs.

    python -m obdlisten.etc_check reports

Pedal sensors D and E are redundant tracks of one sensor and should move together at a fixed ratio.
Throttle position A (PID 11) and B (PID 47) are the throttle-body sensors. Commanded throttle (4C) is what
the ECU asks for. Glitches or disagreements here are what make an ECU ignore the pedal.
"""
from __future__ import annotations

import statistics as st
import sys
from pathlib import Path

from .combined import at, fmt, load


def main(argv=None):
    S = load(Path((argv or sys.argv[1:] or ["reports"])[0]))
    D, E, TA, TB, CMD, REL = (S.get(p, []) for p in ("49", "4A", "11", "47", "4C", "45"))
    rpm, o2, loop = S.get("0C", []), S.get("14", []), S.get("03", [])
    print(f"Samples: pedal D {len(D)}, pedal E {len(E)}, throttle A {len(TA)}, throttle B {len(TB)}, "
          f"commanded {len(CMD)}")

    def pairs(a, b, max_dt=0.6):
        out = []
        for t, v in a:
            w = at(b, t, max_dt)
            if w is not None:
                out.append((t, v, w))
        return out

    # Pedal D vs E
    pe = pairs(D, E)
    if pe:
        idle = [(t, d, e) for t, d, e in pe if d < 16]
        print(f"\nPedal D vs E: {len(pe)} paired readings")
        print(f"  at rest: D {st.median(d for _, d, _ in idle):.1f}% E {st.median(e for _, _, e in idle):.1f}%")
        moved = [(t, d, e) for t, d, e in pe if d >= 16]
        if moved:
            r = [(d - 13.7) / max(e - 7.1, 0.1) for _, d, e in moved if e > 8]
            print(f"  pressed: {len(moved)} readings, D range {min(d for _, d, _ in moved):.1f}-"
                  f"{max(d for _, d, _ in moved):.1f}%" + (f", (D-rest)/(E-rest) median {st.median(r):.2f}" if r else ""))
        odd = [(t, d, e) for t, d, e in pe if abs((d - 13.7) - 2 * (e - 7.1)) > 6 and (d > 16 or e > 9)]
        print(f"  readings where D and E disagree (beyond a 2:1 track ratio +-6%): {len(odd)}")
        for t, d, e in odd[:10]:
            print(f"    {fmt(t)} D {d}% E {e}%")
        jumps = [(t, d) for t, d, _ in idle if abs(d - 13.7) > 1.0]
        print(f"  at-rest readings off the normal {13.7}%: {len(jumps)}")

    # Throttle A vs B, actual vs commanded
    tb = pairs(TA, TB)
    if tb:
        diff = [a - b for _, a, b in tb]
        print(f"\nThrottle A vs B: {len(tb)} pairs, A-B median {st.median(diff):+.1f}%, "
              f"range {min(diff):+.1f}..{max(diff):+.1f}%")
    rc = pairs(REL, CMD)
    if rc:
        diff = [r - c for _, r, c in rc]
        big = [(t, r, c) for t, r, c in rc if abs(r - c) > 8]
        print(f"Relative throttle vs commanded: {len(rc)} pairs, median diff {st.median(diff):+.1f}%, "
              f"pairs off by >8%: {len(big)}")
        for t, r, c in big[:10]:
            print(f"    {fmt(t)} actual(rel) {r}% commanded {c}% rpm {at(rpm, t)}")

    # Anything unusual in pedal/throttle during O2 dropouts?
    print("\nPedal / throttle readings during and around O2 dropouts:")
    for s, e in ((23 * 3600 + 44 * 60 + 25, 23 * 3600 + 47 * 60 + 40), (23 * 3600 + 57 * 60 + 55, 23 * 3600 + 59 * 60 + 40)):
        base = D[0][0] - (D[0][0] % 86400)  # not used for exact tz; match by clock string instead
        def in_win(t):
            hms = fmt(t)
            h, m, sec = map(int, hms.split(":"))
            x = h * 3600 + m * 60 + sec
            return s <= x <= e
        for name, ser in (("pedal D", D), ("pedal E", E), ("throttle B", TB), ("commanded", CMD)):
            vals = [v for t, v in ser if in_win(t)]
            if vals:
                print(f"  {fmt_clock(s)}-{fmt_clock(e)} {name:<11} n={len(vals):<3} {min(vals):.1f}-{max(vals):.1f}%")


def fmt_clock(x):
    return f"{x // 3600:02d}:{x % 3600 // 60:02d}:{x % 60:02d}"


if __name__ == "__main__":
    main()
