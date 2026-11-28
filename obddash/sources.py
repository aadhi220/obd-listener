"""Data sources for the dashboard and the hub they publish into.

- LiveSource: an adapter over BLE, serial or Wi-Fi (TCP), via obdlisten.
  A priority scheduler polls each PID at the highest rate any open widget asked for, packing up to six
  PIDs into one request (CAN), so ~6.5 requests/s on the BLE clone become ~30-40 values/s.
- ReplaySource: plays back a recorded CSV (obdlisten dashboard logs, `stream --csv` logs, Car Scanner exports).
"""
from __future__ import annotations

import csv
import queue
import threading
import time
from datetime import datetime
from pathlib import Path

from obdlisten.decoders import PIDS
from obdlisten.elm import ELM327

from .channels import BY_PID, CHANNELS, Derived, decode, raw_inputs

IDLE_KEEPALIVE = {0x0C: 1.0, 0x05: 0.2, 0x03: 0.5, 0x01: 0.1}
MAX_HZ = 20.0


class Hub:
    """Latest value per channel with change sequence numbers; sources publish, clients read."""

    def __init__(self):
        self.cond = threading.Condition()
        self.values: dict[str, tuple] = {}     # cid -> (value, t, seq)
        self.seq = 0
        self.derived = Derived()
        self.status = {"state": "starting", "source": "", "detail": "", "protocol": "", "supported": [],
                       "requests_per_s": 0.0, "values_per_s": 0.0}
        self.subs: dict[str, tuple[dict, float]] = {}
        self.recorder = None
        self.rec_path = None

    def publish(self, raw: dict, t: float | None = None, data_t: float | None = None):
        """data_t: the data's own clock (replays run faster than real time); derived channels use it."""
        t = t or time.time()
        with self.cond:
            changed = set()
            for cid, v in raw.items():
                if v is None:
                    continue
                self.seq += 1
                self.values[cid] = (v, t, self.seq)
                changed.add(cid)
            simple = {k: (v[0], v[1]) for k, v in self.values.items()}
            for cid, v in self.derived.compute(simple, changed, data_t if data_t is not None else t).items():
                self.seq += 1
                self.values[cid] = (v, t, self.seq)
            if self.recorder:
                stamp = datetime.fromtimestamp(t).isoformat(timespec="milliseconds")
                for cid in changed:
                    self.recorder.writerow([stamp, cid, self.values[cid][0]])
            self.cond.notify_all()

    def reset(self):
        """Forget all values and derived-channel state (replay seek)."""
        with self.cond:
            self.values.clear()
            self.derived = Derived()
            self.seq += 1
            self.cond.notify_all()

    def set_status(self, **kw):
        with self.cond:
            self.status.update(kw)
            self.seq += 1
            self.cond.notify_all()

    def changes_since(self, seq: int, timeout: float):
        with self.cond:
            if self.seq <= seq:
                self.cond.wait(timeout)
            ch = {k: [v[0], round(v[1], 3)] for k, v in self.values.items() if v[2] > seq}
            return self.seq, ch, dict(self.status)

    # subscriptions: each client says which channels it shows and how often
    def subscribe(self, client: str, rates: dict):
        rates = {k: min(float(v), MAX_HZ) for k, v in rates.items() if k in CHANNELS and float(v) > 0}
        with self.cond:
            self.subs[client] = (rates, time.time() + 15)

    def wanted_pids(self) -> dict[int, float]:
        now = time.time()
        want: dict[int, float] = {}
        with self.cond:
            self.subs = {k: v for k, v in self.subs.items() if v[1] > now}
            for rates, _ in self.subs.values():
                for cid, hz in rates.items():
                    for pid in raw_inputs([cid]):
                        want[pid] = max(want.get(pid, 0), hz)
        return want

    def start_recording(self, folder: Path):
        folder.mkdir(parents=True, exist_ok=True)
        with self.cond:
            self.rec_path = folder / f"dash-{datetime.now():%Y%m%d-%H%M%S}.csv"
            self._fh = open(self.rec_path, "w", newline="", encoding="utf-8")
            self.recorder = csv.writer(self._fh)
            self.recorder.writerow(["time", "channel", "value"])
        return self.rec_path

    def stop_recording(self):
        with self.cond:
            if self.recorder:
                self._fh.close()
            self.recorder, path, self.rec_path = None, self.rec_path, None
        return path


