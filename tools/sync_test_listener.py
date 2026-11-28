"""Test listener for the phone side of sync: serves a folder of drive CSVs with the head unit's protocol.

    python tools/sync_test_listener.py --dir some/drives --port 28791 [--drop-after 50000] [--corrupt-once NAME]

Prints an obdsync://pair link (open it on the phone, e.g. `adb shell am start -a android.intent.action.VIEW -d
'<link>'`). Same rules as the head unit: signed requests, replay window, trust-on-first-use binding, bare 401s.
--drop-after cuts the first download of each file after N bytes (tests resume); --corrupt-once flips a byte in
the first full download of NAME (tests the sha256 check).
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import re
import secrets
import socket
import sys
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from sync_client import b64url_decode, sign  # noqa: E402

NAME = re.compile(r"^[A-Za-z0-9_.-]{1,80}\.csv$")


class State:
    def __init__(self, folder: Path, drop_after: int, corrupt: str | None):
        self.dir = folder
        self.id = secrets.token_hex(16)
        self.key = base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode()
        self.pending = self.key
        self.phones: dict[str, dict] = {}   # id -> {key, highest, bits, name}
        self.lock = threading.Lock()
        self.drop_after, self.corrupt = drop_after, corrupt
        self.dropped: set[str] = set()
        self.corrupted = False
        self.log: list[str] = []

    def note(self, s: str):
        self.log.append(s)
        print(s, flush=True)

    def auth(self, h, method, target, body) -> dict | None:
        dev = (h.get("X-Sync-Device") or "").lower()
        try:
            counter = int(h.get("X-Sync-Counter") or "")
        except ValueError:
            return None
        nonce, sig = h.get("X-Sync-Nonce") or "", (h.get("X-Sync-Sig") or "").lower()
        if not re.fullmatch(r"[0-9a-f]{32}", dev) or not re.fullmatch(r"[0-9a-f]{16,64}", nonce):
            return None

        def ok(key):
            return secrets.compare_digest(sign(b64url_decode(key), method, target, counter, nonce, body), sig)

        with self.lock:
            ph = self.phones.get(dev)
            if ph is None or not ok(ph["key"]):
                if not self.pending or not ok(self.pending):
                    return None
                ph = {"key": self.pending, "highest": 0, "bits": 0,
                      "name": urllib.parse.unquote(h.get("X-Sync-Name") or "phone")}
                self.phones[dev] = ph
                self.pending = None
                self.note(f"bound phone {dev[:8]} ({ph['name']})")
            hi, bits = ph["highest"], ph["bits"]
            if counter <= 0 or (counter <= hi and (hi - counter >= 64 or bits >> (hi - counter) & 1)):
                return None
            if counter > hi:
                s = counter - hi
                ph["bits"] = ((bits << s) | 1) & ((1 << 64) - 1) if s < 64 else 1
                ph["highest"] = counter
            else:
                ph["bits"] = bits | (1 << (hi - counter))
            return ph


def make_handler(st: State):
    class H(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):
            pass

        def send(self, code, body: bytes, ctype="application/json", extra=None):
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            for k, v in (extra or {}).items():
                self.send_header(k, v)
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)
            self.graceful_close()

        def graceful_close(self):
            """Stop sending, let the client read everything and close first. Hanging up straight away can lose
            the last bytes of the response (seen through the Android emulator's network)."""
            try:
                self.wfile.flush()
                self.connection.shutdown(socket.SHUT_WR)
                self.connection.settimeout(3)
                while self.connection.recv(4096):
                    pass
            except OSError:
                pass
            self.close_connection = True

        def do_GET(self):
            ph = st.auth(self.headers, "GET", self.path, b"")
            if ph is None:
                st.note(f"401 {self.path}")
                return self.send(401, b'{"error":"unauthorized"}')
            path = self.path.split("?")[0]
            st.note(f"200 {path} {self.headers.get('Range') or ''}".strip())
            if path == "/sync/v1/hello":
                return self.send(200, json.dumps({"id": st.id, "name": "PC test listener", "role": "headunit",
                                                  "protocol": 1}).encode())
            files = sorted(f for f in st.dir.glob("*.csv") if NAME.match(f.name))
            if path == "/sync/v1/manifest":
                return self.send(200, json.dumps({"device": st.id, "layouts": [], "tombstones": [], "drives": [
                    {"id": f"{st.id}/{f.name}", "name": f.name, "size": f.stat().st_size,
                     "sha256": hashlib.sha256(f.read_bytes()).hexdigest()} for f in files]}).encode())
            if path.startswith("/sync/v1/drives/"):
                name = urllib.parse.unquote(path[len("/sync/v1/drives/"):])
                f = next((x for x in files if x.name == name), None)
                if f is None:
                    return self.send(404, b'{"error":"no such drive"}')
                data = f.read_bytes()
                sha = hashlib.sha256(data).hexdigest()
                m = re.fullmatch(r"bytes=(\d+)-", self.headers.get("Range") or "")
                start = int(m.group(1)) if m else 0
                if start > len(data):
                    return self.send(416, b'{"error":"range past end"}')
                part = data[start:]
                if st.corrupt == name and not st.corrupted and start == 0:
                    st.corrupted = True
                    part = bytes([part[0] ^ 0xFF]) + part[1:]
                    st.note(f"corrupted {name} on purpose")
                extra = {"X-Content-SHA256": sha, "Accept-Ranges": "bytes"}
                code = 200
                if start:
                    code = 206
                    extra["Content-Range"] = f"bytes {start}-{len(data) - 1}/{len(data)}"
                if st.drop_after and name not in st.dropped and len(part) > st.drop_after:
                    st.dropped.add(name)  # promise the whole body, send only part of it, then hang up
                    st.note(f"dropping {name} after {st.drop_after} bytes on purpose")
                    self.send_response(code)
                    self.send_header("Content-Type", "text/csv")
                    self.send_header("Content-Length", str(len(part)))
                    for k, v in extra.items():
                        self.send_header(k, v)
                    self.end_headers()
                    self.wfile.write(part[:st.drop_after])
                    self.wfile.flush()
                    self.close_connection = True
                    self.connection.shutdown(2)
                    return
                return self.send(code, part, "text/csv", extra)
            return self.send(404, b'{"error":"not found"}')

    return H


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dir", type=Path, required=True)
    ap.add_argument("--port", type=int, default=28791)
    ap.add_argument("--host", default="0.0.0.0", help="127.0.0.1 is enough for the emulator (it reaches the PC as 10.0.2.2)")
    ap.add_argument("--drop-after", type=int, default=0)
    ap.add_argument("--corrupt-once")
    ap.add_argument("--link-file", type=Path, help="write the pairing link here instead of printing the key")
    a = ap.parse_args(argv)
    st = State(a.dir, a.drop_after, a.corrupt_once)
    srv = ThreadingHTTPServer((a.host, a.port), make_handler(st))
    link = f"obdsync://pair?v=1&id={st.id}&name=PC%20test%20listener&key={st.key}&port={a.port}"
    if a.link_file:
        a.link_file.write_text(link)
        print(f"listening on {a.port}; pairing link written to {a.link_file}", flush=True)
    else:
        print(f"listening on {a.port}\n{link}", flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
