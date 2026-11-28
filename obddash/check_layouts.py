"""Sanity-check layout files: widgets inside the canvas, no overlaps, known types and channels.

    python -m obddash.check_layouts
"""
import json
from pathlib import Path

from .channels import CHANNELS

TYPES = {"dial", "bar", "number", "chart", "lamp", "text", "dtc"}


def main():
    ok = True
    for f in sorted(Path(__file__).with_name("layouts").glob("*.json")):
        L = json.loads(f.read_text(encoding="utf-8"))
        W, H = L["canvas"]["w"], L["canvas"]["h"]
        problems = []
        for p in L["pages"]:
            ws = p["widgets"]
            for w in ws:
                if w["x"] < 0 or w["y"] < 0 or w["x"] + w["w"] > W or w["y"] + w["h"] > H:
                    problems.append(f"{p['name']}/{w['id']} outside canvas")
                if w["type"] not in TYPES:
                    problems.append(f"{p['name']}/{w['id']} unknown type {w['type']}")
                chans = [c.strip() for c in str(w.get("channels", "")).split(",") if c.strip()] if w["type"] == "chart" \
                    else ([w["channel"]] if w.get("channel") else [])
                problems += [f"{p['name']}/{w['id']} unknown channel {c}" for c in chans if c not in CHANNELS]
            for i, a in enumerate(ws):
                for b in ws[i + 1:]:
                    if a["x"] < b["x"] + b["w"] and b["x"] < a["x"] + a["w"] and a["y"] < b["y"] + b["h"] and b["y"] < a["y"] + a["h"]:
                        problems.append(f"{p['name']}: {a['id']} overlaps {b['id']}")
        n = sum(len(p["widgets"]) for p in L["pages"])
        print(f"{f.stem:22} {W}x{H}  {len(L['pages'])} page(s), {n} widgets  " + ("OK" if not problems else "; ".join(problems)))
        ok &= not problems
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
