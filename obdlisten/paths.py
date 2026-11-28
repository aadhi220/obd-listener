"""Where the tools read and write user data (reports, recordings, edited layouts).

From a source checkout this is the repository folder, as before. The packaged Windows exe runs from a temporary
folder, so it uses "Documents/OBD Listener" instead. OBDL_HOME overrides both.
"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import sys
from pathlib import Path

FROZEN = getattr(sys, "frozen", False)
PACKAGE_ROOT = Path(__file__).resolve().parent.parent  # the repo, or the exe's unpacked bundle


def data_root() -> Path:
    if os.environ.get("OBDL_HOME"):
        root = Path(os.environ["OBDL_HOME"])
    elif FROZEN:
        root = Path.home() / "Documents" / "OBD Listener"
    else:
        return PACKAGE_ROOT
    root.mkdir(parents=True, exist_ok=True)
    return root


def reports_dir() -> Path:
    return data_root() / "reports"


def layouts_dir() -> Path:
    """Dashboard layouts.

    Outside a checkout the user's folder holds the bundled layouts plus their own. On every start:
    - bundled layouts (marked "builtin") are refreshed from this version, and removed when no longer bundled;
    - copies of older bundled layouts that the user never edited (known by their hash) are removed;
    - anything the user saved from the editor has no "builtin" mark and is never touched.
    """
    bundled = PACKAGE_ROOT / "obddash" / "layouts"
    if data_root() == PACKAGE_ROOT:
        return bundled
    d = data_root() / "layouts"
    d.mkdir(parents=True, exist_ok=True)
    try:
        retired = json.loads((PACKAGE_ROOT / "obddash" / "retired_layouts.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        retired = {}
    current = {f.name for f in bundled.glob("*.json")}
    for f in d.glob("*.json"):
        if f.name in current:
            continue
        raw = f.read_bytes()
        try:
            builtin = json.loads(raw).get("builtin") is True
        except (ValueError, AttributeError):
            builtin = False
        if builtin or hashlib.sha256(raw).hexdigest() in retired.get(f.stem, ()):
            f.unlink()
    for f in bundled.glob("*.json"):
        dst = d / f.name
        if dst.exists():
            try:
                if json.loads(dst.read_text(encoding="utf-8")).get("builtin") is not True:
                    continue  # the user saved their own version under this name
            except (OSError, ValueError, AttributeError):
                continue
        shutil.copyfile(f, dst)
    return d
