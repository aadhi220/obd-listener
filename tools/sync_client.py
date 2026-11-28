"""Phone-side sync client for testing listeners (head unit now, laptop later) from a PC.

Implements the signed requests from docs/SYNC_DESIGN.md exactly as the phone app will, keeping its own phone
id, pairing keys and counters in a state file.

    python tools/sync_client.py pair "obdsync://pair?v=1&id=...&key=...&port=8790" --host 192.168.1.50
    python tools/sync_client.py hello
    python tools/sync_client.py manifest
    python tools/sync_client.py get drive-20261124-020946.csv -o out.csv
    python tools/sync_client.py check      # protocol and security checks against the listener

The state file (default: ./sync-client-state.json) holds pairing keys: keep it private.
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import http.client
import json
import os
import secrets
import sys
import urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from obddash.syncproto import PROTOCOL, b64url_decode, sign  # noqa: E402  (one implementation for all tools)


def parse_link(link: str) -> dict:
    u = urllib.parse.urlparse(link)
    if u.scheme != "obdsync" or u.netloc != "pair":
        raise ValueError("not an obdsync://pair link")
    q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items()}
    if q.get("v") != str(PROTOCOL):
        raise ValueError(f"unsupported pairing version {q.get('v')}")
    key = b64url_decode(q["key"])
    if len(key) != 32 or len(q["id"]) != 32:
        raise ValueError("bad id or key in link")
    return {"id": q["id"], "name": q.get("name", ""), "key": q["key"], "port": int(q.get("port", 8790))}


class Client:
    def __init__(self, state_path: Path):
        self.path = state_path
        self.state = json.loads(state_path.read_text()) if state_path.exists() else {}
        self.state.setdefault("phone_id", secrets.token_hex(16))
        self.state.setdefault("name", "PC test phone")
        self.state.setdefault("peers", {})

    def save(self):
        self.path.write_text(json.dumps(self.state, indent=2))
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass

    def pair(self, link: str, host: str, port: int | None = None):
        p = parse_link(link)
        p.update(host=host, counter=0)
        if port:  # e.g. an adb forward to an emulator
            p["port"] = port
        self.state["peers"][p["id"]] = p
        self.save()
        return p

    def peer(self, pid: str | None = None) -> dict:
        peers = self.state["peers"]
        if not peers:
            raise SystemExit("not paired: run `pair <link> --host <ip>` first")
        return peers[pid] if pid else next(iter(peers.values()))

    def request(self, method: str, target: str, body: bytes = b"", peer: dict | None = None, headers: dict | None = None,
                counter: int | None = None, nonce: str | None = None, key: bytes | None = None, device: str | None = None,
                sig: str | None = None, keep_counter: bool = False):
        """Signed request. The overrides exist for the security checks (replays, forged signatures, ...)."""
        p = peer or self.peer()
        if counter is None:
            counter = p["counter"] + 1
            if not keep_counter:
                p["counter"] = counter
                self.save()
        nonce = nonce or secrets.token_hex(16)
        key = key if key is not None else b64url_decode(p["key"])
        h = {
            "X-Sync-Device": device or self.state["phone_id"],
            "X-Sync-Counter": str(counter),
            "X-Sync-Nonce": nonce,
            "X-Sync-Sig": sig or sign(key, method, target, counter, nonce, body),
            "X-Sync-Name": urllib.parse.quote(self.state["name"]),
        }
        h.update(headers or {})
        c = http.client.HTTPConnection(p["host"], p["port"], timeout=20)
        c.request(method, target, body=body or None, headers=h)
        r = c.getresponse()
        data = r.read()
        c.close()
        return r.status, dict(r.getheaders()), data, {"counter": counter, "nonce": nonce, "sig": h["X-Sync-Sig"]}

    def get_json(self, target: str):
        st, _, data, _ = self.request("GET", target)
        return st, (json.loads(data) if data else None)

    def download(self, name: str, out: Path, start: int = 0):
        target = "/sync/v1/drives/" + urllib.parse.quote(name)
        st, hd, data, _ = self.request("GET", target, headers={"Range": f"bytes={start}-"} if start else None)
        if st not in (200, 206):
            raise SystemExit(f"HTTP {st}: {data[:200]!r}")
        mode = "ab" if start else "wb"
        with open(out, mode) as f:
            f.write(data)
        got = hashlib.sha256(out.read_bytes()).hexdigest()
        want = {k.lower(): v for k, v in hd.items()}.get("x-content-sha256")
        return st, got == want, got

    def upload(self, path: Path, source: str = "", name: str | None = None, sha: str | None = None, body: bytes | None = None):
        """PUT a drive to a laptop listener, as the phone does."""
        data = path.read_bytes() if body is None else body
        target = "/sync/v1/drives/" + urllib.parse.quote(name or path.name) + (f"?source={source}" if source else "")
        st, _, resp, _ = self.request("PUT", target, body=data,
                                      headers={"X-Content-SHA256": sha or hashlib.sha256(data).hexdigest(),
                                               "Content-Type": "text/csv"})
        return st, (json.loads(resp) if resp else None)


def check_laptop(cl: Client, work: Path, drives: list[Path]) -> bool:
    """Upload checks for a laptop listener, then the common protocol checks."""
    results = []

    def ok(name, cond, detail=""):
        results.append(cond)
        print(f"  {'PASS' if cond else 'FAIL'}  {name}{'  ' + detail if detail else ''}")

    st, hello = cl.get_json("/sync/v1/hello")
    ok("hello is accepted (binds the pairing code)", st == 200 and hello.get("role") == "laptop", f"HTTP {st}, role {hello and hello.get('role')}")
    if st != 200:
        return False
    src = secrets.token_hex(16)
    first = drives[0]
    st, j = cl.upload(first, src)
    ok("a drive uploads", st == 200 and j.get("already") is False, f"HTTP {st} {j}")
    st, j = cl.upload(first, src)
    ok("the same drive again is recognised", st == 200 and j.get("already") is True, f"HTTP {st}")
    st, j = cl.upload(first, src, name="drive-sha-mismatch.csv", sha="0" * 64)
    ok("a body that doesn't match its sha256 is refused", st == 400, f"HTTP {st} {j}")
    st, j = cl.upload(first, src, name="not-a-drive.csv", body=b"hello,world\n1,2\n")
    ok("a file that isn't a recording is refused", st == 400, f"HTTP {st} {j}")
    st, j = cl.upload(first, src, name="../escape.csv")
    ok("a path in the name is refused", st in (400, 404), f"HTTP {st}")
    changed = first.read_bytes() + b"2026-01-01T00:00:00.000,rpm,800\n"
    st, j = cl.upload(first, src, body=changed)
    ok("same name, different content is kept separately", st == 200 and j.get("saved") != first.name, f"saved as {j and j.get('saved')}")
    for d in drives[1:]:
        cl.upload(d, src)
    st, man = cl.get_json("/sync/v1/manifest")
    shas = {d["sha256"] for d in man["drives"]}
    ok("the manifest confirms every uploaded drive", all(hashlib.sha256(d.read_bytes()).hexdigest() in shas for d in drives),
       f"{len(man['drives'])} drives listed")
    st, *_ = cl.request("PUT", "/sync/v1/drives/x.csv", body=b"time,channel,value\n", key=secrets.token_bytes(32))
    ok("an upload with a wrong key is refused", st == 401, f"HTTP {st}")
    print(f"\n{sum(results)}/{len(results)} upload checks passed\n")
    return all(results) & check(cl, work)


# ---------------------------------------------------------------------------- checks
def check(cl: Client, work: Path) -> bool:
    """Runs protocol and security checks; returns True when all pass. Needs the client paired already."""
    results = []

    def ok(name, cond, detail=""):
        results.append(cond)
        print(f"  {'PASS' if cond else 'FAIL'}  {name}{'  ' + detail if detail else ''}")

    p = cl.peer()
    # an outsider with a random key must not be able to claim the pending pairing code
    st, *_ = cl.request("GET", "/sync/v1/hello", device=secrets.token_hex(16), key=secrets.token_bytes(32), keep_counter=True)
    ok("a stranger can't claim the pairing code", st == 401, f"HTTP {st}")
    st, hello = cl.get_json("/sync/v1/hello")
    ok("hello is accepted (binds the pairing code)", st == 200 and hello and hello.get("id") == p["id"], f"HTTP {st}")
    if st != 200:
        return False
    ok("hello names this phone", hello["you"]["id"] == cl.state["phone_id"])
    st, man = cl.get_json("/sync/v1/manifest")
    ok("manifest lists drives", st == 200 and isinstance(man.get("drives"), list), f"{len(man.get('drives', []))} drives")
    drives = sorted(man["drives"], key=lambda d: d["size"])
    if drives:
        d = drives[-1]
        out = work / d["name"]
        st, good, h = cl.download(d["name"], out)
        ok("full download matches the manifest sha256", st == 200 and good and h == d["sha256"], f"{d['size']} bytes")
        half = d["size"] // 2
        out2 = work / ("resume-" + d["name"])
        out2.write_bytes(out.read_bytes()[:half])
        st, good, h = cl.download(d["name"], out2, start=half)
        ok("resumed download (Range) completes the file", st == 206 and good and h == d["sha256"], f"from byte {half}")
        st, _, _, _ = cl.request("GET", "/sync/v1/drives/..%2Fsettings.xml")
        ok("path traversal is refused", st == 404, f"HTTP {st}")

    # replay: the exact same request again
    st1, _, _, used = cl.request("GET", "/sync/v1/hello")
    st2, _, body, _ = cl.request("GET", "/sync/v1/hello", counter=used["counter"], nonce=used["nonce"], sig=used["sig"])
    ok("a replayed request is refused", st1 == 200 and st2 == 401, f"HTTP {st2} {body[:40]!r}")
    # out of order inside the window: skip two counters, then use the skipped ones once each
    base = p["counter"]
    st_hi, *_ = cl.request("GET", "/sync/v1/hello", counter=base + 3, keep_counter=True)
    st_a, *_ = cl.request("GET", "/sync/v1/hello", counter=base + 1, keep_counter=True)
    st_b, *_ = cl.request("GET", "/sync/v1/hello", counter=base + 2, keep_counter=True)
    st_a2, *_ = cl.request("GET", "/sync/v1/hello", counter=base + 1, keep_counter=True)
    p["counter"] = base + 3
    cl.save()
    ok("out-of-order counters inside the window work once", (st_hi, st_a, st_b, st_a2) == (200, 200, 200, 401),
       str((st_hi, st_a, st_b, st_a2)))
    hi = p["counter"] + 100  # jump ahead, then try a never-used counter that has fallen out of the 64 window
    st_jump, *_ = cl.request("GET", "/sync/v1/hello", counter=hi, keep_counter=True)
    p["counter"] = hi
    cl.save()
    st, *_ = cl.request("GET", "/sync/v1/hello", counter=hi - 70, keep_counter=True)
    ok("an unused counter older than the window is refused", st_jump == 200 and st == 401, f"HTTP {st}")
    st, *_ = cl.request("GET", "/sync/v1/hello", key=secrets.token_bytes(32))
    ok("a wrong key is refused", st == 401, f"HTTP {st}")
    st, *_ = cl.request("GET", "/sync/v1/hello", sig="0" * 64)
    ok("a forged signature is refused", st == 401, f"HTTP {st}")
    st, *_ = cl.request("GET", "/sync/v1/hello", device=secrets.token_hex(16))
    ok("an unknown device is refused", st == 401, f"HTTP {st}")
    # tampering: sign one path, send another
    c = p["counter"] + 1
    p["counter"] = c
    cl.save()
    n = secrets.token_hex(16)
    good_sig = sign(b64url_decode(p["key"]), "GET", "/sync/v1/hello", c, n, b"")
    st, *_ = cl.request("GET", "/sync/v1/manifest", counter=c, nonce=n, sig=good_sig)
    ok("a signature for another path is refused", st == 401, f"HTTP {st}")
    st, hd, body, _ = cl.request("GET", "/sync/v1/hello", device="nothex")
    ok("401s say nothing about why", st == 401 and json.loads(body) == {"error": "unauthorized"}, body.decode()[:60])
    st, *_ = cl.request("POST", "/sync/v1/hello", body=b"{}")
    ok("writes are not accepted yet", st == 405, f"HTTP {st}")
    print(f"\n{sum(results)}/{len(results)} checks passed")
    return all(results)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--state", type=Path, default=Path("sync-client-state.json"))
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("pair"); s.add_argument("link"); s.add_argument("--host", required=True); s.add_argument("--port", type=int)
    sub.add_parser("hello"); sub.add_parser("manifest")
    s = sub.add_parser("get"); s.add_argument("name"); s.add_argument("-o", type=Path)
    s = sub.add_parser("check"); s.add_argument("--work", type=Path, default=Path("sync-check"))
    s = sub.add_parser("put"); s.add_argument("files", type=Path, nargs="+"); s.add_argument("--source", default="")
    s = sub.add_parser("check-laptop"); s.add_argument("drives", type=Path, nargs="+")
    s.add_argument("--work", type=Path, default=Path("sync-check"))
    a = ap.parse_args(argv)
    cl = Client(a.state)
    if a.cmd == "pair":
        p = cl.pair(a.link, a.host, a.port)
        print(f"paired with {p['name']} ({p['id'][:8]}) at {a.host}:{p['port']}; the listener binds on the first request")
    elif a.cmd in ("hello", "manifest"):
        st, j = cl.get_json(f"/sync/v1/{a.cmd}")
        print(f"HTTP {st}")
        print(json.dumps(j, indent=2))
    elif a.cmd == "get":
        st, good, h = cl.download(a.name, a.o or Path(a.name))
        print(f"HTTP {st}, sha256 {'OK' if good else 'MISMATCH'} {h}")
    elif a.cmd == "check":
        a.work.mkdir(parents=True, exist_ok=True)
        sys.exit(0 if check(cl, a.work) else 1)
    elif a.cmd == "put":
        for f in a.files:
            st, j = cl.upload(f, a.source)
            print(f"{f.name}: HTTP {st} {j}")
    elif a.cmd == "check-laptop":
        a.work.mkdir(parents=True, exist_ok=True)
        sys.exit(0 if check_laptop(cl, a.work, a.drives) else 1)


if __name__ == "__main__":
    main()
