"""Sync protocol primitives shared by the laptop listener and the PC test tools (docs/SYNC_DESIGN.md).

Signature: hex(HMAC-SHA256(key, "OBDSYNC1\\n" + METHOD + "\\n" + target + "\\n" + counter + "\\n" + nonce + "\\n" +
hex(sha256(body)))), where target is the request path with its query exactly as sent.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import secrets
import urllib.parse

PROTOCOL = 1
PORT = 8790


def b64url_decode(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def new_key() -> str:
    return base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode()


def sign(key: bytes, method: str, target: str, counter: int, nonce: str, body: bytes) -> str:
    msg = f"OBDSYNC1\n{method}\n{target}\n{counter}\n{nonce}\n{hashlib.sha256(body).hexdigest()}"
    return hmac.new(key, msg.encode(), hashlib.sha256).hexdigest()


def pair_link(device_id: str, name: str, key: str, port: int) -> str:
    return (f"obdsync://pair?v={PROTOCOL}&id={device_id}&name={urllib.parse.quote(name)}"
            f"&key={key}&port={port}")


class ReplayWindow:
    """Highest counter seen plus a bitmap of the 64 below it. A window restored from a saved counter treats every
    counter up to it as used, so a captured request can't be replayed after a restart."""

    def __init__(self, highest: int = 0):
        self.highest = highest
        self.bits = (1 << 64) - 1 if highest > 0 else 0

    def fresh(self, c: int) -> bool:
        if c <= 0:
            return False
        if c > self.highest:
            return True
        d = self.highest - c
        return d < 64 and not (self.bits >> d) & 1

    def accept(self, c: int) -> None:
        if c > self.highest:
            s = c - self.highest
            self.bits = ((self.bits << s) | 1) & ((1 << 64) - 1) if s < 64 else 1
            self.highest = c
        else:
            self.bits |= 1 << (self.highest - c)
