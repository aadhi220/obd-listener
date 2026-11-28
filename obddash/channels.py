"""Channel registry: what the dashboard can show, where each value comes from, and derived values.

A channel is the unit widgets bind to. Raw channels map to one Service 01 PID; derived channels are
computed from other channels whenever their inputs update.
"""
from __future__ import annotations

import math
from collections import deque
from dataclasses import asdict, dataclass, field

from obdlisten.decoders import decode_pid

from . import vehicle


@dataclass
class Channel:
    id: str
    name: str
    unit: str
    min: float
    max: float
    decimals: int = 0
    pid: int | None = None          # raw channel source
    inputs: list = field(default_factory=list)  # derived channel inputs
    kind: str = "number"            # number | text | bool
    note: str = ""

    def public(self):
        d = asdict(self)
        d["pid"] = f"{self.pid:02X}" if self.pid is not None else None
        return d


RAW = [
    Channel("rpm", "Engine RPM", "rpm", 0, 7000, 0, 0x0C),
    Channel("speed", "Vehicle speed", "km/h", 0, 200, 0, 0x0D),
    Channel("coolant", "Coolant temperature", "°C", 40, 120, 0, 0x05),
    Channel("iat", "Intake air temperature", "°C", 0, 90, 0, 0x0F),
    Channel("map", "Manifold pressure", "kPa", 0, 110, 0, 0x0B),
    Channel("load", "Engine load", "%", 0, 100, 0, 0x04),
    Channel("abs_load", "Absolute load", "%", 0, 120, 0, 0x43),
    Channel("throttle", "Throttle position (A)", "%", 0, 100, 1, 0x11),
    Channel("throttle_rel", "Relative throttle", "%", 0, 100, 1, 0x45),
    Channel("throttle_b", "Throttle position (B)", "%", 0, 100, 1, 0x47),
    Channel("throttle_cmd", "Commanded throttle", "%", 0, 100, 1, 0x4C),
    Channel("pedal_d", "Accelerator pedal D", "%", 0, 100, 1, 0x49),
    Channel("pedal_e", "Accelerator pedal E", "%", 0, 100, 1, 0x4A),
    Channel("timing", "Ignition timing", "°", -20, 50, 1, 0x0E),
    Channel("stft", "Short-term fuel trim", "%", -25, 25, 1, 0x06),
    Channel("ltft", "Long-term fuel trim", "%", -25, 25, 1, 0x07),
    Channel("o2_b1s1", "O2 sensor 1 (upstream)", "V", 0, 1, 3, 0x14),
    Channel("o2_b1s2", "O2 sensor 2 (downstream)", "V", 0, 1, 3, 0x15),
    Channel("voltage", "Control module voltage", "V", 10, 16, 2, 0x42),
    Channel("baro", "Barometric pressure", "kPa", 70, 110, 0, 0x33),
    Channel("purge", "EVAP purge", "%", 0, 100, 0, 0x2E),
    Channel("runtime", "Run time", "s", 0, 7200, 0, 0x1F),
    Channel("dist_mil", "Distance with MIL on", "km", 0, 1000, 0, 0x21),
    Channel("dist_clear", "Distance since codes cleared", "km", 0, 10000, 0, 0x31),
    Channel("fuel_status", "Fuel system status", "", 0, 0, 0, 0x03, kind="text"),
    Channel("monitor", "Monitor status", "", 0, 0, 0, 0x01, kind="text"),
]

DERIVED = [
    Channel("mil", "Check-engine light", "", 0, 1, 0, inputs=["monitor"], kind="bool"),
    Channel("dtc_count", "Stored DTC count", "", 0, 10, 0, inputs=["monitor"]),
    Channel("closed_loop", "Closed loop", "", 0, 1, 0, inputs=["fuel_status"], kind="bool"),
    Channel("fault_mode", "Fuel open loop (fault)", "", 0, 1, 0, inputs=["fuel_status"], kind="bool"),
    Channel("gear", "Gear (estimated)", "", 0, 5, 0, inputs=["speed", "rpm"], kind="text",
            note="speed/rpm ratio matched to your car's gear ratios (Settings, or measured from your drives)"),
    Channel("boost", "Vacuum / boost", "kPa", -100, 10, 0, inputs=["map", "baro"]),
    Channel("trim_total", "Total fuel trim", "%", -50, 50, 1, inputs=["stft", "ltft"]),
    Channel("fuel_lph", "Fuel rate (estimated)", "L/h", 0, 30, 1, inputs=["map", "rpm", "iat", "stft", "ltft"],
            note="speed-density estimate from your car's engine size and fuel (Settings)"),
    Channel("kmpl", "Economy (estimated)", "km/L", 0, 40, 1, inputs=["fuel_lph", "speed"]),
    Channel("o2_activity", "O2 switching", "per 10 s", 0, 30, 0, inputs=["o2_b1s1"],
            note="0.45 V crossings in the last 10 s"),
    Channel("mark", "Event mark", "", 0, 0, 0, kind="text",
            note="set when MARK is pressed on the head unit; replays show it"),
    Channel("dtc_clear", "Codes cleared", "", 0, 0, 0, kind="text",
            note="set when this app clears the trouble codes: the codes and the device; replays show it"),
    Channel("o2_dead", "O2 signal dead", "", 0, 1, 0, inputs=["o2_b1s1", "rpm", "coolant"], kind="bool",
            note="upstream O2 inside 0.39-0.49 V for 5 s with the engine running and warm (a cold sensor "
                 "normally sits near 0.45 V until it lights off)"),
]

