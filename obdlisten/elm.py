"""ELM327 command layer: AT commands, OBD requests, response parsing."""
from __future__ import annotations

import re
import time
from dataclasses import dataclass, field

from .decoders import PIDS, decode_dtc, mask_to_ids

HEX_RE = re.compile(r"^[0-9A-Fa-f]+$")

PROTOCOLS = {
    1: "SAE J1850 PWM (41.6 kbaud)", 2: "SAE J1850 VPW (10.4 kbaud)", 3: "ISO 9141-2 (5 baud init)",
    4: "ISO 14230-4 KWP (5 baud init)", 5: "ISO 14230-4 KWP (fast init)", 6: "ISO 15765-4 CAN (11 bit, 500 kbaud)",
    7: "ISO 15765-4 CAN (29 bit, 500 kbaud)", 8: "ISO 15765-4 CAN (11 bit, 250 kbaud)",
    9: "ISO 15765-4 CAN (29 bit, 250 kbaud)", 10: "SAE J1939 CAN (29 bit, 250 kbaud)",
    11: "User1 CAN (11 bit, 125 kbaud)", 12: "User2 CAN (11 bit, 50 kbaud)",
}

ERROR_WORDS = ("NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS INIT", "STOPPED",
               "BUFFER FULL", "DATA ERROR", "FB ERROR", "LV RESET", "ACT ALERT", "<TIMEOUT>", "?")


@dataclass
class Response:
    data: dict = field(default_factory=dict)       # ecu -> [message bytes starting with SID+0x40]
    negative: dict = field(default_factory=dict)   # ecu -> NRC
    lines: list = field(default_factory=list)
    elapsed: float = 0.0

    @property
    def ok(self):
        return bool(self.data)

    @property
    def errors(self):
        return [l for l in self.lines if any(l.upper().startswith(w) for w in ERROR_WORDS)]


