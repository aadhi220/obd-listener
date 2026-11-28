"""Laptop sync listener (docs/SYNC_DESIGN.md, milestone 6).

A paired phone uploads the drives it collected from the head unit. Same signed protocol as the head unit:
GET /sync/v1/hello, GET /sync/v1/manifest, GET /sync/v1/drives/<name> (Range), and here also
PUT /sync/v1/drives/<name>?source=<head unit id> with X-Content-SHA256.

- Runs only while obddash runs, and only once a phone is paired or "Pair a phone" is opened. That way nobody who
  doesn't use sync gets a Windows firewall prompt.
- Binds the sync port on all interfaces; the dashboard itself stays on 127.0.0.1.
- Port 8790 if free. Windows (Hyper-V/WSL) can reserve ranges covering it, so it falls back to a free port and
  remembers it; the port goes into the pairing QR.
- Keys and counters live in <data>/sync/state.json; received drives go to <data>/reports/headunit/.
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import secrets
import shutil
import socket
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from obdlisten.netutil import ExclusiveHTTPServer

from .syncproto import PORT, PROTOCOL, ReplayWindow, b64url_decode, new_key, pair_link, sign

NAME_RE = re.compile(r"^[A-Za-z0-9_.-]{1,80}\.csv$")
ID_RE = re.compile(r"^[0-9a-f]{32}$")
MAX_UPLOAD = 64 * 1024 * 1024
PAIR_SECONDS = 120
FALLBACK_PORTS = list(range(8791, 8800)) + list(range(18790, 18800))


def _save_json(path: Path, obj) -> None:
    """Write durably: temp file, fsync, replace (counters must survive a crash)."""
    tmp = path.with_suffix(".tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(obj, f, indent=2)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def addresses() -> list[str]:
    """This PC's IPv4 LAN addresses (best effort)."""
    out = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            out.add(info[4][0])
    except OSError:
        pass
    try:  # the address used for outgoing traffic (no packet is sent)
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.0.2.1", 9))
        out.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    return sorted(a for a in out if not a.startswith("127.") and not a.startswith("169.254."))


