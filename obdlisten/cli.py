"""obd-listener command line.

    python -m obdlisten scan
    python -m obdlisten probe  (--port COM5 | --ble NAME_OR_MAC | --tcp HOST:PORT) [--sniff 5]
    python -m obdlisten stream (--port ... ) [--pids 0C,0D,05] [--csv log.csv]
    python -m obdlisten sniff  (--port ... ) [--seconds 10]
    python -m obdlisten term   (--port ... )
"""
from __future__ import annotations

import argparse
import asyncio
import json
import re
import sys
from datetime import datetime
from pathlib import Path

from . import probe as probe_mod
from . import stream as stream_mod
from .elm import ELM327
from .paths import reports_dir

REPORTS = reports_dir()
OBD_NAME_HINTS = ("OBD", "ELM", "V-LINK", "VLINK", "VGATE", "ICAR", "KONNWEI", "VIECAR", "CAR", "SCAN", "BT")
OBD_BLE_SERVICES = ("0000fff0", "0000ffe0", "000018f0", "e7810a71")


def bt_classic_names() -> dict[str, str]:
    """MAC -> name of paired Bluetooth devices (Windows registry)."""
    names = {}
    try:
        import winreg
        root = winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SYSTEM\CurrentControlSet\Services\BTHPORT\Parameters\Devices")
        i = 0
        while True:
            try:
                mac = winreg.EnumKey(root, i)
            except OSError:
                break
            i += 1
            try:
                with winreg.OpenKey(root, mac) as k:
                    raw, _ = winreg.QueryValueEx(k, "Name")
                    names[mac.upper()] = bytes(raw).rstrip(b"\x00").decode("utf-8", "replace")
            except OSError:
                pass
    except Exception:
        pass
    return names


def cmd_scan(args):
    from serial.tools import list_ports

    names = bt_classic_names()
    print("Serial / Bluetooth Classic ports:")
    for p in list_ports.comports():
        m = re.search(r"&([0-9A-F]{12})_", p.hwid.upper())
        mac = m.group(1) if m else ""
        who = names.get(mac, "")
        if mac == "000000000000":
            who = "(incoming port, not a device)"
        flag = "  <-- looks like OBD" if any(h in who.upper() for h in OBD_NAME_HINTS) else ""
        print(f"  {p.device:<6} {p.description:<45} {who}{flag}")
    print("\nBLE devices nearby (8 s scan):")
    try:
        from bleak import BleakScanner

        found = asyncio.run(BleakScanner.discover(timeout=8, return_adv=True))
        rows = []
        for addr, (dev, adv) in found.items():
            nm = dev.name or adv.local_name or ""
            svcs = [s.lower()[:8] for s in adv.service_uuids]
            likely = any(h in nm.upper() for h in OBD_NAME_HINTS) or any(s in OBD_BLE_SERVICES for s in svcs)
            rows.append((not likely, -(adv.rssi or -999), addr, nm, adv.rssi, likely))
        for _, _, addr, nm, rssi, likely in sorted(rows):
            print(f"  {addr}  {rssi:>4} dBm  {nm or '(no name)'}{'  <-- looks like OBD' if likely else ''}")
    except Exception as e:
        print(f"  BLE scan failed: {e}")
    print("\nClassic adapter not listed? Pair it first: Windows Settings > Bluetooth & devices > Add device "
          "(PIN is usually 1234 or 0000). Windows then creates an outgoing COM port for it.")


def open_elm(args, log_path: Path | None):
    if args.port:
        from .transport import SerialTransport
        t = SerialTransport(args.port, args.baud)
    elif args.ble:
        from .transport import BleTransport
        t = BleTransport(args.ble)
    elif args.tcp:
        from .transport import TcpTransport
        t = TcpTransport(args.tcp)
    else:
        sys.exit("Pick a connection: --port COMx, --ble NAME_OR_MAC or --tcp HOST:PORT")
    fh = open(log_path, "w", encoding="utf-8") if log_path else None

    def log(direction, text):
        if fh:
            fh.write(f"{datetime.now().strftime('%H:%M:%S.%f')[:-3]} {direction} {text!r}\n")
            fh.flush()

    elm = ELM327(t, log)
    print(f"Connected via {t.name}")
    elm.init()
    return elm, t, fh


def stamp():
    return datetime.now().strftime("%Y%m%d-%H%M%S")


