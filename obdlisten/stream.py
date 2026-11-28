"""Live stream: poll supported Service 01 PIDs as fast as the adapter allows."""
from __future__ import annotations

import csv
import os
import time
from datetime import datetime

from .decoders import PIDS, decode_pid, is_support_pid, pid_name
from .elm import ELM327


def plan_batches(elm: ELM327, pids: list[int]) -> list[list[int]]:
    """CAN allows up to 6 PIDs per request; only batch PIDs whose reply length we know."""
    if not elm.is_can:
        return [[p] for p in pids]
    test = elm.read_pids([0x0C, 0x0D]) if {0x0C, 0x0D} <= set(pids) else {}
    if test and len(test) < 2:
        return [[p] for p in pids]  # adapter/ECU can't do multi-PID
    fixed = [p for p in pids if PIDS.get(p) and PIDS[p].nbytes]
    loose = [p for p in pids if p not in fixed]
    return [fixed[i:i + 6] for i in range(0, len(fixed), 6)] + [[p] for p in loose]


def run(elm: ELM327, pids: list[int] | None, csv_path: str | None, duration: float | None, quiet: bool = False):
    os.system("")  # enable ANSI escapes on Windows consoles
    print("Connecting to the car...")
    ok, lines = elm.connect_vehicle()
    if not ok:
        print("No reply from the car:", " | ".join(lines))
        return
    sup = elm.supported(0x01)
    all_pids = sorted({p for v in sup.values() for p in v if not is_support_pid(p)})
    pids = [p for p in (pids or all_pids) if p in all_pids] or all_pids
    batches = plan_batches(elm, pids)
    print(f"Protocol {elm.protocol_name}; streaming {len(pids)} PIDs in {len(batches)} requests per cycle")

    latest: dict[tuple, tuple] = {}   # (ecu, pid) -> (value, unit, timestamp)
    counts: dict[tuple, int] = {}
    writer = fh = None
    cols: list[tuple] = []
    if csv_path:
        fh = open(csv_path, "w", newline="", encoding="utf-8")
        writer = csv.writer(fh)
    start = time.monotonic()
    cycles = 0
    last_draw = 0.0
    try:
        while duration is None or time.monotonic() - start < duration:
            for b in batches:
                vals = elm.read_pids(b, timeout=1.5)
                now = time.monotonic()
                for pid, per_ecu in vals.items():
                    for ecu, raw in per_ecu.items():
                        v, unit = decode_pid(pid, raw)
                        latest[(ecu, pid)] = (v, unit, now)
                        counts[(ecu, pid)] = counts.get((ecu, pid), 0) + 1
            cycles += 1
            if writer:
                if not cols and latest:
                    cols = sorted(latest)
                    writer.writerow(["time"] + [f"{e}:{p:02X} {pid_name(p)} ({PIDS[p].unit if p in PIDS else ''})"
                                                for e, p in cols])
                writer.writerow([datetime.now().isoformat(timespec="milliseconds")] +
                                [latest.get(k, ("",))[0] for k in cols])
            if not quiet and time.monotonic() - last_draw > 0.25:
                last_draw = time.monotonic()
                draw(latest, counts, cycles, time.monotonic() - start, elm)
    except KeyboardInterrupt:
        pass
    finally:
        if fh:
            fh.close()
    el = time.monotonic() - start
    print(f"\nStopped after {cycles} cycles in {el:.1f} s ({cycles / el:.2f} full cycles/s)."
          + (f" CSV saved to {csv_path}" if csv_path else ""))


def draw(latest, counts, cycles, elapsed, elm):
    out = ["\x1b[H\x1b[J",
           f"OBD live  |  {elm.protocol_name}  |  {elapsed:6.1f} s  |  {cycles / max(elapsed, 1e-6):.2f} cycles/s"
           "  |  Ctrl+C to stop", ""]
    out.append(f"{'ECU':<4} {'PID':<4} {'Name':<40} {'Value':>24} {'Unit':<8} {'Hz':>5}")
    for (ecu, pid), (v, unit, _ts) in sorted(latest.items()):
        hz = counts[(ecu, pid)] / max(elapsed, 1e-6)
        out.append(f"{ecu:<4} {pid:02X}   {pid_name(pid)[:40]:<40} {str(v)[:24]:>24} {unit[:8]:<8} {hz:5.1f}")
    print("\n".join(out), flush=True)