# ------------------------------------------------------------------------------- live adapter
class IdleSource:
    """No adapter chosen yet: the dashboard waits for one to be picked on the Connection page."""
    kind, target = "none", None

    def __init__(self, hub: Hub):
        self.hub = hub

    def start(self):
        self.hub.set_status(state="no adapter", source="", detail="Choose your OBD adapter on the Connection page")

    def command(self, cmd: str, timeout: float = 0):
        return {"error": "No adapter is connected. Choose one on the Connection page."}

    def stop(self):
        pass


class LiveSource(threading.Thread):
    def __init__(self, hub: Hub, kind: str, target: str | None):
        super().__init__(daemon=True)
        self.hub, self.kind, self.target = hub, kind, target
        self.cmds: queue.Queue = queue.Queue()
        self.stop_flag = False
        self.t = None

    def _status(self, **kw):
        if not self.stop_flag:  # a stopped source must not overwrite its successor's status
            self.hub.set_status(**kw)

    def label(self):
        return f"{self.kind}:{self.target}" if self.target else self.kind

    def open_transport(self):
        from obdlisten import transport as tr
        if self.kind == "tcp":
            return tr.TcpTransport(self.target)
        if self.kind == "ble":
            return tr.BleTransport(self.target)
        if self.kind == "serial":
            return tr.SerialTransport(self.target)

        raise ValueError(f"unknown source kind {self.kind}")

    def run(self):
        while not self.stop_flag:
            try:
                self._status(state="connecting", source=self.label(), detail="")
                self.t = self.open_transport()
                elm = ELM327(self.t)
                version = elm.init()
                self._status(state="waiting for ignition", detail=version)
                while not self.stop_flag:
                    ok, lines = elm.connect_vehicle(timeout=10)
                    if ok:
                        break
                    self._status(detail=" | ".join(lines)[:120])
                    self._service_cmds(None)
                    time.sleep(2)
                sup = set()
                for pids in elm.supported(0x01).values():
                    sup |= set(pids)
                self._status(state="live", protocol=elm.protocol_name,
                                    supported=sorted(c.id for p, c in BY_PID.items() if p in sup), detail=version)
                self.poll(elm, sup)
            except Exception as e:  # adapter gone, BLE dropped, ...: report and retry
                self._status(state="error", detail=repr(e)[:200])
                time.sleep(3)
            finally:
                if self.t:
                    try:
                        self.t.close()
                    except Exception:
                        pass
                    self.t = None

    def poll(self, elm: ELM327, sup: set):
        last: dict[int, float] = {}
        misses = 0
        req_times: list = []
        n_vals: list = []
        while not self.stop_flag:
            self._service_cmds(elm)
            want = {p: hz for p, hz in self.hub.wanted_pids().items() if p in sup} or \
                {p: hz for p, hz in IDLE_KEEPALIVE.items() if p in sup}
            now = time.time()
            due = sorted(((now - last.get(p, 0)) * hz, p) for p, hz in want.items())
            due = [p for lag, p in reversed(due) if lag >= 1]
            if not due:
                time.sleep(0.005)
                continue
            if elm.is_can:
                batch = [due[0]] + [p for p in due[1:] if PIDS.get(p) and PIDS[p].nbytes][:5]
                if not (PIDS.get(due[0]) and PIDS[due[0]].nbytes):
                    batch = [due[0]]
            else:
                batch = [due[0]]
            vals = elm.read_pids(batch, timeout=1.5)
            t = time.time()
            for p in batch:
                last[p] = t
            out = {}
            for pid, per_ecu in vals.items():
                raw = per_ecu.get("7E8") or next(iter(per_ecu.values()))
                c = BY_PID.get(pid)
                if c:
                    out[c.id] = decode(pid, raw)
            misses = 0 if out else misses + 1
            if misses >= 8:
                raise RuntimeError("car stopped answering (ignition off?)")
            self.hub.publish(out, t)
            req_times.append(t)
            n_vals.append(len(out))
            while req_times and req_times[0] < t - 5:
                req_times.pop(0)
                n_vals.pop(0)
            self._status(requests_per_s=round(len(req_times) / 5, 1), values_per_s=round(sum(n_vals) / 5, 1))

    def _service_cmds(self, elm):
        while True:
            try:
                cmd, reply = self.cmds.get_nowait()
            except queue.Empty:
                return
            try:
                if elm is None:
                    reply.put({"error": "car not connected"})
                elif cmd == "dtc":
                    stored, _ = elm.dtcs(0x03)
                    pending, _ = elm.dtcs(0x07)
                    reply.put({"stored": sorted({c for v in stored.values() for c in v}),
                               "pending": sorted({c for v in pending.values() for c in v})})
                elif cmd == "diag":
                    from obdlisten import diag
                    stored, _ = elm.dtcs(0x03)
                    pending, _ = elm.dtcs(0x07)
                    out = {"stored": sorted({c for v in stored.values() for c in v}),
                           "pending": sorted({c for v in pending.values() for c in v}),
                           "protocol": elm.protocol_name}
                    for key, fn in (("readiness", diag.readiness), ("freeze_frame", diag.freeze_frame),
                                    ("monitor_tests", diag.monitor_tests)):
                        try:
                            out[key] = fn(elm)
                        except Exception as e:  # one unsupported service must not hide the others
                            out[key] = {"error": repr(e)[:160]}
                    reply.put(out)
                elif cmd == "clear":
                    r = elm.query(0x04, timeout=5)
                    reply.put({"cleared": r.ok, "reply": r.lines})
            except Exception as e:
                reply.put({"error": repr(e)})

    def command(self, cmd: str, timeout=15.0):
        reply: queue.Queue = queue.Queue()
        self.cmds.put((cmd, reply))
        try:
            return reply.get(timeout=timeout)
        except queue.Empty:
            return {"error": "adapter busy / timeout"}

    def stop(self):
        self.stop_flag = True


