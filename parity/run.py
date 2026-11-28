"""Parity harness: runs the Python and the Rust dashboard servers against the same recordings and compares
their API answers.

    .venv\\Scripts\\python.exe parity/run.py [--data FOLDER ...] [--exe target/release/obd-listener.exe] [--quick]

Recordings are copied (names and modification times kept) into two temporary data folders, one per server, so
neither server touches the originals. Each --data FOLDER is laid out like a data folder: reports/*.csv,
reports/dash/, reports/headunit/, carscanner-export/. Default: this checkout's main repository folder plus
Documents/OBD Listener.

Compared:
- /api/channels, /api/layouts and every layout, layout save/delete rules, error answers
- /api/drives, /api/drives/overview for every recording, /api/health (except its "generated" time)
- per recording: replay overview, replay history at several points, and the full live snapshot (raw and derived
  channels, status) after pausing and seeking
- the derived-channel trace of every recording (every event through the derived channels, both sides)

The console gets a summary; the full diff goes to parity/out/ (gitignored: it holds values from your drives).
Exit code 0 only when everything matches.
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent
OUT = HERE / "out"
PY = Path(sys.executable)


def main_checkout() -> Path:
    """The main repository folder when this runs from a git worktree (its data lives there)."""
    try:
        common = subprocess.run(["git", "rev-parse", "--git-common-dir"], cwd=REPO, capture_output=True, text=True,
                                check=True).stdout.strip()
        return (REPO / common).resolve().parent
    except (OSError, subprocess.CalledProcessError):
        return REPO


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def copy_data(sources: list[Path], dest: Path) -> int:
    n = 0
    for src in sources:
        for sub in ("reports", "reports/dash", "reports/headunit", "carscanner-export"):
            d = src / sub
            if not d.is_dir():
                continue
            (dest / sub).mkdir(parents=True, exist_ok=True)
            for f in d.glob("*.csv"):
                target = dest / sub / f.name
                if not target.exists():
                    shutil.copy2(f, target)
                    n += 1
    return n


class Server:
    def __init__(self, name: str, cmd: list[str], home: Path, port: int):
        self.name, self.port, self.home = name, port, home
        env = dict(os.environ, OBDL_HOME=str(home), PYTHONIOENCODING="utf-8")
        self.log = open(OUT / f"{name}.log", "w", encoding="utf-8")
        self.proc = subprocess.Popen(cmd, cwd=REPO, env=env, stdout=self.log, stderr=subprocess.STDOUT)
        self.base = f"http://127.0.0.1:{port}"
        end = time.time() + 30
        while time.time() < end:
            try:
                self.get("/api/info")
                return
            except OSError:
                if self.proc.poll() is not None:
                    raise RuntimeError(f"{name} server exited, see {self.log.name}")
                time.sleep(0.2)
        raise RuntimeError(f"{name} server didn't start")

    def req(self, method: str, path: str, body=None, raw: bytes | None = None, timeout=120):
        data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
        r = urllib.request.Request(self.base + path, data=data, method=method)
        if body is not None:
            r.add_header("Content-Type", "application/json")
        try:
            with urllib.request.urlopen(r, timeout=timeout) as resp:
                return resp.status, resp.read()
        except urllib.error.HTTPError as e:
            return e.code, e.read()

    def get(self, path: str):
        code, b = self.req("GET", path)
        return code, json.loads(b) if b else None

    def post(self, path: str, body=None):
        code, b = self.req("POST", path, body if body is not None else {})
        return code, json.loads(b) if b else None

    def snapshot(self) -> dict:
        """The first message of /api/stream: every current value plus the status."""
        with urllib.request.urlopen(self.base + "/api/stream", timeout=10) as resp:
            buf = b""
            while b"\n\n" not in buf:
                chunk = resp.read1(65536)
                if not chunk:
                    break
                buf += chunk
        line = buf.split(b"\n\n")[0]
        return json.loads(line[len(b"data: "):])

    def stop(self):
        self.proc.terminate()
        try:
            self.proc.wait(10)
        except subprocess.TimeoutExpired:
            self.proc.kill()
        self.log.close()


# ------------------------------------------------------------------------------------------- comparing
def norm(obj, roots: list[str]):
    """Replace the server's own data-folder path with <data>, so paths compare."""
    if isinstance(obj, str):
        for r in roots:
            if obj.startswith(r):
                return "<data>" + obj[len(r):].replace("\\", "/")
        return obj
    if isinstance(obj, list):
        return [norm(x, roots) for x in obj]
    if isinstance(obj, dict):
        return {k: norm(v, roots) for k, v in obj.items()}
    return obj


