"""The car's own numbers (gear ratios, engine size, fuel) from <data>/settings.json "vehicle".

Nothing car-specific is built in; until these are set, the gear and fuel-estimate channels stay empty.
Same rules as crates/obdl-core/src/vehicle.rs.
"""
from __future__ import annotations

import json

FUELS = {"petrol": ("Petrol (E0)", 14.7, 745.0), "e10": ("Petrol with 10 % ethanol (E10)", 14.1, 750.0),
         "e20": ("Petrol with 20 % ethanol (E20)", 13.8, 755.0)}


class Vehicle:
    def __init__(self, name="", gears=(), displacement_l=None, ve=0.85, fuel="petrol"):
        self.name, self.gears, self.displacement_l, self.ve, self.fuel = name, list(gears), displacement_l, ve, fuel

    @property
    def afr(self):
        return FUELS.get(self.fuel, FUELS["petrol"])[1]

    @property
    def fuel_density(self):
        return FUELS.get(self.fuel, FUELS["petrol"])[2]

    @classmethod
    def from_json(cls, j):
        j = j if isinstance(j, dict) else {}
        gears = sorted(g for g in (j.get("gears") or []) if isinstance(g, (int, float)) and 0.5 < g < 100)[:8]
        disp = j.get("displacement_l")
        disp = disp if isinstance(disp, (int, float)) and 0.3 <= disp <= 8 else None
        ve = j.get("ve")
        ve = ve if isinstance(ve, (int, float)) and 0.5 <= ve <= 1.1 else 0.85
        fuel = j.get("fuel") if j.get("fuel") in FUELS else "petrol"
        return cls(str(j.get("name") or "").strip()[:80], gears, disp, ve, fuel)


CURRENT = Vehicle()


def load(settings_path) -> Vehicle:
    """Set CURRENT from the settings file (missing or unreadable: nothing set)."""
    global CURRENT
    try:
        CURRENT = Vehicle.from_json(json.loads(settings_path.read_text(encoding="utf-8")).get("vehicle"))
    except (OSError, ValueError, AttributeError):
        CURRENT = Vehicle()
    return CURRENT