# ------------------------------------------------------------------------------- replay
CARSCANNER = {
    "Engine RPM": "rpm", "Vehicle speed": "speed", "Engine coolant temperature": "coolant",
    "Intake air temperature": "iat", "Intake manifold absolute pressure": "map", "Calculated engine load value": "load",
    "Throttle position": "throttle", "Relative throttle position": "throttle_rel",
    "Absolute throttle position B": "throttle_b", "Commanded throttle actuator": "throttle_cmd",
    "Absolute pedal position D": "pedal_d", "Absolute pedal position E": "pedal_e", "Timing advance": "timing",
    "Short term fuel % trim - Bank 1": "stft", "Long term fuel % trim - Bank 1": "ltft",
    "Oxygen sensor 1 Bank 1 Voltage": "o2_b1s1", "Oxygen sensor 2 Bank 1 Voltage": "o2_b1s2",
    "Control module voltage": "voltage", "Barometric pressure": "baro", "Commanded evaporative purge": "purge",
    "Distance traveled with MIL on": "dist_mil",
}
PSI = {"map", "baro"}
CS_FUEL = {1.0: "closed loop", 0.0: "open loop (load/decel)", 2.0: "open loop (load/decel)", -1.0: "open loop"}


def load_recording(path: Path) -> list[tuple[float, str, object]]:
    """Return [(seconds from start, channel, value)] from any supported log format."""
    return load_recording_abs(path)[1]


SPEED_SPIKE_KMH = 15.0  # a speed reading this far from both neighbours, on the same side of both, is a glitch
SPEED_SPIKE_SECONDS = 3.0  # ...when the neighbours are this close in time


def speed_glitches(ev) -> set:
    """Indexes of single speed readings that jump away and straight back (57 → 118 → 52 km/h within a second):
    corrupted replies, which would otherwise show as the drive's top speed or a hard acceleration."""
    sp = [(i, t, v) for i, (t, c, v) in enumerate(ev) if c == "speed" and isinstance(v, (int, float))]
    out = set()
    for a, b, c in zip(sp, sp[1:], sp[2:]):
        da, dc = b[2] - a[2], b[2] - c[2]
        if c[1] - a[1] < SPEED_SPIKE_SECONDS and abs(da) > SPEED_SPIKE_KMH and abs(dc) > SPEED_SPIKE_KMH \
                and (da > 0) == (dc > 0):
            out.add(b[0])
    return out


