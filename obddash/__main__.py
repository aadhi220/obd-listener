"""python -m obddash [--tcp HOST:PORT | --ble MAC | --port COMx | --replay FILE] [--host H] [--http-port N]

Without a source it reconnects to the adapter used last (or waits for one to be chosen on the Connection page).
"""
import argparse

from .server import serve


def main(argv=None):
    ap = argparse.ArgumentParser(prog="obddash", description="Configurable OBD dashboard")
    g = ap.add_mutually_exclusive_group()
    g.add_argument("--tcp", help="Wi-Fi adapter, e.g. 192.168.0.10:35000")
    g.add_argument("--ble", help="BLE adapter MAC or name")
    g.add_argument("--port", help="Bluetooth Classic / USB serial COM port")
    g.add_argument("--replay", help="recorded CSV to play back")
    ap.add_argument("--speed", type=float, default=1.0, help="replay speed")
    ap.add_argument("--host", default="127.0.0.1", help="0.0.0.0 to open the dashboard from the head unit/phone")
    ap.add_argument("--http-port", type=int, default=8780)
    ap.add_argument("--no-sync", action="store_true", help="don't accept drives from paired phones")
    a = ap.parse_args(argv)
    if a.ble:
        kind, target = "ble", a.ble
    elif a.port:
        kind, target = "serial", a.port
    elif a.replay:
        kind, target = "replay", a.replay
    elif a.tcp:
        kind, target = "tcp", a.tcp
    else:
        kind, target = None, None  # the adapter used last
    serve(kind, target, a.host, a.http_port, a.speed, sync=not a.no_sync)


if __name__ == "__main__":
    main()
