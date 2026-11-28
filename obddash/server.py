"""HTTP server for the dashboard: static app, live stream (SSE), layouts, DTCs, recording, source switching."""
from __future__ import annotations

import json
import mimetypes
import re
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from obdlisten.netutil import ExclusiveHTTPServer
from obdlisten.paths import data_root, layouts_dir

from . import __version__, analysis, vehicle
from .channels import CHANNELS
from .sources import Hub, IdleSource, LiveSource, ReplaySource
from .sync import SyncListener

HERE = Path(__file__).parent
STATIC = HERE / "static"
LAYOUTS = layouts_dir()
ROOT = data_root()  # reports/ and carscanner-export/ live here
RECORD_DIR = ROOT / "reports" / "dash"
UPLOAD_DIR = ROOT / "reports" / "headunit"
NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,60}$")
UPLOAD_RE = re.compile(r"^[A-Za-z0-9_.-]{1,80}\.csv$")
MAX_UPLOAD = 50 * 1024 * 1024


class App:
    def __init__(self, kind, target, speed=1.0, sync=True):
        vehicle.load(SETTINGS)  # the car's gear ratios and engine data, from Settings
        self.hub = Hub()
        self.lock = threading.Lock()
        self.source = None
        self.switch(kind, target, speed)
        self.index = analysis.DriveIndex(ROOT / "cache" / "drives.json")
        self._health = None
        self.sync = SyncListener(data_root(), UPLOAD_DIR) if sync else None
        if self.sync:
            self.sync.start_if_paired()  # otherwise it starts when "Pair a phone" is opened

    def switch(self, kind, target, speed=1.0):
        with self.lock:
            if self.source:
                self.source.stop()
            self.hub.reset()
            self.hub.status.pop("replay", None)
            self.hub.set_status(state="starting", supported=[], protocol="", detail="")
            if kind == "replay":
                self.source = ReplaySource(self.hub, target, speed)
            elif kind == "none":
                self.source = IdleSource(self.hub)
            else:
                self.source = LiveSource(self.hub, kind, target)
                save_adapter(kind, target)  # the next start connects to it again
            self.source.start()
            self.kind, self.target = kind, target

    def recording_files(self) -> list[tuple[str, Path]]:
        """(name relative to the data folder, path) of every recording, newest first."""
        found = []
        for folder in (ROOT / "reports", RECORD_DIR, UPLOAD_DIR, ROOT / "carscanner-export"):
            if folder.exists():
                for p in folder.glob("*.csv"):
                    st = p.stat()
                    if st.st_size > 2000:
                        found.append((st.st_mtime, str(p.relative_to(ROOT)).replace("\\", "/"), p))
        return [(name, p) for _, name, p in sorted(found, reverse=True)]

    def recordings(self):
        return [name for name, _ in self.recording_files()]

    def recording(self, name: str) -> Path | None:
        """A recording by its listed name, or None (never a path outside the data folder)."""
        return dict(self.recording_files()).get(str(name))

    def drives(self):
        return self.index.summaries(self.recording_files())

    def health(self):
        files = self.recording_files()
        key = tuple((n, p.stat().st_mtime) for n, p in files)
        with self.lock:
            if self._health and self._health[0] == key:
                return self._health[1]
        dated = [p for n, p in files if not n.startswith("carscanner-export/")]
        history = [p for n, p in files if n.startswith("carscanner-export/")]
        rep = analysis.health(dated, history)
        with self.lock:
            self._health = (key, rep)
        return rep


SETTINGS = ROOT / "settings.json"