def load_recording_abs(path: Path) -> tuple[float, list[tuple[float, str, object]]]:
    """(start time, [(seconds from start, channel, value)]). The start is a Unix time for logs with real
    timestamps; Car Scanner exports only have relative seconds."""
    head = path.open(encoding="utf-8", errors="replace").readline()
    ev = []
    if head.startswith('"SECONDS";"PID"'):
        from obdlisten.carscanner import load as cs_load
        for name, pts in cs_load(path).items():
            if name in CARSCANNER:
                cid = CARSCANNER[name]
                for t, v in pts:
                    if isinstance(v, float):
                        ev.append((t, cid, round(v * 6.89476, 1) if cid in PSI else v))
            elif name.startswith("Fuel economizer"):
                ev += [(t, "fuel_status", CS_FUEL.get(v, "open loop")) for t, v in pts]
    elif head.startswith("time,ecu,pid"):
        for r in csv.DictReader(path.open(encoding="utf-8")):
            pid = int(r["pid"], 16)
            if pid in BY_PID and r.get("raw"):
                ev.append((datetime.fromisoformat(r["time"]).timestamp(), BY_PID[pid].id,
                           decode(pid, bytes.fromhex(r["raw"]))))
    elif head.startswith("time,channel,value"):
        for r in csv.DictReader(path.open(encoding="utf-8")):
            if r["channel"] in ("mark", "dtc_clear") or (r["channel"] in CHANNELS and CHANNELS[r["channel"]].pid is not None):
                v = r["value"]
                ch = CHANNELS.get(r["channel"])
                if ch is None or ch.kind != "text":  # text channels stay strings ("00076100" is a bit field)
                    try:
                        v = float(v)
                    except ValueError:
                        pass
                ev.append((datetime.fromisoformat(r["time"]).timestamp(), r["channel"], v))
    else:  # obdlisten stream --csv (wide)
        rows = list(csv.reader(path.open(encoding="utf-8")))
        cols = {}
        for i, h in enumerate(rows[0][1:], 1):
            try:
                pid = int(h.split(" ")[0].split(":")[1], 16)
            except (IndexError, ValueError):
                continue
            if pid in BY_PID:
                cols[i] = BY_PID[pid]
        for r in rows[1:]:
            t = datetime.fromisoformat(r[0]).timestamp()
            for i, c in cols.items():
                if i < len(r) and r[i]:
                    try:
                        v = float(r[i].split(" ")[0])
                    except ValueError:
                        v = r[i] if c.kind == "text" else None
                    if v is not None:
                        ev.append((t, c.id, v))
    ev = [e for e in ev if e[2] is not None]
    if not ev:
        raise ValueError(f"no usable data in {path.name}")
    ev.sort(key=lambda e: e[0])
    glitches = speed_glitches(ev)
    ev = [e for i, e in enumerate(ev) if i not in glitches]
    t0 = ev[0][0]
    return t0, [(t - t0, c, v) for t, c, v in ev]