class SyncListener:
    def __init__(self, data_root: Path, drives_dir: Path):
        self.dir = data_root / "sync"
        self.dir.mkdir(parents=True, exist_ok=True)
        self.state_path = self.dir / "state.json"
        self.drives = drives_dir
        self.lock = threading.RLock()
        self.state = self._load()
        self.windows: dict[str, ReplayWindow] = {}
        self.server: ThreadingHTTPServer | None = None
        self.port = 0
        self.error = ""
        self.sha_cache: dict[str, str] = {}

    # ------------------------------------------------------------------ state
    def _load(self) -> dict:
        try:
            st = json.loads(self.state_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            st = {}
        st.setdefault("id", secrets.token_hex(16))
        st.setdefault("name", f"Laptop ({socket.gethostname()[:24]})")
        st.setdefault("port", PORT)
        st.setdefault("phones", {})
        st.setdefault("pending", None)
        _save_json(self.state_path, st)
        return st

    def _save(self):
        _save_json(self.state_path, self.state)

    def status(self) -> dict:
        with self.lock:
            pend = self.state.get("pending")
            return {
                "running": self.server is not None, "port": self.port or self.state["port"], "error": self.error,
                "addresses": addresses(), "id": self.state["id"], "name": self.state["name"],
                "pending": bool(pend and time.time() < pend["expires"]),
                "phones": [{"id": k, "name": v.get("name", ""), "last_seen": v.get("last_seen", 0),
                            "last_ip": v.get("last_ip", ""), "received": v.get("received", 0)}
                           for k, v in self.state["phones"].items()],
            }

    # ------------------------------------------------------------------ lifecycle
    def start_if_paired(self):
        if self.state["phones"]:
            self.start()

    def start(self) -> bool:
        with self.lock:
            if self.server:
                return True
            tried = [self.state.get("port") or PORT, PORT] + FALLBACK_PORTS + [0]
            seen = []
            for p in tried:
                if p in seen:
                    continue
                seen.append(p)
                try:
                    srv = ExclusiveHTTPServer(("0.0.0.0", p), self._handler())
                except OSError as e:
                    self.error = f"port {p}: {e.strerror or e}"
                    continue
                srv.daemon_threads = True
                self.server, self.port, self.error = srv, srv.server_address[1], ""
                if self.state.get("port") != self.port:
                    self.state["port"] = self.port
                    self._save()
                threading.Thread(target=srv.serve_forever, daemon=True, name="sync-listener").start()
                print(f"Sync listener: port {self.port} on {', '.join(addresses()) or 'this PC'}", flush=True)
                return True
            return False

    def stop(self):
        with self.lock:
            if self.server:
                self.server.shutdown()
                self.server.server_close()
                self.server = None

    # ------------------------------------------------------------------ pairing
    def new_pairing(self) -> dict:
        if not self.start():
            return {"error": f"can't open a sync port ({self.error})"}
        with self.lock:
            key = new_key()
            self.state["pending"] = {"key": key, "expires": time.time() + PAIR_SECONDS}
            self._save()
            link = pair_link(self.state["id"], self.state["name"], key, self.port)
        from .qr import svg
        return {"link": link, "svg": svg(link), "seconds": PAIR_SECONDS, "port": self.port, "addresses": addresses()}

    def cancel_pairing(self):
        with self.lock:
            self.state["pending"] = None
            self._save()

    def unpair(self, phone_id: str) -> bool:
        with self.lock:
            gone = self.state["phones"].pop(phone_id, None) is not None
            self.windows.pop(phone_id, None)
            self._save()
            return gone

    def rename(self, name: str):
        with self.lock:
            self.state["name"] = name.strip()[:40] or self.state["name"]
            self._save()

    # ------------------------------------------------------------------ auth
    def authenticate(self, h, method: str, target: str, body: bytes, ip: str) -> dict | None:
        dev = (h.get("X-Sync-Device") or "").lower()
        try:
            counter = int(h.get("X-Sync-Counter") or "")
        except ValueError:
            return None
        nonce, sig = h.get("X-Sync-Nonce") or "", (h.get("X-Sync-Sig") or "").lower()
        if not ID_RE.match(dev) or not re.fullmatch(r"[0-9a-f]{16,64}", nonce) or not re.fullmatch(r"[0-9a-f]{64}", sig):
            return None

        def ok(key: str) -> bool:
            return secrets.compare_digest(sign(b64url_decode(key), method, target, counter, nonce, body), sig)

        with self.lock:
            ph = self.state["phones"].get(dev)
            if ph is None or not ok(ph["key"]):
                # trust on first use: the pending key from the pairing QR (also re-binds a phone that scanned a
                # new code). A pending key is only usable while the QR is up.
                pend = self.state.get("pending")
                if not pend or time.time() > pend["expires"] or not ok(pend["key"]):
                    return None
                name = urllib.parse.unquote(h.get("X-Sync-Name") or "")
                name = "".join(c for c in name if c.isprintable()).strip()[:40] or (ph or {}).get("name") or f"Phone {dev[:6]}"
                ph = {"key": pend["key"], "name": name, "counter": 0, "paired_at": time.time(), "received": 0}
                self.state["phones"][dev] = ph
                self.state["pending"] = None
                self.windows[dev] = ReplayWindow(0)
            w = self.windows.setdefault(dev, ReplayWindow(ph.get("counter", 0)))
            if not w.fresh(counter):
                return None
            w.accept(counter)
            ph.update(counter=w.highest, last_seen=time.time(), last_ip=ip)
            self._save()  # before answering: an answered request can never be replayed
            return {"id": dev, **ph}

    # ------------------------------------------------------------------ drives
    def _files(self) -> list[Path]:
        if not self.drives.exists():
            return []
        return sorted(p for p in self.drives.glob("*.csv") if NAME_RE.match(p.name))

    def _sha(self, p: Path) -> str:
        st = p.stat()
        key = f"{p.name}|{st.st_size}|{st.st_mtime_ns}"
        h = self.sha_cache.get(key)
        if h is None:
            h = hashlib.sha256(p.read_bytes()).hexdigest()
            self.sha_cache[key] = h
        return h

    def manifest(self) -> dict:
        drives = [{"id": f"{self.state['id']}/{p.name}", "name": p.name, "size": p.stat().st_size,
                   "sha256": self._sha(p)} for p in self._files()]
        return {"device": self.state["id"], "drives": drives, "layouts": [], "tombstones": []}

    def receive(self, name: str, body: bytes, claimed_sha: str, phone: dict, source: str) -> tuple[int, dict]:
        if not NAME_RE.match(name):
            return 400, {"error": "bad drive name"}
        sha = hashlib.sha256(body).hexdigest()
        if claimed_sha.lower() != sha:
            return 400, {"error": "X-Content-SHA256 doesn't match the body"}
        if not body.startswith(b"time,channel,value"):
            return 400, {"error": "not a drive recording"}
        self.drives.mkdir(parents=True, exist_ok=True)
        with self.lock:
            for p in self._files():
                if p.stat().st_size == len(body) and self._sha(p) == sha:
                    return 200, {"saved": p.name, "sha256": sha, "already": True}
            dest = self.drives / name
            if dest.exists():  # same name, different content (another head unit): keep both
                dest = self.drives / f"{dest.stem}-{sha[:8]}.csv"
            tmp = dest.with_suffix(".part")
            with open(tmp, "wb") as f:
                f.write(body)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, dest)
            ph = self.state["phones"].get(phone["id"])
            if ph is not None:
                ph["received"] = ph.get("received", 0) + 1
            index_path = self.dir / "received.json"
            try:
                index = json.loads(index_path.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                index = {}
            index[sha] = {"name": dest.name, "source": source if ID_RE.match(source or "") else "",
                          "phone": phone["id"], "at": time.time()}
            _save_json(index_path, index)
            self._save()
        return 200, {"saved": dest.name, "sha256": sha, "already": False}

    # ------------------------------------------------------------------ HTTP
    def _handler(self):
        lst = self

        class H(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            server_version = "obdsync"
            sys_version = ""

            def log_message(self, *a):
                pass

            def _send(self, code: int, body: bytes, ctype="application/json", extra=None):
                self.send_response(code)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(body)))
                for k, v in (extra or {}).items():
                    self.send_header(k, v)
                self.send_header("Connection", "close")
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(body)
                self._graceful_close()

            def _json(self, code: int, obj):
                self._send(code, json.dumps(obj).encode())

            def _graceful_close(self):
                """Let the phone read everything and close first, so the end of a response is never cut off."""
                try:
                    self.wfile.flush()
                    self.connection.shutdown(socket.SHUT_WR)
                    self.connection.settimeout(3)
                    while self.connection.recv(4096):
                        pass
                except OSError:
                    pass
                self.close_connection = True

            def _body(self) -> bytes | None:
                try:
                    n = int(self.headers.get("Content-Length") or 0)
                except ValueError:
                    return None
                if n < 0 or n > MAX_UPLOAD:
                    return None
                # don't read big bodies from requests that can't be valid
                if n and not all(self.headers.get(h) for h in ("X-Sync-Device", "X-Sync-Counter", "X-Sync-Sig")):
                    return None
                return self.rfile.read(n) if n else b""

            def _auth(self, body: bytes):
                ph = lst.authenticate(self.headers, self.command, self.path, body, self.client_address[0])
                if ph is None:
                    self._json(401, {"error": "unauthorized"})
                return ph

            def do_GET(self):
                ph = self._auth(b"")
                if ph is None:
                    return
                path = self.path.split("?")[0]
                if path == "/sync/v1/hello":
                    free = shutil.disk_usage(lst.dir).free
                    return self._json(200, {"id": lst.state["id"], "name": lst.state["name"], "role": "laptop",
                                            "protocol": PROTOCOL, "free": free,
                                            "you": {"id": ph["id"], "name": ph.get("name", "")}})
                if path == "/sync/v1/manifest":
                    return self._json(200, lst.manifest())
                if path.startswith("/sync/v1/drives/"):
                    name = urllib.parse.unquote(path[len("/sync/v1/drives/"):])
                    p = next((f for f in lst._files() if f.name == name), None) if NAME_RE.match(name) else None
                    if p is None:
                        return self._json(404, {"error": "no such drive"})
                    data = p.read_bytes()
                    m = re.fullmatch(r"bytes=(\d+)-", self.headers.get("Range") or "")
                    start = int(m.group(1)) if m else 0
                    if start > len(data):
                        return self._json(416, {"error": "range past end"})
                    extra = {"X-Content-SHA256": lst._sha(p), "Accept-Ranges": "bytes"}
                    if start:
                        extra["Content-Range"] = f"bytes {start}-{len(data) - 1}/{len(data)}"
                    return self._send(206 if start else 200, data[start:], "text/csv", extra)
                return self._json(404, {"error": "not found"})

            def do_PUT(self):
                body = self._body()
                if body is None:
                    return self._json(400, {"error": "bad or too large body"})
                ph = self._auth(body)
                if ph is None:
                    return
                u = urllib.parse.urlparse(self.path)
                if not u.path.startswith("/sync/v1/drives/"):
                    return self._json(404, {"error": "not found"})
                name = urllib.parse.unquote(u.path[len("/sync/v1/drives/"):])
                source = (urllib.parse.parse_qs(u.query).get("source") or [""])[0]
                code, obj = lst.receive(name, body, self.headers.get("X-Content-SHA256") or "", ph, source)
                return self._json(code, obj)

            def do_POST(self):
                self._json(405, {"error": "method not allowed"})

            do_DELETE = do_POST

        return H
