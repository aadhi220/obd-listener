"""Local live dashboard: one thread polls the adapter, an HTTP server serves the page + JSON.

Fast PIDs are polled every cycle, the rest every few cycles, and every reading
is appended to a CSV (flushed each row so it survives a hard stop).
"""
from __future__ import annotations

import csv
import json
import threading
import time
from collections import deque
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from .netutil import ExclusiveHTTPServer

from .decoders import PIDS, decode_pid, is_support_pid, pid_name
from .elm import ELM327

PAGE = Path(__file__).with_name("dashboard.html")
HISTORY_S = 120


class Poller(threading.Thread):
    def __init__(self, elm: ELM327, fast: list[int], csv_path: str | None, only_fast: bool = False):
        super().__init__(daemon=True)
        self.elm, self.fast_req, self.csv_path, self.only_fast = elm, fast, csv_path, only_fast
        self.lock = threading.Lock()
        self.latest: dict[str, dict] = {}
        self.history: dict[str, deque] = {}
        self.status = {"state": "connecting", "protocol": "", "cycles": 0, "started": time.time(), "error": ""}
        self.stop_flag = False
        self.fails = 0

    def run(self):
        try:
            # Keep trying until the ignition is on (the adapter is powered even with the key off).
            while not self.stop_flag:
                ok, lines = self.elm.connect_vehicle()
                if ok:
                    break
                self.status.update(state="waiting for ignition", error=" | ".join(lines))
                time.sleep(3)
            self.status["error"] = ""
            sup = self.elm.supported(0x01)
            allp = sorted({p for v in sup.values() for p in v if not is_support_pid(p)})
            fast = [p for p in self.fast_req if p in allp][:6]
            slow = [p for p in allp if p not in fast and PIDS.get(p) and PIDS[p].nbytes]
            slow_batches = [slow[i:i + 6] for i in range(0, len(slow), 6)]
            self.status.update(state="streaming", protocol=self.elm.protocol_name,
                               fast=[f"{p:02X}" for p in fast], slow=[f"{p:02X}" for p in slow])
            fh = writer = None
            if self.csv_path:
                fh = open(self.csv_path, "a", newline="", encoding="utf-8")
                writer = csv.writer(fh)
                if fh.tell() == 0:
                    writer.writerow(["time", "ecu", "pid", "name", "value", "unit", "raw"])
            n = 0
            while not self.stop_flag:
                batches = [fast] if fast else []
                if slow_batches and not (self.only_fast and n % 20):  # fast-only: slow data every 20th cycle
                    batches.append(slow_batches[n % len(slow_batches)])  # rotate one slow batch per cycle
                for b in batches:
                    try:
                        vals = self.elm.read_pids(b, timeout=1.5)
                        self._store(vals, fast, writer)
                        self.fails = 0
                        self.status["state"] = "streaming"
                        self.status["error"] = ""
                    except Exception as e:  # one garbled reply or a BLE hiccup must not stop the stream
                        self.fails += 1
                        self.status["error"] = f"{self.fails} failed read(s) in a row: {e!r}"
                        if self.fails >= 5:
                            self.status["state"] = "adapter not responding"
                        time.sleep(min(2.0, 0.2 * self.fails))
                    if fh:
                        fh.flush()
                n += 1
                self.status["cycles"] = n
        except Exception as e:  # setup failed (no car, adapter gone)
            self.status.update(state="error", error=repr(e))

    def _store(self, vals, fast, writer):
        now = time.time()
        stamp = datetime.now().isoformat(timespec="milliseconds")
        with self.lock:
            for pid, per_ecu in vals.items():
                for ecu, raw in per_ecu.items():
                    if not raw:
                        continue  # empty/truncated reply for this PID
                    v, unit = decode_pid(pid, raw)
                    key = f"{ecu}:{pid:02X}"
                    num = self._number(pid, raw, v)
                    self.latest[key] = {"ecu": ecu, "pid": f"{pid:02X}", "name": pid_name(pid),
                                        "value": v, "unit": unit, "t": now, "num": num, "fast": pid in fast}
                    if num is not None:
                        h = self.history.setdefault(key, deque())
                        h.append((now, num))
                        while h and h[0][0] < now - HISTORY_S:
                            h.popleft()
                    if writer:
                        writer.writerow([stamp, ecu, f"{pid:02X}", pid_name(pid), v, unit, raw.hex()])

    @staticmethod
    def _number(pid, raw, v):
        if 0x14 <= pid <= 0x1B:
            return raw[0] / 200 if raw else None  # O2 voltage
        return v if isinstance(v, (int, float)) else None

    def snapshot(self):
        with self.lock:
            return {"status": self.status, "latest": self.latest,
                    "history": {k: list(h) for k, h in self.history.items()}}


def serve(elm: ELM327, fast: list[int], csv_path: str | None, port: int = 8765, only_fast: bool = False):
    poller = Poller(elm, fast, csv_path, only_fast)
    poller.start()

    class H(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path.startswith("/data"):
                body = json.dumps(poller.snapshot(), default=str).encode()
                ctype = "application/json"
            elif self.path in ("/", "/index.html"):
                body = PAGE.read_bytes()
                ctype = "text/html; charset=utf-8"
            else:
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *a):
            pass

    srv = None
    for p in (port, 18765, 0):  # Windows can reserve the port range holding 8765
        try:
            srv = ExclusiveHTTPServer(("127.0.0.1", p), H)
            break
        except OSError as e:
            print(f"Port {p} is not available ({e.strerror or e}); trying another.", flush=True)
    if srv is None:
        raise OSError("no free port for the dashboard")
    port = srv.server_address[1]
    print(f"Dashboard on http://127.0.0.1:{port}  (Ctrl+C to stop)" + (f", logging to {csv_path}" if csv_path else ""),
          flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        poller.stop_flag = True
        srv.server_close()
