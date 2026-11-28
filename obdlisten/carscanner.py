"""Reader for Car Scanner (mobile app) CSV exports.

Format: "SECONDS";"PID";"VALUE";"UNITS"[;"LATITUDE";"LONGTITUDE"], long format, SECONDS = seconds since
local midnight of the file's start date (taken from the file name 'YYYY-MM-DD HH-MM-SS.csv').
GPS columns are ignored.
"""
from __future__ import annotations

import csv
import sys
from collections import defaultdict
from datetime import datetime, timedelta
from pathlib import Path


def load(path: Path) -> dict[str, list[tuple[float, object]]]:
    """Return {pid name: [(unix time, value)]}; numeric values as float, others as str."""
    day = datetime.strptime(path.stem[:10], "%Y-%m-%d")
    out: dict[str, list] = defaultdict(list)
    last = None
    offset = 0.0
    with open(path, encoding="utf-8", errors="replace") as f:
        for r in csv.reader(f, delimiter=";"):
            if len(r) < 3 or r[0] == "SECONDS":
                continue
            try:
                sec = float(r[0])
            except ValueError:
                continue
            if last is not None and sec + offset < last - 3600:
                offset += 86400  # crossed midnight
            last = sec + offset
            t = (day + timedelta(seconds=sec + offset)).timestamp()
            v = r[2]
            try:
                v = float(v)
            except ValueError:
                pass
            out[r[1]].append((t, v))
    return dict(out)


def inventory(folder: Path):
    for f in sorted(folder.glob("*.csv")):
        d = load(f)
        if not d:
            print(f"{f.name}: empty")
            continue
        ts = [t for s in d.values() for t, _ in s]
        dur = (max(ts) - min(ts)) / 60
        print(f"\n{f.name}: {dur:.1f} min, {sum(len(s) for s in d.values())} readings, {len(d)} PIDs")
        for name, s in sorted(d.items(), key=lambda kv: -len(kv[1])):
            rate = len(s) / max(dur * 60, 1)
            nums = [v for _, v in s if isinstance(v, float)]
            rng = f"{min(nums):g}..{max(nums):g}" if nums else repr(s[0][1])[:40]
            print(f"   {len(s):6d} ({rate:4.1f}/s)  {name[:60]:<60} {rng}")


if __name__ == "__main__":
    inventory(Path(sys.argv[1]))
