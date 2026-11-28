"""SAE J1979 / ISO 15031-5 decoders for Service 01 PIDs and DTCs."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Callable


@dataclass
class PID:
    code: int
    name: str
    unit: str
    nbytes: int | None  # None = length not certain; never batched in multi-PID requests
    fn: Callable[[bytes], object]


def u16(d, i=0):
    return d[i] * 256 + d[i + 1]


def pct(d):
    return round(d[0] * 100 / 255, 1)


def temp(d):
    return d[0] - 40


def trim(d):
    return round((d[0] - 128) * 100 / 128, 1)


FUEL_SYSTEM = {0: "off", 1: "open loop (cold)", 2: "closed loop", 4: "open loop (load/decel)",
               8: "open loop (fault)", 16: "closed loop (fault)"}
OBD_STANDARD = {1: "OBD-II (CARB)", 2: "OBD (EPA)", 3: "OBD + OBD-II", 4: "OBD-I", 5: "not OBD compliant",
                6: "EOBD (Europe)", 7: "EOBD + OBD-II", 8: "EOBD + OBD", 9: "EOBD + OBD + OBD-II", 10: "JOBD (Japan)",
                11: "JOBD + OBD-II", 12: "JOBD + EOBD", 13: "JOBD + EOBD + OBD-II", 17: "EMD", 18: "EMD+",
                19: "HD OBD-C", 20: "HD OBD", 21: "WWH OBD", 23: "HD EOBD-I", 24: "HD EOBD-I N", 25: "HD EOBD-II",
                26: "HD EOBD-II N", 28: "OBDBr-1", 29: "OBDBr-2", 30: "KOBD (Korea)", 31: "IOBD I (India)",
                32: "IOBD II (India)", 33: "HD EOBD-VI"}
FUEL_TYPE = {0: "n/a", 1: "Gasoline", 2: "Methanol", 3: "Ethanol", 4: "Diesel", 5: "LPG", 6: "CNG", 7: "Propane",
             8: "Electric", 9: "Bifuel gasoline", 10: "Bifuel methanol", 11: "Bifuel ethanol", 12: "Bifuel LPG",
             13: "Bifuel CNG", 14: "Bifuel propane", 15: "Bifuel electric", 16: "Bifuel gas/electric",
             17: "Hybrid gasoline", 18: "Hybrid ethanol", 19: "Hybrid diesel", 20: "Hybrid electric",
             21: "Hybrid mixed", 22: "Hybrid regenerative", 23: "Bifuel diesel"}


def monitor_status(d):
    mil = "ON" if d[0] & 0x80 else "off"
    ign = "compression" if d[1] & 0x08 else "spark"
    return f"MIL {mil}, {d[0] & 0x7F} DTC(s), {ign} ignition"


def fuel_system(d):
    return " / ".join(FUEL_SYSTEM.get(b, f"0x{b:02X}") for b in d[:2] if b)


PIDS: dict[int, PID] = {}


def _p(code, name, unit, n, fn):
    PIDS[code] = PID(code, name, unit, n, fn)


for base in (0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0, 0xE0):
    _p(base, f"PIDs supported [{base + 1:02X}-{base + 0x20:02X}]", "bitmask", 4, lambda d: d[:4].hex().upper())

_p(0x01, "Monitor status since DTCs cleared", "", 4, monitor_status)
_p(0x02, "DTC that caused freeze frame", "", 2, lambda d: decode_dtc(d[0], d[1]))
_p(0x03, "Fuel system status", "", 2, fuel_system)
_p(0x04, "Calculated engine load", "%", 1, pct)
_p(0x05, "Engine coolant temperature", "°C", 1, temp)
_p(0x06, "Short term fuel trim bank 1", "%", 1, trim)
_p(0x07, "Long term fuel trim bank 1", "%", 1, trim)
_p(0x08, "Short term fuel trim bank 2", "%", 1, trim)
_p(0x09, "Long term fuel trim bank 2", "%", 1, trim)
_p(0x0A, "Fuel pressure (gauge)", "kPa", 1, lambda d: d[0] * 3)
_p(0x0B, "Intake manifold absolute pressure", "kPa", 1, lambda d: d[0])
_p(0x0C, "Engine RPM", "rpm", 2, lambda d: round(u16(d) / 4, 1))
_p(0x0D, "Vehicle speed", "km/h", 1, lambda d: d[0])
_p(0x0E, "Timing advance", "° BTDC", 1, lambda d: d[0] / 2 - 64)
_p(0x0F, "Intake air temperature", "°C", 1, temp)
_p(0x10, "MAF air flow rate", "g/s", 2, lambda d: u16(d) / 100)
_p(0x11, "Throttle position", "%", 1, pct)
_p(0x12, "Commanded secondary air status", "", 1, lambda d: {1: "upstream", 2: "downstream", 4: "outside/off", 8: "pump on (diag)"}.get(d[0], hex(d[0])))
_p(0x13, "O2 sensors present (2 banks)", "bitmask", 1, lambda d: f"{d[0]:08b}")
for i in range(8):
    _p(0x14 + i, f"O2 sensor {i + 1} voltage / STFT", "V", 2,
       lambda d: f"{d[0] / 200:.3f} V, STFT {'n/a' if d[1] == 0xFF else trim(d[1:])}%")
_p(0x1C, "OBD standard", "", 1, lambda d: OBD_STANDARD.get(d[0], f"0x{d[0]:02X}"))
_p(0x1D, "O2 sensors present (4 banks)", "bitmask", 1, lambda d: f"{d[0]:08b}")
_p(0x1E, "Auxiliary input status (PTO)", "", 1, lambda d: "active" if d[0] & 1 else "inactive")
_p(0x1F, "Run time since engine start", "s", 2, u16)
_p(0x21, "Distance traveled with MIL on", "km", 2, u16)
_p(0x22, "Fuel rail pressure (rel. vacuum)", "kPa", 2, lambda d: round(u16(d) * 0.079, 1))
_p(0x23, "Fuel rail gauge pressure", "kPa", 2, lambda d: u16(d) * 10)
for i in range(8):
    _p(0x24 + i, f"O2 sensor {i + 1} lambda / voltage", "λ", 4,
       lambda d: f"λ {u16(d) * 2 / 65536:.3f}, {u16(d, 2) * 8 / 65536:.3f} V")
_p(0x2C, "Commanded EGR", "%", 1, pct)
_p(0x2D, "EGR error", "%", 1, trim)
_p(0x2E, "Commanded evaporative purge", "%", 1, pct)
_p(0x2F, "Fuel tank level", "%", 1, pct)
_p(0x30, "Warm-ups since codes cleared", "", 1, lambda d: d[0])
_p(0x31, "Distance since codes cleared", "km", 2, u16)
_p(0x32, "Evap system vapor pressure", "Pa", 2, lambda d: int.from_bytes(d[:2], "big", signed=True) / 4)
_p(0x33, "Barometric pressure", "kPa", 1, lambda d: d[0])
for i in range(8):
    _p(0x34 + i, f"O2 sensor {i + 1} lambda / current", "λ", 4,
       lambda d: f"λ {u16(d) * 2 / 65536:.3f}, {u16(d, 2) / 256 - 128:.2f} mA")
_p(0x3C, "Catalyst temp bank 1 sensor 1", "°C", 2, lambda d: u16(d) / 10 - 40)
_p(0x3D, "Catalyst temp bank 2 sensor 1", "°C", 2, lambda d: u16(d) / 10 - 40)
_p(0x3E, "Catalyst temp bank 1 sensor 2", "°C", 2, lambda d: u16(d) / 10 - 40)
_p(0x3F, "Catalyst temp bank 2 sensor 2", "°C", 2, lambda d: u16(d) / 10 - 40)
_p(0x41, "Monitor status this drive cycle", "", 4, lambda d: d[:4].hex().upper())
_p(0x42, "Control module voltage", "V", 2, lambda d: u16(d) / 1000)
_p(0x43, "Absolute load value", "%", 2, lambda d: round(u16(d) * 100 / 255, 1))
_p(0x44, "Commanded air-fuel equivalence ratio", "λ", 2, lambda d: round(u16(d) * 2 / 65536, 3))
_p(0x45, "Relative throttle position", "%", 1, pct)
_p(0x46, "Ambient air temperature", "°C", 1, temp)
_p(0x47, "Absolute throttle position B", "%", 1, pct)
_p(0x48, "Absolute throttle position C", "%", 1, pct)
_p(0x49, "Accelerator pedal position D", "%", 1, pct)
_p(0x4A, "Accelerator pedal position E", "%", 1, pct)
_p(0x4B, "Accelerator pedal position F", "%", 1, pct)
_p(0x4C, "Commanded throttle actuator", "%", 1, pct)
_p(0x4D, "Time run with MIL on", "min", 2, u16)
_p(0x4E, "Time since trouble codes cleared", "min", 2, u16)
_p(0x4F, "Max values (λ, O2 V, O2 mA, MAP)", "", 4, lambda d: f"{d[0]}, {d[1]} V, {d[2]} mA, {d[3] * 10} kPa")
_p(0x50, "Max MAF air flow rate", "g/s", 4, lambda d: d[0] * 10)
_p(0x51, "Fuel type", "", 1, lambda d: FUEL_TYPE.get(d[0], f"0x{d[0]:02X}"))
_p(0x52, "Ethanol fuel %", "%", 1, pct)
_p(0x53, "Absolute evap system vapor pressure", "kPa", 2, lambda d: u16(d) / 200)
_p(0x54, "Evap system vapor pressure", "Pa", 2, lambda d: u16(d) - 32767)
_p(0x55, "Short term secondary O2 trim bank 1/3", "%", 2, trim)
_p(0x56, "Long term secondary O2 trim bank 1/3", "%", 2, trim)
_p(0x57, "Short term secondary O2 trim bank 2/4", "%", 2, trim)
_p(0x58, "Long term secondary O2 trim bank 2/4", "%", 2, trim)
_p(0x59, "Fuel rail absolute pressure", "kPa", 2, lambda d: u16(d) * 10)
_p(0x5A, "Relative accelerator pedal position", "%", 1, pct)
_p(0x5B, "Hybrid battery pack remaining life", "%", 1, pct)
_p(0x5C, "Engine oil temperature", "°C", 1, temp)
_p(0x5D, "Fuel injection timing", "°", 2, lambda d: round(u16(d) / 128 - 210, 2))
_p(0x5E, "Engine fuel rate", "L/h", 2, lambda d: u16(d) / 20)
_p(0x5F, "Emission requirements", "", 1, lambda d: f"0x{d[0]:02X}")
_p(0x61, "Driver's demand engine torque", "%", 1, lambda d: d[0] - 125)
_p(0x62, "Actual engine torque", "%", 1, lambda d: d[0] - 125)
_p(0x63, "Engine reference torque", "Nm", 2, u16)
# Longer / multi-sensor PIDs: length not batched, decoded from a single request.
_p(0x67, "Engine coolant temperature (sensors)", "°C", None, lambda d: d[1] - 40 if len(d) > 1 else None)
_p(0x68, "Intake air temperature (sensors)", "°C", None, lambda d: d[1] - 40 if len(d) > 1 else None)
_p(0x8E, "Engine friction percent torque", "%", 1, lambda d: d[0] - 125)
_p(0xA4, "Transmission actual gear", "", None, lambda d: (u16(d, 2) / 1000) if len(d) >= 4 and d[0] & 2 else d.hex().upper())
_p(0xA6, "Odometer", "km", 4, lambda d: int.from_bytes(d[:4], "big") / 10)


def is_support_pid(pid: int) -> bool:
    return pid % 0x20 == 0


def decode_pid(pid: int, data: bytes):
    p = PIDS.get(pid)
    if not p:
        return data.hex(" ").upper(), "raw"
    try:
        return p.fn(data), p.unit
    except Exception:
        return data.hex(" ").upper(), "raw"


def pid_name(pid: int) -> str:
    p = PIDS.get(pid)
    return p.name if p else f"Unknown PID 0x{pid:02X}"


def decode_dtc(b1: int, b2: int) -> str:
    return f"{'PCBU'[b1 >> 6]}{(b1 >> 4) & 3}{b1 & 0xF:X}{b2:02X}"


def mask_to_ids(base: int, mask_bytes: bytes) -> list[int]:
    mask = int.from_bytes(mask_bytes[:4], "big")
    return [base + i + 1 for i in range(32) if mask & (1 << (31 - i))]


def printable(data: bytes) -> str:
    s = data.strip(b"\x00 ").decode("ascii", "replace")
    if s and all(32 <= ord(c) < 127 for c in s):
        return s
    return data.hex(" ").upper()
