"""List MARK presses in head-unit recordings with what the car was doing around each one.

    python -m obddash.marks reports/headunit/drive-20261124-101500.csv [--window 10]
    python -m obddash.marks reports/headunit            (every recording in the folder)
"""
from __future__ import annotations

import argparse
import csv
from datetime import datetime
from pathlib import Path

SHOW = ["rpm", "speed", "pedal_d", "throttle_cmd", "throttle", "map", "stft", "ltft", "o2_b1s1", "fuel_status", "coolant"]


def load(path: Path):
    rows = []
    for r in csv.DictReader(path.open(encoding="utf-8")):
        try:
            v = float(r["value"])
        except ValueError:
            v = r["value"]
        rows.append((datetime.fromisoformat(r["time"]).timestamp(), r["channel"], v))
    return rows


def report(path: Path, window: float):
    rows = load(path)
    marks = [(t, v) for t, c, v in rows if c == "mark"]
    print(f"\n### {path.name}: {len(rows)} readings, {len(marks)} mark(s)")
    for t0, label in marks:
        print(f"\n  MARK '{label}' at {datetime.fromtimestamp(t0):%H:%M:%S}")
        print("    " + "  ".join(f"{c:>12}" for c in ["t"] + SHOW))
        for dt in range(-int(window), int(window) + 1, 2):
            t = t0 + dt
            cells = []
            for c in SHOW:
                near = [(abs(tt - t), v) for tt, cc, v in rows if cc == c and abs(tt - t) <= 1.0]
                v = min(near)[1] if near else ""
                cells.append(f"{v:>12.2f}" if isinstance(v, float) else f"{str(v)[:12]:>12}")
            print(f"    {dt:>+12d}" + "".join(f"  {x}" for x in cells))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("path")
    ap.add_argument("--window", type=float, default=10)
    a = ap.parse_args()
    p = Path(a.path)
    for f in (sorted(p.glob("*.csv")) if p.is_dir() else [p]):
        report(f, a.window)


if __name__ == "__main__":
    main()