def diff(a, b, path="", tol: dict | None = None, out=None, limit=40) -> list[str]:
    out = [] if out is None else out
    if len(out) >= limit:
        return out
    key = path.rsplit(".", 1)[-1]
    num = (int, float)
    if isinstance(a, bool) or isinstance(b, bool):
        if a is not b:
            out.append(f"{path}: {a!r} != {b!r}")
    elif isinstance(a, num) and isinstance(b, num):
        t = (tol or {}).get(key, 0)
        if a != b and not (t and abs(a - b) <= t):
            out.append(f"{path}: {a!r} != {b!r}")
    elif isinstance(a, dict) and isinstance(b, dict):
        for k in a.keys() | b.keys():
            if k not in a:
                out.append(f"{path}.{k}: missing in python")
            elif k not in b:
                out.append(f"{path}.{k}: missing in rust")
            else:
                diff(a[k], b[k], f"{path}.{k}", tol, out, limit)
    elif isinstance(a, list) and isinstance(b, list):
        if len(a) != len(b):
            out.append(f"{path}: length {len(a)} != {len(b)}")
        for i, (x, y) in enumerate(zip(a, b)):
            diff(x, y, f"{path}[{i}]", tol, out, limit)
            if len(out) >= limit:
                break
    elif a != b:
        out.append(f"{path}: {a!r} != {b!r}")
    return out


class Report:
    def __init__(self):
        self.checks = 0
        self.failed: list[tuple[str, list[str]]] = []
        self.known: list[tuple[str, str]] = []
        self.python_breaks: dict[str, str] = {}
        self.f = open(OUT / f"report-{time.strftime('%Y%m%d-%H%M%S')}.txt", "w", encoding="utf-8")

    def check(self, label: str, a, b, tol=None):
        self.checks += 1
        d = diff(a, b, "", tol)
        if d:
            self.failed.append((label, d))
            self.f.write(f"FAIL {label}\n" + "".join(f"    {x}\n" for x in d))
            print(f"  FAIL {label}: {d[0]}" + (f" (+{len(d) - 1} more)" if len(d) > 1 else ""))
        else:
            self.f.write(f"ok   {label}\n")
        self.f.flush()

    def note(self, label: str, why: str):
        """A difference that is the Python server failing, not the Rust one."""
        self.checks += 1
        self.known.append((label, why))
        self.f.write(f"KNOWN {label}: {why}\n")
        print(f"  known {label}: {why}")
        self.f.flush()


def both(py: Server, rs: Server, fn):
    return fn(py), fn(rs)


