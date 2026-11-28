"""Byte transports for ELM327-style adapters.

Every transport exposes the same small API:
    write(data: bytes)
    read_until_prompt(timeout) -> (text, got_prompt)
    reset_input()
    close()
The ELM327 ends every reply with a '>' prompt, so reading "until prompt" is
the whole protocol framing.
"""
from __future__ import annotations

import asyncio
import re
import threading
import time


class SerialTransport:
    """Bluetooth Classic (SPP) adapters show up on Windows as a COM port."""

    def __init__(self, port: str, baud: int = 38400):
        import serial  # pyserial

        # Opening a Bluetooth COM port makes Windows connect to the device,
        # which can take several seconds (or fail if the adapter is unpowered).
        self.ser = serial.Serial(port, baud, timeout=0.05, write_timeout=5)
        self.name = f"serial:{port}"

    def write(self, data: bytes) -> None:
        self.ser.write(data)
        self.ser.flush()

    def read_until_prompt(self, timeout: float):
        buf = bytearray()
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            chunk = self.ser.read(self.ser.in_waiting or 1)
            if chunk:
                buf += chunk
                if b">" in buf:
                    return buf.decode("ascii", "replace"), True
        return buf.decode("ascii", "replace"), False

    def reset_input(self) -> None:
        self.ser.reset_input_buffer()

    def close(self) -> None:
        try:
            self.ser.close()
        except Exception:
            pass


class TcpTransport:
    """Wi-Fi ELM327 adapters (usually 192.168.0.10:35000)."""

    def __init__(self, target: str):
        import socket

        host, _, port = target.rpartition(":")
        self.sock = socket.create_connection((host or "127.0.0.1", int(port or 35000)), timeout=10)
        self.sock.settimeout(0.01)
        self.buf = bytearray()
        self.name = f"tcp:{host}:{port}"

    def write(self, data: bytes) -> None:
        self.sock.sendall(data)

    def read_until_prompt(self, timeout: float):
        import socket

        end = time.monotonic() + timeout
        while b">" not in self.buf and time.monotonic() < end:
            try:
                chunk = self.sock.recv(4096)
                if not chunk:
                    break
                self.buf += chunk
            except socket.timeout:
                pass
        i = self.buf.find(b">")
        if i < 0:
            data, self.buf = bytes(self.buf), bytearray()
            return data.decode("ascii", "replace"), False
        data, self.buf = bytes(self.buf[:i + 1]), self.buf[i + 1:]
        return data.decode("ascii", "replace"), True

    def reset_input(self) -> None:
        import socket

        self.buf.clear()
        try:
            while self.sock.recv(4096):
                pass
        except (socket.timeout, BlockingIOError):
            pass

    def close(self) -> None:
        try:
            self.sock.close()
        except Exception:
            pass


# Write/notify characteristic pairs used by common BLE OBD clones.
KNOWN_BLE_PAIRS = [
    # (service, notify, write)
    ("0000fff0", "0000fff1", "0000fff2"),
    ("0000ffe0", "0000ffe1", "0000ffe1"),
    ("000018f0", "00002af0", "00002af1"),
    ("e7810a71", "bef8d6c9", "bef8d6c9"),  # Vgate iCar Pro BLE
]
STANDARD_SERVICES = {"00001800", "00001801", "0000180a", "0000180f"}


class BleTransport:
    """BLE adapters (often sold as 'iOS compatible'). Uses bleak on a worker loop."""

    def __init__(self, target: str, notify_uuid: str | None = None, write_uuid: str | None = None):
        from bleak import BleakClient, BleakScanner

        self._BleakClient = BleakClient
        self._BleakScanner = BleakScanner
        self.loop = asyncio.new_event_loop()
        self.thread = threading.Thread(target=self.loop.run_forever, daemon=True)
        self.thread.start()
        self.buf = bytearray()
        self.cond = threading.Condition()
        self.notify_uuid = notify_uuid
        self.write_uuid = write_uuid
        self.write_response = False
        self._run(self._connect(target), timeout=60)
        self.name = f"ble:{self.address} notify={self.notify_uuid} write={self.write_uuid}"

    def _run(self, coro, timeout=30):
        return asyncio.run_coroutine_threadsafe(coro, self.loop).result(timeout)

    async def _connect(self, target: str):
        if re.fullmatch(r"([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}", target):
            address = target
        else:
            dev = await self._BleakScanner.find_device_by_filter(
                lambda d, ad: (d.name or ad.local_name or "").lower() == target.lower(), timeout=10
            )
            if not dev:
                raise RuntimeError(f"No BLE device named {target!r} found")
            address = dev.address
        self.address = address
        # After a disconnect the adapter can take several seconds to advertise again.
        last = None
        for _attempt in range(5):
            try:
                dev = await self._BleakScanner.find_device_by_address(address, timeout=10)
                self.client = self._BleakClient(dev or address)
                await self.client.connect(timeout=20)
                break
            except Exception as e:
                last = e
                await asyncio.sleep(3)
        else:
            raise RuntimeError(f"Could not connect to {address} after 5 attempts: {last}")
        if not (self.notify_uuid and self.write_uuid):
            self._pick_characteristics()
        await self.client.start_notify(self.notify_uuid, self._on_notify)

    def _pick_characteristics(self):
        chars = {}
        for svc in self.client.services:
            for ch in svc.characteristics:
                chars[ch.uuid.lower()[:8]] = ch
        for _svc, n, w in KNOWN_BLE_PAIRS:
            if n in chars and w in chars:
                self.notify_uuid, self.write_uuid = chars[n].uuid, chars[w].uuid
                self.write_response = "write-without-response" not in chars[w].properties
                return
        # Fallback: first non-standard service having both a notify and a write char.
        for svc in self.client.services:
            if svc.uuid.lower()[:8] in STANDARD_SERVICES:
                continue
            notif = [c for c in svc.characteristics if {"notify", "indicate"} & set(c.properties)]
            wr = [c for c in svc.characteristics if {"write", "write-without-response"} & set(c.properties)]
            if notif and wr:
                self.notify_uuid, self.write_uuid = notif[0].uuid, wr[0].uuid
                self.write_response = "write-without-response" not in wr[0].properties
                return
        raise RuntimeError("Could not find a serial-like notify/write characteristic pair")

    def _on_notify(self, _sender, data: bytearray):
        with self.cond:
            self.buf += data
            self.cond.notify_all()

    def write(self, data: bytes) -> None:
        for i in range(0, len(data), 20):
            self._run(self.client.write_gatt_char(self.write_uuid, data[i:i + 20], response=self.write_response))

    def read_until_prompt(self, timeout: float):
        end = time.monotonic() + timeout
        with self.cond:
            while b">" not in self.buf:
                left = end - time.monotonic()
                if left <= 0:
                    break
                self.cond.wait(left)
            data, self.buf = bytes(self.buf), bytearray()
        return data.decode("ascii", "replace"), b">" in data

    def reset_input(self) -> None:
        with self.cond:
            self.buf.clear()

    def close(self) -> None:
        try:
            self._run(self.client.disconnect(), timeout=10)
        except Exception:
            pass
        self.loop.call_soon_threadsafe(self.loop.stop)
