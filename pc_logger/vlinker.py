"""
Read-only laptop tools for the vLinker FD (or another STN-style adapter) over its COM port.

    python -m pc_logger.vlinker selftest --port COM10
    python -m pc_logger.vlinker modules  --port COM10
    python -m pc_logger.vlinker dtc      --port COM10 [--hs-modules 7E0,7E1] [--ms-modules 720,726]
    python -m pc_logger.vlinker sniff    --port COM10 --bus ms --seconds 60

Nothing here writes to the car. Clearing codes lives in pc_logger.clear_dtcs.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time

from .elm import initialize
from .probe import Probe, _out_path
from .stn import ask, identify_adapter, restore, select_hs_can, select_ms_can
from .transport import SerialTransport


def selftest(transport) -> dict:
    info = identify_adapter(transport)
    result = {"adapter": info, "hs_select": select_hs_can(transport)}
    # One standard read shows HS traffic; selecting MS-CAN sends nothing.
    result["hs_reply"] = ask(transport, "0100", timeout_s=6.0)
    result["ms_select"] = select_ms_can(transport, info)
    result["silent_monitor"] = "OK" in ask(transport, "ATCSM1").upper()
    result["voltage"] = ask(transport, "ATRV")
    return result


def scan_modules(probe: Probe, ms: bool) -> dict[str, list[str]]:
    found = {"hs": probe.discover()}
    probe.identify(found["hs"])
    if ms:
        probe.use_ms_can()
        found["ms"] = probe.discover()
        probe.identify(found["ms"])
    return found


def read_codes(probe: Probe, hs_modules: list[str], ms_modules: list[str]) -> None:
    """Modes 03/07/0A to the functional address, then UDS 19 02 (DTCs by status) per module."""
    for service in ("03", "07", "0A"):
        record = probe._send_uds("7DF", service)
        print(f"  HS mode {service}: {record['status']} {record['raw'][:80]}")
    for bus, modules in (("hs", hs_modules), ("ms", ms_modules)):
        if bus == "ms" and modules:
            probe.use_ms_can()
        for header in modules:
            flow_control(probe.t, header)
            record = probe._send_uds(header, "1902FF")
            print(f"  {bus.upper()} {header} 19 02: {record['status']} {record.get('detail', '')} {record['raw'][:80]}")


def flow_control(transport, header: str) -> None:
    reply_id = f"{int(header, 16) + 8:03X}"
    for cmd in (f"ATCRA{reply_id}", f"ATFCSH{header}", "ATFCSD300000", "ATFCSM1"):
        ask(transport, cmd)


class MonitorLog:
    """Splits a monitor-mode byte stream into frame and marker records."""

    def __init__(self, bus: str):
        self.bus = bus
        self.pending = ""
        self.frames = 0
        self.overflows = 0

    def feed(self, chunk: bytes, now: float) -> tuple[list[dict], bool]:
        """Returns (records, restart_needed). The adapter leaves monitor mode on overflow."""
        self.pending += chunk.decode("ascii", errors="replace")
        *lines, self.pending = re.split(r"[\r\n]", self.pending.replace(">", "\r"))
        records, restart = [], False
        for line in (item.strip() for item in lines):
            if not line or line in ("OK", "STMA", "ATMA"):
                continue
            if "BUFFER FULL" in line:
                self.overflows += 1
                restart = True
                records.append({"ts": now, "bus": self.bus, "marker": "BUFFER_FULL"})
            elif re.fullmatch(r"[0-9A-F ]{5,}", line):
                self.frames += 1
                records.append({"ts": now, "bus": self.bus, "frame": line})
            else:
                records.append({"ts": now, "bus": self.bus, "marker": line})
        return records, restart


def sniff(transport, bus: str, seconds: float, out_path, allow_ack: bool = False) -> MonitorLog:
    info = identify_adapter(transport)
    if bus == "ms":
        if select_ms_can(transport, info) is None:
            raise RuntimeError("adapter cannot select MS-CAN")
    elif not select_hs_can(transport):
        raise RuntimeError("adapter refused HS-CAN protocol 6")
    if "OK" not in ask(transport, "ATCSM1").upper() and not allow_ack:
        raise RuntimeError("adapter did not accept silent monitoring (ATCSM1); --allow-ack overrides")
    for cmd in ("ATH1", "ATS1", "ATCAF0"):
        ask(transport, cmd)
    log = MonitorLog(bus)
    start_cmd = (("STMA" if info["stn"] else "ATMA") + "\r").encode("ascii")
    with out_path.open("a", encoding="utf-8") as out:
        transport.write(start_cmd)
        deadline = time.monotonic() + seconds
        try:
            while time.monotonic() < deadline:
                chunk = transport.read_available()
                if not chunk:
                    continue
                records, restart = log.feed(chunk, time.time())
                for record in records:
                    out.write(json.dumps(record) + "\n")
                if restart:
                    transport.write(start_cmd)
        finally:
            transport.write(b"\r")  # any character ends monitor mode
            time.sleep(0.2)
    return log


def _ids(text: str) -> list[str]:
    return [t.strip().upper() for t in text.split(",") if t.strip()]


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="Read-only vLinker tools")
    sub = p.add_subparsers(dest="cmd", required=True)
    for name in ("selftest", "modules", "dtc", "sniff"):
        s = sub.add_parser(name)
        s.add_argument("--port", required=True)
        if name == "dtc":
            s.add_argument("--hs-modules", default="7E0,7E1")
            s.add_argument("--ms-modules", default="")
        if name == "sniff":
            s.add_argument("--bus", choices=("hs", "ms"), required=True)
            s.add_argument("--seconds", type=float, default=60)
            s.add_argument("--allow-ack", action="store_true", help="sniff even if silent mode is refused")
    args = p.parse_args(argv)

    transport = SerialTransport(args.port)
    transport.connect()
    out_path = _out_path(f"vlinker-{args.cmd}")
    probe = None
    try:
        if args.cmd == "selftest":
            initialize(transport)
            result = selftest(transport)
            out_path.write_text(json.dumps(result, indent=2), encoding="utf-8")
            print(json.dumps(result, indent=2))
        elif args.cmd == "sniff":
            initialize(transport)
            log = sniff(transport, args.bus, args.seconds, out_path, args.allow_ack)
            print(f"{log.frames} frames, {log.overflows} buffer overflows")
        else:
            probe = Probe(transport, out_path)
            print("protocol:", probe.setup())
            if args.cmd == "modules":
                ms = identify_adapter(transport)["stn"]
                for bus, found in scan_modules(probe, ms).items():
                    print(f"{bus.upper()}-CAN modules:", ", ".join(found) or "none")
            else:
                read_codes(probe, _ids(args.hs_modules), _ids(args.ms_modules))
        print("saved to", out_path)
    finally:
        restore(transport)
        if probe:
            probe.close()
        transport.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
