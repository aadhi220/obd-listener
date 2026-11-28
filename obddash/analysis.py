"""Drive summaries and the car-health report, computed from recordings.

Used by the dashboard's Drives and Health pages and by tools/mechanic_report.py. Summaries are cached per file
(keyed on size and modification time) in <data>/cache/drives.json, so the Drives page stays quick.
"""
from __future__ import annotations

import json
import statistics as st
import threading
from collections import defaultdict
from datetime import datetime
from pathlib import Path

from .sources import load_recording_abs

# Values outside these ranges are transmission glitches in older recordings (the apps now discard those replies).
PLAUS = {"stft": (-40, 40), "ltft": (-40, 40), "voltage": (8, 16), "speed": (0, 160), "rpm": (0, 7000),
         "map": (10, 105), "coolant": (-20, 120), "o2_b1s1": (0, 1.3), "timing": (-30, 60), "throttle": (0, 100)}
DEAD_SWING = 0.08  # an upstream O2 sensor that moves less than this in 10 s is not switching
CACHE_VERSION = 5


def load(path: Path):
    """(start, duration, {channel: [(t, value)]}) with implausible samples dropped."""
    t0, ev = load_recording_abs(path)
    s = defaultdict(list)
    for t, c, v in ev:
        if isinstance(v, float) and c in PLAUS and not PLAUS[c][0] <= v <= PLAUS[c][1]:
            continue
        s[c].append((t, v))
    return t0, (ev[-1][0] if ev else 0.0), s


def at(s, c, t):
    """Last value of channel c at or before t."""
    arr = s.get(c, [])
    lo, hi = 0, len(arr)
    while lo < hi:
        m = (lo + hi) // 2
        if arr[m][0] <= t:
            lo = m + 1
        else:
            hi = m
    return arr[lo - 1][1] if lo else None


def fuel_key(v) -> str:
    v = str(v or "")
    if "fault" in v:
        return "fault"
    if v.startswith("closed"):
        return "closed"
    if "load" in v or "decel" in v:
        return "loaddecel"
    if "cold" in v:
        return "cold"
    return "other"


def window(s, a, b, chans):
    """Samples of each channel in [a, b] seconds, times relative to a."""
    return {c: [[round(t - a, 2), round(v, 3) if isinstance(v, float) else v] for t, v in s.get(c, []) if a <= t <= b]
            for c in chans}


def fuel_spans(s, a, b):
    """[[start, end, kind]] of the fuel-system state between a and b, times relative to a."""
    out, cur, start = [], None, a
    for t, v in s.get("fuel_status", []):
        if t < a:
            cur = fuel_key(v)
            continue
        if t > b:
            break
        k = fuel_key(v)
        if k != cur:
            if cur is not None:
                out.append([round(start - a, 1), round(t - a, 1), cur])
            cur, start = k, t
    if cur is not None:
        out.append([round(start - a, 1), round(b - a, 1), cur])
    return out


def o2_windows(s, dur):
    """(start, swing, speed) for each 10 s window with the engine running and warm."""
    o2 = s.get("o2_b1s1", [])
    out, w, i = [], 0.0, 0
    while w + 10 <= dur and o2:
        while i < len(o2) and o2[i][0] < w:
            i += 1
        j, vals = i, []
        while j < len(o2) and o2[j][0] < w + 10:
            vals.append(o2[j][1])
            j += 1
        rpm, cool = at(s, "rpm", w + 5), at(s, "coolant", w + 5)
        if len(vals) >= 3 and rpm and rpm > 450 and cool and cool >= 75:
            out.append((w, max(vals) - min(vals), at(s, "speed", w + 5) or 0))
        w += 10
    return out


CLEAR_AFTER_STOP = 120.0  # a stop this long before a code clear is the engine switched off to clear codes


def stalls(s, dur):
    """Times where the engine went from running to 0 rpm while the recording carried on (ignition still on).
    An engine switched off to clear trouble codes looks the same, so a stop followed by a clear within two minutes
    is not counted."""
    clears = [c["t"] for c in code_clears(s)]
    rpm, out = s.get("rpm", []), []
    for x, y in zip(rpm, rpm[1:]):
        if x[1] > 350 and y[1] < 50 and dur - y[0] > 4 and y[0] - x[0] < 5:
            if not any(0 <= c - y[0] <= CLEAR_AFTER_STOP for c in clears):
                out.append(y[0])
    return out