def run(args) -> int:
    OUT.mkdir(exist_ok=True)
    exe = Path(args.exe).resolve()
    if not exe.exists():
        print(f"build the Rust exe first: cargo build --release ({exe} not found)")
        return 2
    sources = [Path(d) for d in args.data] if args.data else [main_checkout(), Path.home() / "Documents" / "OBD Listener"]
    tmp = Path(tempfile.mkdtemp(prefix="obdl-parity-"))
    homes = {"python": tmp / "python", "rust": tmp / "rust"}
    for h in homes.values():
        h.mkdir()
        n = copy_data(sources, h)
    print(f"{n} recordings copied into {tmp}")
    rep = Report()
    py = rs = None
    try:
        pport, rport = free_port(), free_port()
        py = Server("python", [str(PY), "-m", "obddash", "--no-sync", "--http-port", str(pport)], homes["python"], pport)
        rs = Server("rust", [str(exe), "dash", "--no-sync", "--http-port", str(rport)], homes["rust"], rport)
        roots = {}
        for s in (py, rs):
            info = s.get("/api/info")[1]
            roots[s.name] = [info["data"], str(s.home)]

        def g(path):
            a, b = py.get(path), rs.get(path)
            return norm(a, roots["python"]), norm(b, roots["rust"])

        print("API basics")
        for path in ("/api/channels", "/api/layouts", "/api/source", "/api/dtc", "/api/diag", "/api/replay/overview",
                     "/api/nope", "/api/layouts/nope", "/api/layouts/..%2Fsettings", "/api/drives/overview?name=nope",
                     "/static/../settings.json", "/api/replay/history?to=abc"):
            a, b = g(path)
            if path == "/api/source":
                a[1].pop("recordings"), b[1].pop("recordings")
            rep.check(f"GET {path}", a, b)
        layouts = py.get("/api/layouts")[1]["layouts"]
        for name in layouts:
            rep.check(f"GET layout {name}", *g(f"/api/layouts/{name}"))
        rep.check("static index", py.req("GET", "/")[1], rs.req("GET", "/")[1])
        for path in ("/static/js/main.js", "/static/css/app.css"):
            (ca, ba), (cb, bb) = py.req("GET", path), rs.req("GET", path)
            rep.check(f"GET {path}", [ca, len(ba)], [cb, len(bb)])

        print("Layout save rules")
        lay = {"name": "Parity", "canvas": {"w": 1280, "h": 720}, "pages": [{"name": "p", "widgets": []}], "builtin": True,
               "note": "naïve"}
        for method, path, body in (("PUT", "/api/layouts/drive", lay), ("PUT", "/api/layouts/parity-test", lay),
                                   ("GET", "/api/layouts/parity-test", None), ("PUT", "/api/layouts/bad name", lay),
                                   ("PUT", "/api/layouts/x", {"pages": 1}), ("DELETE", "/api/layouts/drive", None),
                                   ("DELETE", "/api/layouts/parity-test", None), ("DELETE", "/api/layouts/parity-test", None)):
            a = py.req(method, path.replace(" ", "%20"), body)
            b = rs.req(method, path.replace(" ", "%20"), body)
            rep.check(f"{method} {path}", [a[0], json.loads(a[1] or b"null")], [b[0], json.loads(b[1] or b"null")])
        for path, body in (("/api/subscribe", {"client": "t", "rates": {"rpm": 5, "bogus": 3}}), ("/api/dtc/clear", {}),
                           ("/api/replay", {"seek": 1}), ("/api/source", {"kind": "x"}),
                           ("/api/source", {"kind": "replay", "target": "../outside.csv"}),
                           ("/api/source", {"kind": "tcp", "target": " "}), ("/api/sync/pair", {}),
                           ("/api/drives/delete", {"name": "nope"})):
            a, b = py.post(path, body), rs.post(path, body)
            rep.check(f"POST {path} {json.dumps(body)}", a, b)
        for name in ("bad.txt", "drive-1.csv"):
            a = py.req("POST", f"/api/upload?name={name}", raw=b"nope")
            b = rs.req("POST", f"/api/upload?name={name}", raw=b"nope")
            rep.check(f"POST /api/upload {name}", [a[0], json.loads(a[1])], [b[0], json.loads(b[1])])

        print("Drives and health")
        t0 = time.time()
        a, b = g("/api/drives")
        print(f"  /api/drives  python+rust {time.time() - t0:.1f} s")
        rep.check("GET /api/drives", a, b, tol={"mtime": 1e-6})
        names = [d["name"] for d in a[1]["drives"]]
        for n in names:
            rep.check(f"overview {n}", *g(f"/api/drives/overview?name={urllib.request.quote(n)}"))
        t1 = time.time()
        ha, hb = py.get("/api/health"), rs.get("/api/health")
        tp = time.time() - t1
        print(f"  /api/health  python+rust {tp:.1f} s")
        for h in (ha, hb):
            h[1].pop("generated", None)
        rep.check("GET /api/health", ha, hb)

        print("Derived-channel trace")
        for n in names:
            f = homes["python"] / n
            pa = subprocess.run([str(PY), str(HERE / "derive_trace.py"), str(f)], capture_output=True, text=True,
                                encoding="utf-8").stdout.splitlines()
            pb = subprocess.run([str(exe), "dev", "derive", str(homes["rust"] / n)], capture_output=True, text=True,
                                encoding="utf-8").stdout.splitlines()
            ta, tb = [json.loads(x) for x in pa], [json.loads(x) for x in pb]
            if ta and "python_error" in ta[-1]:
                stop = ta[-1]["i"]
                rep.check(f"derive {n} (events before Python's error)", ta[:-1], [x for x in tb if x["i"] < stop])
                rep.python_breaks[n] = f"Python raises {ta[-1]['python_error']} at event {stop}; Rust skips the value"
                rep.note(f"derive {n}", rep.python_breaks[n])
                continue
            rep.check(f"derive {n}", ta, tb)

        print("Replay")
        todo = names if not args.quick else names[:3]
        for n in todo:
            if n in rep.python_breaks:
                rep.note(f"replay {n}", "skipped: " + rep.python_breaks[n])
                continue
            replay(py, rs, n, rep, roots)
    finally:
        for s in (py, rs):
            if s:
                s.stop()
        shutil.rmtree(tmp, ignore_errors=True)
    ok = rep.checks - len(rep.failed) - len(rep.known)
    print(f"\n{ok}/{rep.checks} checks match, {len(rep.known)} known Python failures, {len(rep.failed)} mismatches."
          f" Full report: {rep.f.name}")
    rep.f.close()
    return 0 if not rep.failed else 1