class ELM327:
    def __init__(self, transport, logger=None):
        self.t = transport
        self.log = logger
        self.protocol: int | None = None
        self.protocol_name = ""
        self.version = ""

    # ---- low level -------------------------------------------------------
    def cmd(self, c: str, timeout: float = 2.0) -> list[str]:
        self.t.reset_input()
        self.t.write((c + "\r").encode("ascii"))
        raw, complete = self.t.read_until_prompt(timeout)
        if self.log:
            self.log(">>", c)
            self.log("<<", raw)
        lines = []
        for l in re.split(r"[\r\n]+", raw.replace(">", "")):
            l = l.strip()
            if not l or l.replace(" ", "").upper() == c.replace(" ", "").upper():
                continue  # blank or echo
            lines.append(l)
        if not complete:
            lines.append("<TIMEOUT>")
        return lines

    def at(self, c: str, timeout: float = 2.0) -> str:
        return " | ".join(self.cmd(c, timeout))

    # ---- setup -----------------------------------------------------------
    def init(self):
        self.t.write(b"\r")
        self.t.read_until_prompt(1.0)
        lines = self.cmd("ATZ", 5.0)
        self.version = next((l for l in lines if "ELM" in l.upper() or "STN" in l.upper()), " ".join(lines))
        for c in ("ATE0", "ATL0", "ATS0", "ATH1", "ATAT1", "ATSP0"):
            self.cmd(c)
        return self.version

    def connect_vehicle(self, timeout: float = 20.0):
        lines = self.cmd("0100", timeout)
        ok = any(HEX_RE.match(l.replace(" ", "")) for l in lines)
        self.protocol = None
        if ok:
            dpn = self.cmd("ATDPN")
            n = dpn[0].upper() if dpn else ""
            if len(n) == 2 and n[0] == "A":
                n = n[1]
            if len(n) == 1 and n in "123456789ABC":
                self.protocol = int(n, 16)
            self.protocol_name = self.at("ATDP")
        return ok, lines

    @property
    def is_can(self):
        return self.protocol is not None and 6 <= self.protocol <= 12

    @property
    def is_29bit(self):
        return self.protocol in (7, 9, 10)

    # ---- parsing ---------------------------------------------------------
    def parse(self, lines: list[str]) -> dict:
        """Group reply lines per ECU and reassemble ISO-TP multi-frame messages.

        Strict on CAN: cheap adapters sometimes lose a character or a frame, and a reply short by one byte can
        still look like valid PIDs with every value after the gap shifted. A line with an odd number of hex
        digits spoils that ECU's reply; short single frames, out-of-sequence and unfinished multi-frame messages
        are dropped rather than guessed.
        """
        frames: dict[str, list[bytes]] = {}
        spoiled: set[str] = set()
        for l in lines:
            h = l.replace(" ", "")
            if not h or not HEX_RE.match(h):
                continue
            if self.is_can:
                hl = 8 if self.is_29bit else 3
                if len(h) < hl + 2:
                    continue
                hdr, body = h[:hl].upper(), h[hl:]
                ecu = hdr[-2:] if self.is_29bit else hdr
                if len(body) % 2 or len(body) > 16:
                    spoiled.add(ecu)
                    continue
                frames.setdefault(ecu, []).append(bytes.fromhex(body))
            else:
                if len(h) % 2:
                    continue
                b = bytes.fromhex(h)
                if len(b) < 5:
                    continue
                frames.setdefault(f"{b[2]:02X}", []).append(b[3:-1])  # strip header + checksum
        if not self.is_can:
            return frames
        out = {}
        for ecu, fl in frames.items():
            if ecu in spoiled:
                continue
            msgs, cur, need, seq = [], None, 0, 0
            for f in fl:
                if not f:
                    continue
                kind = f[0] >> 4
                if kind == 0:  # single frame: the declared length must fit
                    n = f[0] & 0xF
                    if 1 <= n <= 7 and len(f) >= 1 + n:
                        msgs.append(bytes(f[1:1 + n]))
                    cur = None
                elif kind == 1:  # first frame of a multi-frame message
                    cur = None
                    if len(f) == 8:
                        need = ((f[0] & 0xF) << 8) | f[1]
                        cur, seq = bytearray(f[2:]), 1
                elif kind == 2:  # consecutive frame: must be the next sequence number
                    if cur is not None and (f[0] & 0xF) == seq and len(f) >= 2:
                        cur += f[1:]
                        seq = (seq + 1) & 0xF
                        if len(cur) >= need:
                            msgs.append(bytes(cur[:need]))
                            cur = None
                    else:
                        cur = None
            # an unfinished multi-frame message lost frames: dropped
            out[ecu] = msgs
        return out

    # ---- OBD services ----------------------------------------------------
    def query(self, service: int, data: bytes = b"", timeout: float = 3.0, count_hint: int | None = None) -> Response:
        c = f"{service:02X}{data.hex().upper()}"
        if count_hint:
            c += f"{count_hint:X}"
        t0 = time.perf_counter()
        lines = self.cmd(c, timeout)
        resp = Response(lines=lines, elapsed=time.perf_counter() - t0)
        for ecu, msgs in self.parse(lines).items():
            for m in msgs:
                if not m:
                    continue
                if m[0] == service + 0x40:
                    resp.data.setdefault(ecu, []).append(m)
                elif m[0] == 0x7F and len(m) >= 3 and m[1] == service:
                    resp.negative[ecu] = m[2]
        return resp

    def supported(self, service: int = 0x01, extra: bytes = b"") -> dict[str, list[int]]:
        """Walk the 00/20/40... 'supported IDs' bitmasks for services 01, 02, 06, 09."""
        result: dict[str, set] = {}
        off = 2 + len(extra)
        for base in range(0, 0x100, 0x20):
            r = self.query(service, bytes([base]) + extra)
            got = False
            for ecu, msgs in r.data.items():
                for m in msgs:
                    if len(m) >= off + 4 and m[1] == base:
                        result.setdefault(ecu, set()).update(mask_to_ids(base, m[off:off + 4]))
                        got = True
            if not got or not any((base + 0x20) in s for s in result.values()):
                break
        # Drop the 20/40/60... entries: they only mean "next bitmask exists".
        return {ecu: sorted(p for p in s if p % 0x20) for ecu, s in result.items()}

    def read_pids(self, pids: list[int], timeout: float = 2.0, count_hint=None) -> dict:
        """Service 01 read; several PIDs per request on CAN. Returns {pid: {ecu: bytes}}."""
        r = self.query(0x01, bytes(pids), timeout, count_hint)
        values: dict[int, dict] = {}
        for ecu, msgs in r.data.items():
            for m in msgs:
                # all or nothing: a message whose bytes don't add up exactly is a transmission error
                got, i = {}, 1
                while i < len(m):
                    pid = m[i]
                    if pid not in pids or pid in got:
                        break
                    p = PIDS.get(pid)
                    n = p.nbytes if p and p.nbytes else (len(m) - i - 1 if len(pids) == 1 else None)
                    if not n or i + 1 + n > len(m):
                        break
                    got[pid] = m[i + 1:i + 1 + n]
                    i += 1 + n
                if i == len(m) and got:
                    for pid, v in got.items():
                        values.setdefault(pid, {})[ecu] = v
        return values

    def vehicle_info(self, pid: int) -> dict[str, bytes]:
        r = self.query(0x09, bytes([pid]), timeout=5.0)
        out = {}
        for ecu, msgs in r.data.items():
            if self.is_can:
                m = msgs[0]
                out[ecu] = m[3:] if len(m) > 3 else b""   # 49 pid count data...
            else:
                out[ecu] = b"".join(m[3:] for m in msgs if len(m) >= 3 and m[1] == pid)  # 49 pid seq data
        return out

    def dtcs(self, service: int) -> tuple[dict, Response]:
        r = self.query(service, timeout=5.0)
        out = {}
        for ecu, msgs in r.data.items():
            raw = b"".join(m[2:] if self.is_can else m[1:] for m in msgs)
            out[ecu] = [decode_dtc(raw[i], raw[i + 1]) for i in range(0, len(raw) - 1, 2)
                        if raw[i] or raw[i + 1]]
        return out, r

    def uds_read(self, request_id: str, did: int) -> tuple[bytes | None, int | None]:
        """ReadDataByIdentifier (0x22) to one physical ECU on 11-bit CAN. Read-only."""
        self.cmd(f"ATSH{request_id}")
        r = self.query(0x22, did.to_bytes(2, "big"), timeout=2.0)
        resp_id = f"{int(request_id, 16) + 8:03X}"
        for m in r.data.get(resp_id, []):
            if len(m) >= 3 and int.from_bytes(m[1:3], "big") == did:
                return m[3:], None
        return None, r.negative.get(resp_id)

    def reset_header(self):
        self.cmd("ATSH7DF" if not self.is_29bit else "ATSH18DB33F1")

    # ---- raw bus monitor -------------------------------------------------
    def monitor(self, seconds: float) -> list[str]:
        """ATMA: dump every frame on the bus (silent monitoring) for `seconds`."""
        self.t.reset_input()
        self.t.write(b"ATMA\r")
        raw, ended = self.t.read_until_prompt(seconds)
        if not ended:
            self.t.write(b"\r")  # any character stops monitoring
            more, _ = self.t.read_until_prompt(3.0)
            raw += more
        if self.log:
            self.log(">>", "ATMA")
            self.log("<<", raw[:4000] + ("...(truncated in log)" if len(raw) > 4000 else ""))
        return [l.strip() for l in re.split(r"[\r\n]+", raw.replace(">", "")) if l.strip() and l.strip() != "ATMA"]