class ReplaySource(threading.Thread):
    """Plays a recording with pause, speed and seek.

    Values carry the recording's own timestamps, so charts show the recorded time window at any replay speed.
    A seek clears the dashboard and replays the PREROLL seconds before the target instantly. That restores every
    gauge and the derived channels (O2 activity, fuel rate...) as they were at that moment. Browsers fetch the
    chart history with history().
    """
    PREROLL = 90.0
    OVERVIEW_BUCKETS = 600

    def __init__(self, hub: Hub, path: str, speed: float = 1.0, loop: bool = False):
        super().__init__(daemon=True)
        self.hub, self.path, self.loop = hub, Path(path), loop
        self.speed = max(0.1, min(20.0, speed))
        self.stop_flag = False
        self.paused = False
        self.ended = False
        self.lock = threading.Lock()
        self.seek_to: float | None = 0.0
        self.anchor_pos, self.anchor_wall = 0.0, time.time()
        self.pos = 0.0
        self.epoch = 0
        self.ev: list = []
        self.times: list[float] = []
        self.t0 = 0.0
        self.dur = 0.0
        self.overview: dict | None = None

    def label(self):
        return f"replay:{self.path.name}"

    # ---- controls (called from HTTP threads)
    def _now_pos(self):
        if self.paused or self.ended:
            return self.anchor_pos
        return self.anchor_pos + (time.time() - self.anchor_wall) * self.speed

    def position(self) -> float:
        with self.lock:
            return self._now_pos()

    def set_speed(self, speed: float):
        with self.lock:
            self.anchor_pos, self.anchor_wall = self._now_pos(), time.time()
            self.speed = max(0.1, min(20.0, float(speed)))
        self._status()

    def set_paused(self, paused: bool):
        with self.lock:
            if not paused and self.ended:  # play after the end starts over
                self.seek_to = 0.0
            self.anchor_pos, self.anchor_wall = self._now_pos(), time.time()
            self.paused = bool(paused)
        self._status()

    def seek(self, pos: float):
        with self.lock:
            self.seek_to = max(0.0, min(float(pos), self.dur or float(pos)))

    def history(self, to: float, span: float, chans=None) -> dict:
        """{channel: [[unix time, value], ...]} for recording seconds (to - span, to]."""
        import bisect
        a = bisect.bisect_right(self.times, to - span)
        b = bisect.bisect_right(self.times, to)
        out: dict[str, list] = {}
        for t, c, v in self.ev[a:b]:
            if chans is None or c in chans:
                out.setdefault(c, []).append([round(self.t0 + t, 3), v])
        return out

    # ---- playback thread
    def _status(self, detail=None):
        st = {"name": self.path.name, "dur": round(self.dur, 2), "pos": round(self._now_pos(), 2),
              "speed": self.speed, "paused": self.paused, "ended": self.ended, "epoch": self.epoch,
              "t0": self.t0, "wall": self.t0 > 1e9}
        p = st["pos"]
        self.hub.set_status(state="replay", source=self.label(), replay=st, detail=detail or
                            f"{int(p // 60)}:{int(p % 60):02d} / {int(self.dur // 60)}:{int(self.dur % 60):02d}"
                            f" · {self.speed:g}x{' · paused' if self.paused else ''}{' · end' if self.ended else ''}")

    def _build_overview(self):
        n = self.OVERVIEW_BUCKETS
        span = max(self.dur, 1e-6)
        series = {c: [None] * n for c in ("speed", "rpm")}
        marks = []
        for t, c, v in self.ev:
            if c == "mark":
                marks.append(round(t, 2))
            elif c in series and isinstance(v, (int, float)):
                k = min(n - 1, int(t / span * n))
                cur = series[c][k]
                series[c][k] = v if cur is None else max(cur, v)
        # slow sampling leaves empty buckets on short drives: carry values across gaps under 15 s
        fill = max(1, int(15.0 / span * n))
        for vals in series.values():
            last, gap = None, 0
            for k, v in enumerate(vals):
                if v is None:
                    gap += 1
                    if last is not None and gap <= fill:
                        vals[k] = last
                else:
                    last, gap = v, 0
        self.overview = {"name": self.path.name, "dur": round(self.dur, 2), "t0": self.t0, "wall": self.t0 > 1e9,
                         "buckets": n, "marks": marks, "series": series,
                         "channels": sorted({c for _, c, _ in self.ev})}  # what the recording holds

    def _jump(self, pos: float) -> int:
        """Reset the dashboard to the state at pos; returns the index of the next event to play."""
        import bisect
        self.hub.reset()
        with self.lock:
            self.epoch += 1
            self.ended = False
            self.anchor_pos, self.anchor_wall = pos, time.time()
            self.pos = pos
        # the new epoch goes out before the pre-roll values, so clients clear first and keep what follows
        self._status()
        a = bisect.bisect_left(self.times, pos - self.PREROLL)
        b = bisect.bisect_right(self.times, pos)
        for t, c, v in self.ev[a:b]:
            self.hub.publish({c: v}, t=self.t0 + t, data_t=t)
        with self.lock:
            self.anchor_wall = time.time()  # don't count the pre-roll time as playback
        return b

    def run(self):
        try:
            self.t0, self.ev = load_recording_abs(self.path)
        except Exception as e:
            self.hub.set_status(state="error", source=self.label(), detail=repr(e)[:200])
            return
        self.times = [e[0] for e in self.ev]
        self.dur = self.ev[-1][0]
        self._build_overview()
        chans = sorted({c for _, c, _ in self.ev})
        self.hub.set_status(state="replay", source=self.label(), protocol="recording", supported=chans)
        i = 0
        last_status = 0.0
        while not self.stop_flag:
            with self.lock:
                target, self.seek_to = self.seek_to, None
            if target is not None:
                i = self._jump(target)
            if self.paused or self.ended:
                time.sleep(0.05)
                continue
            self.pos = self._now_pos()
            # publish event by event so derived channels see each sample at its recorded time
            while i < len(self.ev) and self.ev[i][0] <= self.pos:
                t, c, v = self.ev[i]
                self.hub.publish({c: v}, t=self.t0 + t, data_t=t)
                i += 1
            if i >= len(self.ev):
                if self.loop:
                    self.seek(0.0)
                else:
                    with self.lock:
                        self.anchor_pos, self.ended = self.dur, True
                    self._status()
                continue
            if time.time() - last_status > 0.25:
                last_status = time.time()
                self._status()
            time.sleep(0.02)

    def command(self, cmd, timeout=0):
        return {"error": "A recording is playing. Connect to the car to read its codes."}

    def stop(self):
        self.stop_flag = True