def monitor_state(v):
    """(check-engine light on, stored-code count) from a monitor status reading (PID 01, hex text)."""
    if not isinstance(v, str) or len(v) < 8 or not all(ch in "0123456789abcdefABCDEF" for ch in v[:8]):
        return None
    a = int(v[:2], 16)
    return bool(a & 0x80), a & 0x7F


def code_clears(s):
    """Trouble-code clears in a recording, from any tool: rows this app writes when it clears codes ("dtc_clear"),
    otherwise the car's monitor status: the stored-code count drops from at least one to zero with the check-engine
    light off, and the next reading agrees. The same clear seen both ways is reported once, with the app's details."""
    out = []
    for t, v in s.get("dtc_clear", []):
        fields = dict(p.split("=", 1) for p in str(v).split(";") if "=" in p)
        out.append({"t": t, "codes": fields.get("codes", "").split(), "pending": fields.get("pending", "").split(),
                    "count_before": None, "by": fields.get("by", "").strip() or "this app"})
    states = [(t, st) for t, v in s.get("monitor", []) if (st := monitor_state(v))]
    last = None
    for i, (t, st) in enumerate(states):
        confirmed = i + 1 < len(states) and states[i + 1][1] == st
        if last is not None and last[1] > 0 and st[1] == 0 and not st[0] and confirmed \
                and not any(abs(c["t"] - t) <= CLEAR_AFTER_STOP for c in out):
            out.append({"t": t, "codes": [], "pending": [], "count_before": last[1], "by": None})
        if confirmed or last is None:
            last = st
    return sorted(out, key=lambda c: c["t"])


def first_last_state(s):
    sts = [st for _, v in s.get("monitor", []) if (st := monitor_state(v))]
    return (sts[0], sts[-1]) if sts else (None, None)


def clear_json(c, t0):
    wall = has_wall_clock(t0)
    return {"t": round(c["t"], 1), "when": datetime.fromtimestamp(t0 + c["t"]).strftime("%d %b %Y %H:%M:%S") if wall else None,
            "at": t0 + c["t"] if wall else None, "codes": c["codes"], "pending": c["pending"],
            "count_before": c["count_before"], "by": c["by"]}


def has_wall_clock(t0: float) -> bool:
    return t0 > 1e9  # Car Scanner exports only carry seconds from the start


# --------------------------------------------------------------------------------------------- per drive
def summarize(path: Path) -> dict:
    t0, dur, s = load(path)
    fs = s.get("fuel_status", [])
    share = defaultdict(float)
    for x, y in zip(fs, fs[1:]):
        share[fuel_key(x[1])] += y[0] - x[0]
    tot = sum(share.values())
    spd = s.get("speed", [])
    km = sum((y[0] - x[0]) * x[1] / 3600 for x, y in zip(spd, spd[1:]) if y[0] - x[0] < 10)
    ws = o2_windows(s, dur)
    mons = [v for _, v in s.get("monitor", []) if isinstance(v, str) and len(v) >= 2]
    mil = any(int(v[:2], 16) & 0x80 for v in mons if all(ch in "0123456789abcdefABCDEF" for ch in v[:2]))
    cool = [v for _, v in s.get("coolant", []) if isinstance(v, (int, float))]
    rpm = [v for _, v in s.get("rpm", []) if isinstance(v, (int, float))]
    return {
        "start": t0 if has_wall_clock(t0) else None,
        "dur": round(dur, 1),
        "km": round(km, 2),
        "max_speed": round(max((v for _, v in spd), default=0)),
        "max_rpm": round(max(rpm, default=0)),
        "coolant_max": round(max(cool)) if cool else None,
        "fault": round(100 * share["fault"] / tot) if tot else None,
        "closed": round(100 * share["closed"] / tot) if tot else None,
        "o2_dead": round(100 * sum(1 for w in ws if w[1] < DEAD_SWING) / len(ws)) if ws else None,
        "warm_min": round(len(ws) * 10 / 60, 1),
        "mil": mil,
        "marks": len(s.get("mark", [])),
        "stalls": len(stalls(s, dur)),
        "clears": [clear_json(c, t0) for c in code_clears(s)],
        "channels": sorted(c for c in s if c not in ("mark", "dtc_clear")),
    }


