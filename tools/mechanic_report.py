"""Builds a self-contained HTML report for a mechanic from recorded drives (charts drawn in the page, no network).

    python tools/mechanic_report.py --drives "<Documents>/OBD Listener/reports/headunit" --out report.html

The vehicle name comes from --vehicle, or from the car name saved in Settings (settings.json in the data folder).
The report holds your car's own data, so keep it out of git (reports/ is ignored).
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
from obddash.analysis import health  # noqa: E402


def saved_name(data_root: Path) -> str:
    try:
        v = json.loads((data_root / "settings.json").read_text(encoding="utf-8")).get("vehicle") or {}
        return str(v.get("name") or "").strip()
    except (OSError, ValueError, AttributeError):
        return ""


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--drives", type=Path, required=True, help="folder with drive-*.csv recordings")
    ap.add_argument("--data", type=Path, help="data folder (default: two levels above --drives)")
    ap.add_argument("--vehicle", default=None, help="vehicle name shown in the report")
    ap.add_argument("--out", type=Path, default=ROOT / "reports" / "mechanic-report.html")
    a = ap.parse_args(argv)
    data_root = a.data or a.drives.resolve().parent.parent
    files = sorted(a.drives.glob("drive-*.csv"))
    if not files:
        ap.error(f"no drive-*.csv files in {a.drives}")
    history = sorted((data_root / "carscanner-export").glob("*.csv"))
    data = health(files, history)
    data["vehicle"] = (a.vehicle if a.vehicle is not None else saved_name(data_root)) or None
    tpl = Path(__file__).with_name("mechanic_report.html").read_text(encoding="utf-8")
    a.out.parent.mkdir(parents=True, exist_ok=True)
    a.out.write_text(tpl.replace("/*__DATA__*/null", json.dumps(data, separators=(",", ":"))), encoding="utf-8")
    print(f"wrote {a.out} ({a.out.stat().st_size // 1024} KB)")


if __name__ == "__main__":
    main()