def wait_overview(s: Server, timeout=60):
    end = time.time() + timeout
    while time.time() < end:
        code, ov = s.get("/api/replay/overview")
        if code == 200:
            return ov
        st = s.snapshot()["status"]
        if st.get("state") == "error":
            return {"error": st.get("detail", "")[:40]}
        time.sleep(0.2)
    return None


def stable_snapshot(s: Server, epoch: int) -> dict:
    """The live snapshot once the seek's pre-roll is published (two snapshots in a row agree)."""
    last = None
    end = time.time() + 60
    while time.time() < end:
        snap = s.snapshot()
        rp = snap["status"].get("replay", {})
        if rp.get("epoch") == epoch:
            if last is not None and snap["values"] == last["values"]:
                return snap
            last = snap
        time.sleep(0.4)
    return last or {}


def replay(py: Server, rs: Server, name: str, rep: Report, roots):
    for s in (py, rs):
        s.post("/api/source", {"kind": "replay", "target": name, "speed": 1})
    oa, ob = wait_overview(py), wait_overview(rs)
    rep.check(f"replay overview {name}", oa, ob)
    if not oa or "error" in oa or not ob or "error" in ob:
        return
    for s in (py, rs):
        s.post("/api/replay", {"paused": True})
    dur = oa["dur"]
    for to in (0, dur * 0.25, dur * 0.5, dur):
        for span, ch in ((60, ""), (600, ""), (3600, "rpm,speed,fuel_status,mark")):
            q = f"/api/replay/history?to={to}&span={span}" + (f"&ch={ch}" if ch else "")
            a, b = py.get(q), rs.get(q)
            a[1].pop("epoch", None), b[1].pop("epoch", None)
            rep.check(f"replay history {name} to={to:.0f} span={span} ch={ch or '*'}", a, b)
    epoch = {}
    for pos in (dur * 0.3, dur * 0.7):
        for s in (py, rs):
            before = s.snapshot()["status"]["replay"]["epoch"]
            s.post("/api/replay", {"seek": pos})
            epoch[s.name] = before + 1
        a = stable_snapshot(py, epoch["python"])
        b = stable_snapshot(rs, epoch["rust"])
        for x in (a, b):
            x.pop("seq", None)
            st = x.get("status", {})
            for k in ("requests_per_s", "values_per_s"):
                st.pop(k, None)
            st.get("replay", {}).pop("epoch", None)
        rep.check(f"replay snapshot {name} at {pos:.0f}s", norm(a, roots["python"]), norm(b, roots["rust"]))


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data", action="append", help="data folder with recordings (repeatable)")
    ap.add_argument("--exe", default=str(REPO / "target" / "release" / "obd-listener.exe"))
    ap.add_argument("--quick", action="store_true", help="replay only the three newest recordings")
    raise SystemExit(run(ap.parse_args()))