def overview(path: Path, buckets: int = 400) -> dict:
    """Detail for one drive: bucketed speed, rpm and O2, the fuel-state strip, marks and stalls."""
    t0, dur, s = load(path)
    span = max(dur, 1e-6)
    series = {c: [None] * buckets for c in ("speed", "rpm", "o2_b1s1", "coolant", "stft")}
    lo = {c: [None] * buckets for c in ("o2_b1s1",)}
    for c in series:
        for t, v in s.get(c, []):
            if not isinstance(v, (int, float)):
                continue
            k = min(buckets - 1, int(t / span * buckets))
            cur = series[c][k]
            series[c][k] = v if cur is None else max(cur, v)
            if c in lo:
                cur = lo[c][k]
                lo[c][k] = v if cur is None else min(cur, v)
    # slowly sampled channels leave empty buckets: carry values across gaps under 15 s so they draw as lines
    fill = max(1, int(15.0 / span * buckets))
    for vals in [*series.values(), *lo.values()]:
        last, gap = None, 0
        for k, v in enumerate(vals):
            if v is None:
                gap += 1
                if last is not None and gap <= fill:
                    vals[k] = last
            else:
                last, gap = v, 0
    return {"t0": t0, "wall": has_wall_clock(t0), "dur": round(dur, 1), "buckets": buckets, "series": series,
            "o2_low": lo["o2_b1s1"], "fuel": fuel_spans(s, 0, dur),
            "marks": [round(t, 1) for t, _ in s.get("mark", [])], "stalls": [round(t, 1) for t in stalls(s, dur)],
            "clears": [clear_json(c, t0) for c in code_clears(s)]}


class DriveIndex:
    """Summaries of every recording, cached on disk and refreshed when a file changes."""

    def __init__(self, cache_file: Path):
        self.file = cache_file
        self.lock = threading.Lock()
        try:
            data = json.loads(cache_file.read_text(encoding="utf-8"))
            self.cache = data["drives"] if data.get("version") == CACHE_VERSION else {}
        except (OSError, ValueError, KeyError):
            self.cache = {}

    def summaries(self, files: list[tuple[str, Path]]) -> list[dict]:
        out, changed = [], False
        with self.lock:
            for name, p in files:
                try:
                    stt = p.stat()
                except OSError:
                    continue
                key = f"{stt.st_size}:{int(stt.st_mtime)}"
                hit = self.cache.get(name)
                if not hit or hit.get("key") != key:
                    try:
                        hit = {"key": key, **summarize(p)}
                    except Exception as e:  # unreadable or empty file: list it, flagged
                        hit = {"key": key, "error": str(e)[:120]}
                    self.cache[name] = hit
                    changed = True
                out.append({"name": name, "size": stt.st_size, "mtime": stt.st_mtime,
                            **{k: v for k, v in hit.items() if k != "key"}})
            gone = set(self.cache) - {n for n, _ in files}
            for n in gone:
                del self.cache[n]
            if changed or gone:
                try:
                    self.file.parent.mkdir(parents=True, exist_ok=True)
                    self.file.write_text(json.dumps({"version": CACHE_VERSION, "drives": self.cache}), encoding="utf-8")
                except OSError:
                    pass
        return out