def cmd_probe(args):
    REPORTS.mkdir(parents=True, exist_ok=True)
    s = stamp()
    elm, t, fh = open_elm(args, REPORTS / f"probe-{s}.log")
    try:
        print("\n== Adapter ==")
        report = {"time": datetime.now().isoformat(), "transport": t.name,
                  "adapter": probe_mod.probe_adapter(elm, print)}
        for n in report["adapter"]["notes"]:
            print(f"  * {n}")
        print(f"  Behaves like ELM327 v{report['adapter']['behaves_like']}; voltage {report['adapter']['voltage']}")
        print("\n== Vehicle ==")
        report["vehicle"] = probe_mod.probe_vehicle(elm, print, args.sniff)
        elm.cmd("ATD")
    finally:
        t.close()
        if fh:
            fh.close()
    jp = REPORTS / f"probe-{s}.json"
    jp.write_text(json.dumps(report, indent=2, default=str), encoding="utf-8")
    mp = REPORTS / f"probe-{s}.md"
    mp.write_text(to_markdown(report), encoding="utf-8")
    print(f"\nReport: {mp}\nJSON:   {jp}\nRaw log: {REPORTS / f'probe-{s}.log'}")


def to_markdown(r: dict) -> str:
    a, v = r["adapter"], r.get("vehicle", {})
    out = [f"# OBD adapter probe ({r['time'][:19]})", "", f"Transport: `{r['transport']}`", "",
           "## Adapter", "", f"- Reports: **{a['version_reported']}**", f"- Behaves like: ELM327 v{a['behaves_like']}",
           f"- Voltage: {a['voltage']}"] + [f"- {n}" for n in a["notes"]] + [
           "", "| Command | Since | Purpose | Supported | Reply |", "|---|---|---|---|---|"]
    for m in a["at_matrix"]:
        out.append(f"| `{m['cmd']}` | {m['since']} | {m['purpose']} | {'yes' if m['supported'] else 'no'} | "
                   f"`{m['reply'][:50]}` |")
    out += ["", "## Vehicle", ""]
    if not v.get("connected"):
        out.append(f"No reply from the car: `{' | '.join(v.get('first_reply', []))}`")
        return "\n".join(out) + "\n"
    out += [f"- Protocol: {v['protocol']['name']}",
            f"- ECUs: {', '.join(f'{k} ({n})' for k, n in v['ecus'].items())}",
            f"- Throughput: `{v.get('throughput')}`",
            f"- DTCs stored: {v.get('dtc_stored')}, pending: {v.get('dtc_pending')}, "
            f"permanent: {v.get('dtc_permanent')}",
            f"- Freeze-frame PIDs: {v.get('service02_freeze_frame_pids')}",
            f"- On-board monitor IDs (service 06): {v.get('service06_monitor_ids')}", ""]
    for ecu, info in v.get("service09", {}).items():
        out.append(f"### Vehicle info from {ecu}")
        out += [f"- {k}: `{val}`" for k, val in info.items()] + [""]
    for ecu, ids in v.get("uds_identification", {}).items():
        if ids:
            out.append(f"### UDS identification from {ecu}")
            out += [f"- {k}: `{val}`" for k, val in ids.items()] + [""]
    for ecu, rows in v.get("service01", {}).items():
        out += [f"### Live data from {ecu} ({len(rows)} PIDs)", "", "| PID | Name | Value | Unit | Raw |",
                "|---|---|---|---|---|"]
        out += [f"| {x['pid']} | {x['name']} | {x['value']} | {x['unit']} | `{x['raw']}` |" for x in rows] + [""]
    if "bus_monitor" in v:
        b = v["bus_monitor"]
        out += ["### Raw CAN bus (ATMA)", "", f"{b['frames']} frames, {b['unique_ids']} IDs, "
                f"{b['frames_per_s']} frames/s, buffer full: {b['buffer_full']}", "",
                ", ".join(f"`{k}`×{n}" for k, n in list(b["ids"].items())[:40])]
    return "\n".join(out) + "\n"


def cmd_stream(args):
    REPORTS.mkdir(parents=True, exist_ok=True)
    elm, t, fh = open_elm(args, REPORTS / f"stream-{stamp()}.log" if args.log else None)
    pids = [int(p, 16) for p in args.pids.split(",")] if args.pids else None
    try:
        stream_mod.run(elm, pids, args.csv, args.duration, args.quiet)
    finally:
        t.close()
        if fh:
            fh.close()


