"""
Adapter identification and CAN bus selection for ELM327 and STN-style adapters (vLinker, OBDLink).

MS-CAN preset numbers differ by firmware: OBDLink's reference lists STP 53 as MS-CAN ISO 15765,
a third-party vLinker project lists STP 61 (and 53 as single-wire CAN). So a preset is selected
and then confirmed against the adapter's own description (STPRS) before anything is sent on it.
Selecting a protocol puts nothing on the bus.
"""

from __future__ import annotations

import re

from .transport import ObdTimeoutError


def ask(transport, command: str, timeout_s: float = 3.0) -> str:
    try:
        reply, _ = transport.send_command(command, timeout_s=timeout_s)
    except ObdTimeoutError:
        return ""
    return reply.strip()


def supported(reply: str) -> bool:
    return bool(reply) and "?" not in reply


def identify_adapter(transport) -> dict:
    info = {name: ask(transport, cmd) for name, cmd in
            (("ati", "ATI"), ("device", "AT@1"), ("sti", "STI"), ("stdi", "STDI"), ("vtvers", "VTVERS"))}
    info["stn"] = supported(info["sti"])
    text = f"{info['device']} {info['stdi']}".lower()
    info["vgate"] = supported(info["vtvers"]) or "vgate" in text or "vlinker" in text
    return info


def ms_can_candidates(info: dict) -> list[str]:
    return ["61", "53"] if info.get("vgate") else ["53", "61"]


def is_ms_can_description(description: str) -> bool:
    d = description.upper()
    if "SW" in d or "SINGLE" in d or "11898" in d:
        return False
    return bool(re.search(r"MS[- _]?CAN", d)) or ("15765" in d and "125" in d)


def select_ms_can(transport, info: dict) -> dict | None:
    """Returns {preset, description, verified} with the adapter left on MS-CAN, or None."""
    if not info.get("stn"):
        return None
    candidates = ms_can_candidates(info)
    for preset in candidates:
        if "OK" not in ask(transport, f"STP{preset}").upper():
            continue
        description = ask(transport, "STPRS")
        if supported(description):
            if is_ms_can_description(description):
                return {"preset": preset, "description": description, "verified": True}
        elif preset == candidates[0]:
            return {"preset": preset, "description": "", "verified": False}
    return None


def select_hs_can(transport) -> bool:
    return "OK" in ask(transport, "ATSP6").upper()


def restore(transport) -> None:
    """A reset drops every protocol, header, filter and flow-control change."""
    ask(transport, "ATZ", timeout_s=5.0)