# --------------------------------------------------------------------------------------------- health report
def health(files: list[Path], history: list[Path] | None = None) -> dict:
    """Everything the Health page and the mechanic report show.

    files: drives with real timestamps (head-unit, dashboard recordings). history: extra logs (for example Car
    Scanner exports) that only count towards the O2-health-by-day trend.
    """
    files = sorted(files, key=lambda p: p.name)
    by_day = defaultdict(lambda: [0, 0])
    loaded = []
    for p in list(history or []) + files:
        try:
            t0, dur, s = load(p)
        except Exception:
            continue
        if p in files:
            loaded.append((p, t0, dur, s))
        ws = o2_windows(s, dur)
        if ws:
            day = datetime.fromtimestamp(t0).strftime("%Y-%m-%d") if has_wall_clock(t0) else \
                datetime.fromtimestamp(p.stat().st_mtime).strftime("%Y-%m-%d")
            by_day[day][0] += sum(1 for w in ws if w[1] < DEAD_SWING)
            by_day[day][1] += len(ws)
    trend = [{"day": d, "dead": round(100 * x / n, 1), "minutes": round(n * 10 / 60, 1)}
             for d, (x, n) in sorted(by_day.items()) if n >= 12]  # at least 2 warm minutes

    drives, idle, dips, stall_list, mil = [], defaultdict(list), [], [], False
    o2_all, closed_stft, ltft = [], [], []
    best_o2, first_stall = None, None
    clears_all, prev_state = [], None  # prev_state: monitor state the previous recording ended with
    for p, t0, dur, s in loaded:
        wall = has_wall_clock(t0)
        when = (lambda t: datetime.fromtimestamp(t0 + t)) if wall else None
        if wall:
            first_st, last_st = first_last_state(s)
            if prev_state and first_st and prev_state[1] > 0 and first_st[1] == 0 and not first_st[0]:
                clears_all.append({**clear_json({"t": 0.0, "codes": [], "pending": [], "count_before": prev_state[1],
                                                  "by": None}, t0), "name": p.name, "between": True})
            for c in code_clears(s):
                clears_all.append({**clear_json(c, t0), "name": p.name, "between": False})
            prev_state = last_st or prev_state
        fs = s.get("fuel_status", [])
        share = defaultdict(float)
        for x, y in zip(fs, fs[1:]):
            share[fuel_key(x[1])] += y[0] - x[0]
        tot = sum(share.values()) or 1
        ws = o2_windows(s, dur)
        o2_all += ws
        spd = s.get("speed", [])
        km = sum((y[0] - x[0]) * x[1] / 3600 for x, y in zip(spd, spd[1:]) if y[0] - x[0] < 10)
        mons = [v for _, v in s.get("monitor", []) if isinstance(v, str) and len(v) >= 2]
        mil_here = any(int(v[:2], 16) & 0x80 for v in mons if all(ch in "0123456789abcdefABCDEF" for ch in v[:2]))
        mil = mil or mil_here
        if dur >= 120:
            drives.append({"name": p.name, "start": when(0).strftime("%d %b %H:%M") if wall else p.stem,
                           "min": round(dur / 60, 1), "km": round(km, 1), "fault": round(100 * share["fault"] / tot),
                           "closed": round(100 * share["closed"] / tot),
                           "dead": round(100 * sum(1 for w in ws if w[1] < DEAD_SWING) / len(ws)) if ws else None,
                           "mil": mil_here})
            # feature the drive that shows the problem best: both working and fault stretches, then most fault
            score = share["fault"] / tot + (2 if share["fault"] > 30 and share["closed"] > 30 else 0)
            if ws and dur >= 300 and (best_o2 is None or score > best_o2[0]):
                best_o2 = (score, p, t0, dur, s)
        for t, r in s.get("rpm", []):
            sp, ped, cool = at(s, "speed", t), at(s, "pedal_d", t), at(s, "coolant", t)
            if sp is None or sp > 0 or (ped is not None and ped > 16) or r < 300 or not cool or cool < 75:
                continue
            k = fuel_key(at(s, "fuel_status", t))
            if k in ("fault", "closed"):
                idle[k].append((r, at(s, "map", t), at(s, "timing", t)))
            if r < 560 and wall:
                dips.append({"when": when(t).strftime("%d %b %H:%M:%S"), "rpm": round(r), "fuel": k, "coolant": cool})
        for t in stalls(s, dur):
            prev = max((x for x in s.get("rpm", []) if x[0] < t), default=(t, 0), key=lambda x: x[0])
            stall_list.append({"name": p.name, "at": round(t, 1),
                               "when": when(t).strftime("%d %b %H:%M:%S") if wall else f"{p.stem} +{t:.0f}s",
                               "coolant": at(s, "coolant", t), "speed": at(s, "speed", t),
                               "fuel": fuel_key(at(s, "fuel_status", prev[0]))})
            if wall and (first_stall is None or (at(s, "coolant", t) or 0) >= 75 > (first_stall[4] or 0)):
                first_stall = (p, t0, s, t, at(s, "coolant", t))
        for t, v in s.get("stft", []):
            if fuel_key(at(s, "fuel_status", t)) == "closed":
                closed_stft.append(v)
        ltft += [v for _, v in s.get("ltft", []) if isinstance(v, (int, float))]

    def idle_stats(k):
        rows = idle.get(k, [])
        if not rows:
            return None
        r = [x[0] for x in rows]
        maps = [x[1] for x in rows if x[1] is not None]
        tim = [x[2] for x in rows if x[2] is not None]
        return {"n": len(rows), "rpm": round(st.mean(r)), "sd": round(st.pstdev(r)), "min": round(min(r)),
                "map": round(st.mean(maps), 1) if maps else None, "timing": round(st.mean(tim), 1) if tim else None}

    def share_by(sel):
        xs = [w for w in o2_all if sel(w)]
        return round(100 * sum(1 for w in xs if w[1] < DEAD_SWING) / len(xs)) if xs else None

    o2drive = dip = stall = None
    if best_o2:
        _, p, t0, dur, s = best_o2
        o2drive = {"name": p.name, "start": datetime.fromtimestamp(t0).strftime("%d %b %Y %H:%M:%S")
                   if has_wall_clock(t0) else p.stem, "dur": round(dur),
                   "series": window(s, 0, dur, ["o2_b1s1", "speed"]), "fuel": fuel_spans(s, 0, dur)}
    # the latest moment the sensor dropped out: a switching 10 s window followed by a flat one
    for p, t0, dur, s in ([(best_o2[1], best_o2[2], best_o2[3], best_o2[4])] if best_o2 else []) + loaded[::-1]:
        ws = o2_windows(s, dur)
        drop = next((y[0] for x, y in zip(ws, ws[1:]) if y[0] - x[0] <= 10 and x[1] >= 0.2 and y[1] < DEAD_SWING), None)
        if drop is not None:
            a = max(0.0, drop - 30)
            dip = {"name": p.name, "start": datetime.fromtimestamp(t0 + a).strftime("%d %b %H:%M:%S") if has_wall_clock(t0)
                   else f"{p.stem} +{a:.0f}s",
                   "series": window(s, a, a + 60, ["o2_b1s1", "stft"]), "fuel": fuel_spans(s, a, a + 60)}
            break
    if first_stall:
        p, t0, s, t, _ = first_stall
        stall = {"name": p.name, "at": datetime.fromtimestamp(t0 + t).strftime("%d %b %Y %H:%M:%S"), "pre": 60,
                 "series": window(s, t - 60, t + 8, ["rpm", "map", "timing", "speed", "o2_b1s1"]),
                 "fuel": fuel_spans(s, t - 60, t + 8)}

    srt = sorted(closed_stft)
    return {
        "generated": datetime.now().strftime("%d %b %Y %H:%M"),
        "period": {"first": files[0].stem.removeprefix("drive-") if files else None,
                   "last": files[-1].stem.removeprefix("drive-") if files else None},
        "health": trend, "drives": drives, "mil": mil,
        "idle": {"fault": idle_stats("fault"), "closed": idle_stats("closed")}, "dips": dips, "stalls": stall_list, "clears": clears_all,
        "by": {"idle": share_by(lambda w: w[2] < 2), "slow": share_by(lambda w: 2 <= w[2] < 30),
               "mid": share_by(lambda w: 30 <= w[2] < 60), "fast": share_by(lambda w: w[2] >= 60)},
        "stft": {"mean": round(st.mean(srt), 1), "p5": round(srt[len(srt) // 20], 1),
                 "p95": round(srt[-max(1, len(srt) // 20)], 1), "n": len(srt)} if srt else None,
        "ltft": {"min": min(ltft), "max": max((v for v in ltft if v < 20), default=max(ltft))} if ltft else None,
        "o2drive": o2drive, "dip": dip, "stall": stall,
    }