def cmd_sniff(args):
    REPORTS.mkdir(parents=True, exist_ok=True)
    s = stamp()
    elm, t, fh = open_elm(args, REPORTS / f"sniff-{s}.log")
    try:
        ok, lines = elm.connect_vehicle()
        if not ok:
            print("No reply from the car:", " | ".join(lines))
            return
        res = probe_mod.sniff(elm, args.seconds, print)
        for cid, n in list(res["ids"].items())[:50]:
            print(f"  {cid}: {n}")
        (REPORTS / f"sniff-{s}.json").write_text(json.dumps(res, indent=2), encoding="utf-8")
    finally:
        t.close()
        if fh:
            fh.close()


def cmd_dashboard(args):
    from . import dashboard

    elm, t, fh = open_elm(args, None)
    try:
        dashboard.serve(elm, [int(p, 16) for p in args.fast.split(",")], args.csv, args.http_port, args.only_fast)
    finally:
        t.close()


def cmd_o2diag(args):
    from . import diag

    REPORTS.mkdir(parents=True, exist_ok=True)
    s = stamp()
    elm, t, fh = open_elm(args, REPORTS / f"o2diag-{s}.log")
    try:
        rep = diag.run(elm)
    finally:
        t.close()
        if fh:
            fh.close()
    p = REPORTS / f"o2diag-{s}.json"
    p.write_text(json.dumps(rep, indent=2, default=str), encoding="utf-8")
    print(f"\nSaved {p}")


def cmd_term(args):
    elm, t, fh = open_elm(args, None)
    print("Raw terminal. Type AT/OBD commands (e.g. ATRV, 010C). Empty line or Ctrl+C to quit.")
    try:
        while True:
            c = input("> ").strip()
            if not c:
                break
            for l in elm.cmd(c, 10):
                print(l)
    except (KeyboardInterrupt, EOFError):
        pass
    finally:
        t.close()


def main(argv=None):
    ap = argparse.ArgumentParser(prog="obdlisten", description="ELM327 Bluetooth OBD-II listener")
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("scan", help="find the adapter (COM ports + BLE)").set_defaults(fn=cmd_scan)

    def conn(p):
        g = p.add_mutually_exclusive_group()
        g.add_argument("--port", help="COM port of a Bluetooth Classic adapter, e.g. COM5")
        g.add_argument("--ble", help="BLE adapter name or MAC")
        g.add_argument("--tcp", help="Wi-Fi adapter, HOST:PORT (usually 192.168.0.10:35000)")
        p.add_argument("--baud", type=int, default=38400)
        return p

    p = conn(sub.add_parser("probe", help="full capability report (adapter + car)"))
    p.add_argument("--sniff", type=float, default=0, help="also listen to the raw CAN bus for N seconds")
    p.set_defaults(fn=cmd_probe)
    p = conn(sub.add_parser("stream", help="live dashboard of supported PIDs"))
    p.add_argument("--pids", help="comma-separated hex PIDs, default all supported")
    p.add_argument("--csv", help="write every cycle to this CSV file")
    p.add_argument("--duration", type=float, help="stop after N seconds")
    p.add_argument("--log", action="store_true", help="save raw adapter traffic to reports/")
    p.add_argument("--quiet", action="store_true", help="no live dashboard (for background logging)")
    p.set_defaults(fn=cmd_stream)
    p = conn(sub.add_parser("sniff", help="raw CAN bus monitor (ATMA)"))
    p.add_argument("--seconds", type=float, default=10)
    p.set_defaults(fn=cmd_sniff)
    p = conn(sub.add_parser("dashboard", help="local web dashboard (also logs to CSV)"))
    p.add_argument("--fast", default="0C,0D,42,14,06,07", help="PIDs polled every cycle (max 6)")
    p.add_argument("--csv", help="append every reading to this CSV")
    p.add_argument("--http-port", type=int, default=8765)
    p.add_argument("--only-fast", action="store_true", help="poll mostly the fast PIDs (max sample rate for tests)")
    p.set_defaults(fn=cmd_dashboard)
    conn(sub.add_parser("o2diag", help="freeze frame, readiness and O2 self-test results")).set_defaults(fn=cmd_o2diag)
    conn(sub.add_parser("term", help="type raw commands")).set_defaults(fn=cmd_term)
    args = ap.parse_args(argv)
    args.fn(args)


if __name__ == "__main__":
    main()
