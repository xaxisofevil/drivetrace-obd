"""
Clears diagnostic trouble codes. This is the only tool in pc_logger that writes to the car, and it
is kept apart from the read-only probe on purpose.

    python -m pc_logger.clear_dtcs --port COM10 --clear
    python -m pc_logger.clear_dtcs --port COM10 --clear --bus ms --module 726

The first form sends mode 04 (emissions codes); the second sends UDS 14 to one module. Both read and
save the codes first, then ask for the word CLEAR at an interactive prompt. Mode 04 also resets
readiness monitors and learned fuel trims.
"""

from __future__ import annotations

import argparse
import sys

from .probe import Probe, _out_path
from .stn import ask, restore
from .transport import SerialTransport
from .vlinker import flow_control

CONFIRM_WORD = "CLEAR"


def clear(probe: Probe, module: str | None, confirm=input, interactive: bool = True) -> bool:
    """Returns True when the clear request was sent."""
    if module:
        flow_control(probe.t, module)
        saved = [probe._send_uds(module, "1902FF")]
        request, header, target = "14FFFFFF", module, f"module {module} ({probe.bus.upper()}-CAN)"
    else:
        saved = [probe._send_uds("7DF", s) for s in ("03", "07", "0A")]
        request, header, target = "04", "7DF", "all emissions modules (resets monitors and fuel trims)"
    if not any(r["status"] == "positive" for r in saved):
        print("Could not read the codes, so nothing was cleared.")
        return False
    for record in saved:
        print(f"  saved {record['request']}: {record['raw'][:100]}")
    if not interactive:
        print("Not an interactive terminal; nothing was cleared.")
        return False
    if confirm(f"Type {CONFIRM_WORD} to clear codes on {target}: ").strip() != CONFIRM_WORD:
        print("Not confirmed; nothing was cleared.")
        return False
    ask(probe.t, f"ATSH{header}")
    reply = ask(probe.t, request, timeout_s=10.0)
    probe._log({"header": header, "request": request, "raw": reply, "bus": probe.bus})
    print("reply:", reply or "none")
    return True


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="Clear DTCs (writes to the car)")
    p.add_argument("--port", required=True)
    p.add_argument("--clear", action="store_true", help="required; without it nothing happens")
    p.add_argument("--module", help="request ID for a UDS clear of one module")
    p.add_argument("--bus", choices=("hs", "ms"), default="hs")
    args = p.parse_args(argv)
    if not args.clear:
        p.error("pass --clear to clear codes")
    if args.bus == "ms" and not args.module:
        p.error("--bus ms needs --module")

    transport = SerialTransport(args.port)
    transport.connect()
    out_path = _out_path("cleared-dtcs")
    probe = Probe(transport, out_path)
    try:
        probe.setup()
        if args.bus == "ms":
            probe.use_ms_can()
        clear(probe, args.module.upper() if args.module else None, interactive=sys.stdin.isatty())
        print("codes saved to", out_path)
    finally:
        restore(transport)
        probe.close()
        transport.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