CHANNELS = {c.id: c for c in RAW + DERIVED}
BY_PID = {c.pid: c for c in RAW}
FUEL_STATUS = {1: "open loop (cold)", 2: "closed loop", 4: "open loop (load/decel)", 8: "open loop (fault)",
               16: "closed loop (fault)"}


def decode(pid: int, raw: bytes):
    """Numeric value for a raw channel (text for status PIDs)."""
    if pid == 0x14 or pid == 0x15:
        return round(raw[0] / 200, 3) if raw else None
    if pid == 0x03:
        return FUEL_STATUS.get(raw[0], f"0x{raw[0]:02X}") if raw else None
    if pid == 0x01:
        return raw.hex() if len(raw) >= 4 else None
    v, _unit = decode_pid(pid, raw)
    return v if isinstance(v, (int, float)) else None


class Derived:
    """Keeps the little bit of history derived channels need."""

    def __init__(self):
        self.o2_hist: deque = deque()
        self.o2_window_since = None

    def compute(self, vals: dict, changed: set, now: float) -> dict:
        out = {}
        g = lambda k: vals.get(k, (None, 0))[0]
        if "monitor" in changed and g("monitor"):
            b = bytes.fromhex(g("monitor"))
            out["mil"] = bool(b[0] & 0x80)
            out["dtc_count"] = b[0] & 0x7F
        if "fuel_status" in changed and g("fuel_status"):
            fs = g("fuel_status")
            out["closed_loop"] = fs.startswith("closed")
            out["fault_mode"] = "fault" in fs
        car = vehicle.CURRENT
        if changed & {"speed", "rpm"} and g("rpm") is not None and g("speed") is not None and car.gears:
            rpm, spd = g("rpm"), g("speed")
            if rpm < 400:
                out["gear"] = "-"
            elif spd < 3:
                out["gear"] = "N"
            else:
                r = spd / rpm * 1000
                gears = car.gears
                best = min(range(len(gears)), key=lambda i: abs(gears[i] - r))
                out["gear"] = str(best + 1) if abs(gears[best] - r) < gears[best] * 0.12 else "N"
        if changed & {"map", "baro"} and g("map") is not None:
            out["boost"] = round(g("map") - (g("baro") or 99), 1)
        if changed & {"stft", "ltft"} and g("stft") is not None and g("ltft") is not None:
            out["trim_total"] = round(g("stft") + g("ltft"), 1)
        if changed & {"map", "rpm"} and g("map") is not None and g("rpm") is not None and car.displacement_l:
            t_k = (g("iat") if g("iat") is not None else 40) + 273.15
            air_gs = g("map") * 1000 * car.displacement_l * 1e-3 * car.ve * (g("rpm") / 120) / (287 * t_k) * 1000
            trim = 1 + ((g("stft") or 0) + (g("ltft") or 0)) / 100
            fuel_gs = air_gs / car.afr * trim if g("rpm") > 300 else 0.0
            out["fuel_lph"] = round(fuel_gs * 3600 / car.fuel_density, 2)
        lph = out.get("fuel_lph", g("fuel_lph"))
        if (changed & {"speed"} or "fuel_lph" in out) and lph is not None and g("speed") is not None:
            out["kmpl"] = round(min(g("speed") / lph, 40.0), 1) if lph > 0.2 and g("speed") > 3 else 0.0
        if "o2_b1s1" in changed and g("o2_b1s1") is not None:
            v = g("o2_b1s1")
            self.o2_hist.append((now, v))
            while self.o2_hist and self.o2_hist[0][0] < now - 10:
                self.o2_hist.popleft()
            xs = [x for _, x in self.o2_hist]
            out["o2_activity"] = sum(1 for a, b in zip(xs, xs[1:]) if (a - 0.45) * (b - 0.45) < 0)
            running = (g("rpm") or 0) > 400
            warm = (g("coolant") or 0) >= 70
            if 0.39 <= v <= 0.49 and running and warm:
                self.o2_window_since = self.o2_window_since or now
            else:
                self.o2_window_since = None
            out["o2_dead"] = bool(self.o2_window_since and now - self.o2_window_since >= 5)
        return out


def raw_inputs(channel_ids) -> set[int]:
    """All PIDs needed (recursively) to produce the given channels."""
    pids, todo, seen = set(), list(channel_ids), set()
    while todo:
        cid = todo.pop()
        if cid in seen or cid not in CHANNELS:
            continue
        seen.add(cid)
        c = CHANNELS[cid]
        if c.pid is not None:
            pids.add(c.pid)
        todo.extend(c.inputs)
    return pids