def layout_info(f: Path) -> dict:
    """What the layout picker shows: display name, purpose, PC or head unit, built-in or the user's own."""
    try:
        d = json.loads(f.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    cv = d.get("canvas") or {}
    target = d.get("target") or ("headunit" if cv.get("h", 720) <= 600 and cv.get("w", 1280) <= 1024 else "pc")
    return {"name": d.get("name") or f.stem, "purpose": d.get("purpose", ""), "target": target,
            "builtin": d.get("builtin") is True}


def saved_adapter() -> tuple[str, str | None]:
    """The adapter used last (kind, target), or ("none", None) on a fresh install."""
    try:
        d = json.loads(SETTINGS.read_text(encoding="utf-8"))["adapter"]
        if d["kind"] in ("tcp", "ble", "serial") and d.get("target"):
            return d["kind"], d["target"]
    except (OSError, ValueError, KeyError, TypeError):
        pass
    return "none", None


def save_adapter(kind: str, target: str | None) -> None:
    try:
        d = json.loads(SETTINGS.read_text(encoding="utf-8")) if SETTINGS.exists() else {}
        d["adapter"] = {"kind": kind, "target": target}
        SETTINGS.write_text(json.dumps(d, indent=2), encoding="utf-8")
    except (OSError, ValueError):
        pass


def scan_ble(seconds: float = 5.0) -> dict:
    """Nearby Bluetooth LE devices, likely OBD adapters first."""
    import asyncio
    try:
        from bleak import BleakScanner
        found = asyncio.run(BleakScanner.discover(timeout=seconds, return_adv=True))
    except Exception as e:  # no Bluetooth radio, radio off, bleak missing
        return {"devices": [], "error": str(e)[:200] or type(e).__name__}
    out = []
    for addr, (dev, adv) in found.items():
        name = dev.name or adv.local_name or ""
        obd = any(k in name.upper() for k in ("OBD", "ELM", "VLINK", "V-LINK", "IOS-VLINK", "KONNWEI", "VEEPEAK", "CARISTA"))
        out.append({"address": addr, "name": name, "rssi": adv.rssi, "obd": obd})
    out.sort(key=lambda d: (not d["obd"], not d["name"], -(d["rssi"] or -999)))
    return {"devices": out}


def make_handler(app: App):
    class H(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def _json(self, obj, code=200):
            body = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def _body(self):
            n = int(self.headers.get("Content-Length", 0) or 0)
            return json.loads(self.rfile.read(n) or b"{}") if n else {}

        def log_message(self, *a):
            pass

        def _local(self):
            return self.client_address[0] in ("127.0.0.1", "::1", "::ffff:127.0.0.1")

        # ---------------------------------------------------------------- GET
        def do_GET(self):
            u = urlparse(self.path)
            p = u.path
            if p == "/":
                return self._file(STATIC / "index.html")
            if p.startswith("/static/"):
                f = (STATIC / p[len("/static/"):]).resolve()
                if STATIC.resolve() in f.parents and f.is_file():
                    return self._file(f)
                return self._json({"error": "not found"}, 404)
            if p == "/api/channels":
                return self._json({"channels": [c.public() for c in CHANNELS.values()]})
            if p == "/api/stream":
                return self._stream()
            if p == "/api/layouts":
                files = sorted(LAYOUTS.glob("*.json"))
                return self._json({"layouts": [f.stem for f in files], "info": {f.stem: layout_info(f) for f in files},
                                   "default": "drive"})
            m = re.match(r"^/api/layouts/([^/]+)$", p)
            if m:
                f = LAYOUTS / f"{m.group(1)}.json"
                if NAME_RE.match(m.group(1)) and f.exists():
                    return self._json(json.loads(f.read_text(encoding="utf-8")))
                return self._json({"error": "no such layout"}, 404)
            if p == "/api/dtc":
                return self._json(app.source.command("dtc"))
            if p == "/api/diag":
                return self._json(app.source.command("diag", timeout=40.0) if isinstance(app.source, LiveSource)
                                  else app.source.command("diag"))
            if p == "/api/info":
                import platform
                import sys
                return self._json({"version": __version__, "data": str(ROOT), "layouts": str(LAYOUTS),
                                   "python": platform.python_version(), "os": platform.platform(terse=True),
                                   "frozen": bool(getattr(sys, "frozen", False)), "sync": app.sync is not None,
                                   "local": self._local()})
            if p == "/api/drives":
                playing = None
                if isinstance(app.source, ReplaySource):
                    here = Path(app.source.path).resolve()
                    playing = next((n for n, f in app.recording_files() if f.resolve() == here), None)
                return self._json({"drives": app.drives(), "playing": playing})
            if p in ("/api/drives/overview", "/api/drives/file"):
                f = app.recording((parse_qs(u.query).get("name") or [""])[0])
                if not f:
                    return self._json({"error": "recording not found"}, 404)
                if p.endswith("/file"):
                    return self._file(f, download=f.name)
                try:
                    return self._json(analysis.overview(f))
                except Exception as e:
                    return self._json({"error": str(e)[:200]}, 422)
            if p == "/api/health":
                return self._json(app.health())
            if p == "/api/ports":
                try:
                    from serial.tools import list_ports
                    ports = [{"device": x.device, "description": x.description} for x in list_ports.comports()]
                except Exception as e:
                    return self._json({"ports": [], "error": str(e)[:160]})
                return self._json({"ports": ports})
            if p == "/api/scan/ble":
                return self._json(scan_ble())
            if p.startswith("/api/replay/"):
                src = app.source
                if not isinstance(src, ReplaySource) or src.overview is None:
                    return self._json({"error": "no recording is playing"}, 409)
                if p == "/api/replay/overview":
                    return self._json(src.overview)
                if p == "/api/replay/history":
                    q = parse_qs(u.query)
                    try:
                        to = float((q.get("to") or [src.position()])[0])
                        span = min(3600.0, float((q.get("span") or ["600"])[0]))
                    except ValueError:
                        return self._json({"error": "to and span are seconds"}, 400)
                    chans = set((q.get("ch") or [""])[0].split(",")) - {""} or None
                    return self._json({"epoch": src.epoch, "values": src.history(to, span, chans)})
            if p == "/api/sync":
                if not self._local():
                    return self._json({"error": "sync settings are only available on this PC"}, 403)
                if not app.sync:
                    return self._json({"enabled": False})
                return self._json({"enabled": True, **app.sync.status()})
            if p == "/api/source":
                return self._json({"kind": app.kind, "target": app.target, "recordings": app.recordings(),
                                   "recording": str(app.hub.rec_path) if app.hub.rec_path else None})
            return self._json({"error": "not found"}, 404)

        def _file(self, f: Path, download: str | None = None):
            body = f.read_bytes()
            self.send_response(200)
            ctype = mimetypes.guess_type(f.name)[0] or "application/octet-stream"
            if f.suffix == ".js":
                ctype = "text/javascript"
            self.send_header("Content-Type", ctype + ("; charset=utf-8" if ctype.startswith("text") else ""))
            self.send_header("Content-Length", str(len(body)))
            self.send_header("X-Content-Type-Options", "nosniff")
            if download:
                self.send_header("Content-Disposition", f'attachment; filename="{download}"')
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()
            self.wfile.write(body)

        def _stream(self):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "keep-alive")
            self.end_headers()
            seq = 0
            try:
                while True:
                    seq, ch, status = app.hub.changes_since(seq, 1.0)
                    msg = json.dumps({"seq": seq, "values": ch, "status": status}, default=str)
                    self.wfile.write(f"data: {msg}\n\n".encode())
                    self.wfile.flush()
                    threading.Event().wait(0.05)  # cap at ~20 updates/s per client
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                return

        # ---------------------------------------------------------------- POST / PUT / DELETE
        def do_POST(self):
            u = urlparse(self.path)
            p = u.path
            if p == "/api/upload":
                # head-unit drive logs: raw CSV body, ?name=drive-YYYYMMDD-HHMMSS.csv
                name = (parse_qs(u.query).get("name") or [""])[0]
                n = int(self.headers.get("Content-Length", 0) or 0)
                if not UPLOAD_RE.match(name):
                    return self._json({"error": "name must look like drive-20261124-101500.csv"}, 400)
                if n <= 0 or n > MAX_UPLOAD:
                    return self._json({"error": f"size must be 1 byte to {MAX_UPLOAD // 1048576} MB"}, 400)
                body = self.rfile.read(n)
                if not body.startswith(b"time,channel,value"):
                    return self._json({"error": "not a head-unit recording"}, 400)
                UPLOAD_DIR.mkdir(parents=True, exist_ok=True)
                (UPLOAD_DIR / name).write_bytes(body)
                return self._json({"saved": f"reports/headunit/{name}", "bytes": n})
            try:
                body = self._body()
            except json.JSONDecodeError:
                return self._json({"error": "bad json"}, 400)
            if p == "/api/subscribe":
                app.hub.subscribe(str(body.get("client", "anon"))[:40], body.get("rates", {}))
                return self._json({"ok": True})
            if p.startswith("/api/sync/"):
                # pairing hands out keys: never to other machines, even with --host 0.0.0.0
                if not self._local():
                    return self._json({"error": "sync settings are only available on this PC"}, 403)
                if not app.sync:
                    return self._json({"error": "sync is turned off (--no-sync)"}, 409)
                if p == "/api/sync/pair":
                    return self._json(app.sync.new_pairing())
                if p == "/api/sync/cancel":
                    app.sync.cancel_pairing()
                    return self._json({"ok": True})
                if p == "/api/sync/unpair":
                    return self._json({"ok": app.sync.unpair(str(body.get("id", "")))})
                if p == "/api/sync/name":
                    app.sync.rename(str(body.get("name", "")))
                    return self._json({"ok": True})
                return self._json({"error": "not found"}, 404)
            if p == "/api/drives/delete":
                # moves the file to reports/.trash (recoverable), never deletes it
                if not self._local():
                    return self._json({"error": "recordings can only be removed on this PC"}, 403)
                f = app.recording(body.get("name", ""))
                if not f:
                    return self._json({"error": "recording not found"}, 404)
                if isinstance(app.source, ReplaySource) and Path(app.source.path).resolve() == f.resolve():
                    return self._json({"error": "this recording is playing; stop the replay first"}, 409)
                trash = ROOT / "reports" / ".trash"
                trash.mkdir(parents=True, exist_ok=True)
                dest = trash / f.name
                n = 1
                while dest.exists():
                    dest = trash / f"{f.stem}-{n}{f.suffix}"
                    n += 1
                f.replace(dest)
                return self._json({"moved": str(dest.relative_to(ROOT)).replace("\\", "/")})
            if p == "/api/dtc/clear":
                if body.get("confirm") is not True:
                    return self._json({"error": "send {\"confirm\": true} to clear codes"}, 400)
                return self._json(app.source.command("clear"))
            if p == "/api/record":
                if body.get("on"):
                    return self._json({"recording": str(app.hub.start_recording(RECORD_DIR))})
                path = app.hub.stop_recording()
                return self._json({"stopped": str(path) if path else None})
            if p == "/api/source":
                kind = body.get("kind")
                target = body.get("target")
                if kind not in ("tcp", "ble", "serial", "replay"):
                    return self._json({"error": "kind must be tcp|ble|serial|replay"}, 400)
                if kind == "replay":
                    f = (ROOT / str(target)).resolve()
                    if ROOT.resolve() not in f.parents or not f.is_file():
                        return self._json({"error": "recording not found"}, 400)
                    target = str(f)
                if kind != "replay" and not str(target or "").strip():
                    return self._json({"error": "enter the adapter address"}, 400)
                app.switch(kind, target, float(body.get("speed", 1.0)))
                return self._json({"ok": True})
            if p == "/api/replay":
                src = app.source
                if not isinstance(src, ReplaySource):
                    return self._json({"error": "no recording is playing"}, 409)
                try:
                    if "speed" in body:
                        src.set_speed(float(body["speed"]))
                    if "paused" in body:
                        src.set_paused(bool(body["paused"]))
                    if "seek" in body:
                        src.seek(float(body["seek"]))
                    if "step" in body:  # relative seek, seconds (negative = back)
                        src.seek(src.position() + float(body["step"]))
                except (TypeError, ValueError):
                    return self._json({"error": "speed, seek and step are numbers"}, 400)
                return self._json({"ok": True})
            return self._json({"error": "not found"}, 404)

        def do_PUT(self):
            m = re.match(r"^/api/layouts/([^/]+)$", urlparse(self.path).path)
            if not m or not NAME_RE.match(m.group(1)):
                return self._json({"error": "layout names: letters, digits, - and _"}, 400)
            try:
                body = self._body()
            except json.JSONDecodeError:
                return self._json({"error": "bad json"}, 400)
            if not isinstance(body.get("pages"), list):
                return self._json({"error": "layout needs a pages list"}, 400)
            if layout_info(LAYOUTS / f"{m.group(1)}.json").get("builtin"):
                return self._json({"error": "built-in layouts can't be overwritten: use Save as with a new name"}, 409)
            body.pop("builtin", None)  # anything saved from the editor is the user's own
            (LAYOUTS / f"{m.group(1)}.json").write_text(json.dumps(body, indent=2), encoding="utf-8")
            return self._json({"saved": m.group(1)})

        def do_DELETE(self):
            m = re.match(r"^/api/layouts/([^/]+)$", urlparse(self.path).path)
            f = LAYOUTS / f"{m.group(1)}.json" if m and NAME_RE.match(m.group(1)) else None
            if f and layout_info(f).get("builtin"):
                return self._json({"error": "built-in layouts can't be deleted"}, 409)
            if f and f.exists():
                f.unlink()
                return self._json({"deleted": m.group(1)})
            return self._json({"error": "no such layout"}, 404)

    return H


class Server(ExclusiveHTTPServer):
    daemon_threads = True


DEFAULT_PORT = 8780
FALLBACK_PORTS = list(range(18780, 18790))


def _settings() -> dict:
    try:
        return json.loads(SETTINGS.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def bind(host: str, port: int, handler) -> Server:
    """Bind the dashboard, falling back to another port when Windows has reserved or another program holds it.

    Hyper-V / WSL reserve changing port ranges (8275-8974 on some PCs, which covers 8780). The port that worked is
    remembered so bookmarks keep working, and the last resort is any free port the system picks.
    """
    remembered = _settings().get("http_port")
    tried = []
    for p in [port, remembered, DEFAULT_PORT, *FALLBACK_PORTS, 0]:
        if p is None or p in tried:
            continue
        tried.append(p)
        try:
            srv = Server((host, p), handler)
        except OSError as e:
            print(f"Port {p} is not available ({e.strerror or e}); trying another.", flush=True)
            continue
        actual = srv.server_address[1]
        if actual != remembered and p != 0:
            d = _settings()
            d["http_port"] = actual
            try:
                SETTINGS.write_text(json.dumps(d, indent=2), encoding="utf-8")
            except OSError:
                pass
        return srv
    raise OSError("no free port for the dashboard")


def serve(kind=None, target=None, host="127.0.0.1", port=DEFAULT_PORT, speed=1.0, sync=True, on_ready=None):
    """Run the dashboard. on_ready(url) is called once it listens (the exe uses it to open the browser)."""
    if kind is None:
        kind, target = saved_adapter()
    app = App(kind, target, speed, sync)
    srv = bind(host, port, make_handler(app))
    url = f"http://{'127.0.0.1' if host in ('0.0.0.0', '') else host}:{srv.server_address[1]}"
    print(f"Dashboard: {url}  (source {kind}:{target})", flush=True)
    if on_ready:
        on_ready(url)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        if app.sync:
            app.sync.stop()
