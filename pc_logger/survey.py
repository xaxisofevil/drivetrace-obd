"""
Read-only survey of everything a car's modules will tell an OBD adapter, for finding values that
no standard PID covers (oil pressure, battery state, sensor health, and so on).

It builds on the probe in `probe.py` and keeps its guarantee: only the services on the probe's
read-only list can be sent. Every positive and negative reply is kept verbatim; silent requests are
counted but not stored, so a full sweep stays a manageable file. Meaning has to be worked out from
the bytes, and the `track` and `analyze` steps exist for that: log candidate values while the engine
does known things, then rank the bytes by how they move with RPM and temperature.

Run with the car parked and the ignition on (engine running for `track`). Disconnect the phone from
the adapter first; a classic-Bluetooth adapter takes one client. Typical order:

    python -m pc_logger.survey all     --port COM5 --name run1            # discover, identify, mode 01/09, DTCs
    python -m pc_logger.survey dids    --port COM5 --name run1 --module 7E0 --preset mazda
    python -m pc_logger.survey dids    --port COM5 --name run1 --module 7E0 --preset full --wait-ms 80
    python -m pc_logger.survey track   --port COM5 --name run1 --seconds 600     # engine running, vary RPM
    python -m pc_logger.survey analyze --name run1

`dids` resumes where it stopped when run again with the same --name. `--bus ms` runs any step on MS-CAN
(needs the vLinker FD or another STN-style adapter). `compare` lists values that differ between two
sweeps, for example key-on against engine idling.

Time: a silent request waits the full --wait-ms, so a 65536-DID sweep of one module takes about
(wait-ms x 65536) milliseconds; at 80 ms that is roughly 1.5 hours. Start with the presets.
"""

from __future__ import annotations

import argparse
import csv
import json
import statistics
import sys
import time
from pathlib import Path

from .probe import Probe
from .stn import restore
from .transport import SerialTransport

# Inclusive DID ranges, most promising first. Mazda has been seen answering at 2A05, 280F and C901.
PRESETS: dict[str, list[tuple[int, int]]] = {
    "ident": [(0xF000, 0xF1FF)],
    "mazda": [(0xF000, 0xF1FF), (0x2000, 0x2FFF), (0xC000, 0xCFFF), (0x0000, 0x0FFF)],
    "full": [(0xF000, 0xF1FF), (0x2000, 0x2FFF), (0xC000, 0xCFFF), (0x0000, 0x0FFF), (0x1000, 0x1FFF),
             (0x3000, 0xBFFF), (0xD000, 0xEFFF), (0xF200, 0xFFFF)],
}

DEFAULT_MODULES = ["7E0", "7E1", "720", "726", "751"]
# OBD-II readings logged alongside every tracked DID, so values can be matched to what the engine did.
TRACK_PIDS = {"rpm": "010C", "coolant": "0105", "speed": "010D", "load": "0104", "throttle": "0111"}


# --------------------------------------------------------------------------------------------
# Reply parsing
# --------------------------------------------------------------------------------------------

def reply_data(raw: str, service: int, did: str | None = None) -> bytes | None:
    """The data bytes of the first positive reply to `service` in `raw` (headers on, spaces off:
    each line is a 3-digit CAN id then an ISO-TP frame). For Mode 22 the DID echo is removed, so
    the result is only the value. Single frames, and first frames with their consecutive frames
    joined, are handled. None when no positive reply is present."""
    messages: dict[str, bytearray] = {}
    lengths: dict[str, int] = {}
    order: list[str] = []
    for line in raw.upper().split():
        if len(line) < 5 or len(line) % 2 == 0 or not all(c in "0123456789ABCDEF" for c in line):
            continue
        can_id, frame = line[:3], bytes.fromhex(line[3:])
        kind = frame[0] >> 4
        if kind == 0:
            messages[can_id] = bytearray(frame[1:1 + (frame[0] & 0x0F)])
            lengths[can_id] = len(messages[can_id])
            order.append(can_id)
        elif kind == 1 and len(frame) >= 3:
            messages[can_id] = bytearray(frame[2:])
            lengths[can_id] = ((frame[0] & 0x0F) << 8) | frame[1]
            order.append(can_id)
        elif kind == 2 and can_id in messages:
            messages[can_id].extend(frame[1:])
    for can_id in order:
        payload = bytes(messages[can_id][: lengths[can_id]])
        if not payload or payload[0] != service + 0x40:
            continue
        out = payload[1:]
        if service == 0x22 and did:
            want = bytes.fromhex(did)
            if out[: len(want)] != want:
                continue
            out = out[len(want):]
        return out
    return None


# --------------------------------------------------------------------------------------------
# Survey steps
# --------------------------------------------------------------------------------------------

class Survey:
    def __init__(self, probe: Probe, run_dir: Path):
        self.probe = probe
        self.dir = run_dir
        self.dir.mkdir(parents=True, exist_ok=True)
        self.progress_path = run_dir / "progress.json"
        self.progress = json.loads(self.progress_path.read_text()) if self.progress_path.exists() else {}

    def set_wait(self, wait_ms: int) -> None:
        """ATST takes units of 4 ms (hex byte). Too short and a slow module reads as absent."""
        units = max(1, min(0xFF, wait_ms // 4))
        self.probe.t.send_command(f"ATST{units:02X}", timeout_s=3.0)

    def _save_progress(self) -> None:
        self.progress_path.write_text(json.dumps(self.progress))

    def engine_ready(self) -> bool:
        """The key must be on: the engine module answers a supported-PIDs request."""
        rec = self.probe._send_uds("7E0", "0100")
        return rec["status"] == "positive"

    def mode01(self, header: str = "7E0") -> dict[str, bytes]:
        """Supported-PID bitmaps (0100, 0120, ... chained) and a read of every supported PID."""
        found: list[int] = []
        base = 0x00
        while base <= 0xE0:
            rec = self.probe._send_uds(header, f"01{base:02X}")
            data = reply_data(rec["raw"], 0x01)
            if not data or len(data) < 5:
                break
            mask = int.from_bytes(data[1:5], "big")
            found += [base + i + 1 for i in range(32) if mask & (1 << (31 - i))]
            if not mask & 1:  # bit 0 of the bitmap says whether the next block exists
                break
            base += 0x20
        values: dict[str, bytes] = {}
        for pid in found:
            if pid % 0x20 == 0:
                continue
            rec = self.probe._send_uds(header, f"01{pid:02X}")
            data = reply_data(rec["raw"], 0x01)
            if data:
                values[f"{pid:02X}"] = data[1:]
        print(f"  mode 01 on {header}: {len(found)} PIDs supported, {len(values)} read")
        return values

    def mode09(self, header: str = "7E0") -> None:
        for pid in ("00", "02", "04", "06", "08", "0A"):
            self.probe._send_uds(header, f"09{pid}")

    def dtcs(self, headers: list[str]) -> None:
        """UDS 19 02 FF: every stored code and its status byte, from each module."""
        for header in headers:
            rec = self.probe._send_uds(header, "1902FF")
            print(f"  DTC read on {header}: {rec['status']}")

    def dids(self, header: str, ranges: list[tuple[int, int]], wait_ms: int) -> int:
        """Mode 22 sweep of `ranges` on one module. Resumes from the saved position. Silent requests
        are not stored. Stops after 20 consecutive adapter errors."""
        self.set_wait(wait_ms)
        key = f"dids-{header}"
        done = self.progress.get(key, {})
        positives = 0
        errors = 0
        started = time.monotonic()
        for lo, hi in ranges:
            span = f"{lo:04X}-{hi:04X}"
            start = max(lo, done.get(span, lo - 1) + 1)
            for did in range(start, hi + 1):
                rec = self.probe._send_uds(header, f"22{did:04X}", log_silent=False)
                if rec["status"] == "adapter_error":
                    errors += 1
                    if errors >= 20:
                        print("  too many adapter errors, stopping; check the link and rerun to resume")
                        return positives
                else:
                    errors = 0
                if rec["status"] == "positive":
                    positives += 1
                    value = reply_data(rec["raw"], 0x22, f"{did:04X}")
                    print(f"  {header} {did:04X}: {value.hex() if value is not None else rec['raw'][:60]}")
                if did % 256 == 255 or did == hi:
                    done[span] = did
                    self.progress[key] = done
                    self._save_progress()
                    elapsed = time.monotonic() - started
                    print(f"  ...{header} {did:04X} ({elapsed / 60:.1f} min elapsed, {positives} positive)")
        self.progress[key] = done
        self._save_progress()
        return positives

    # ---------------- track ----------------

    def track(self, targets: list[tuple[str, str]], seconds: float, interval_s: float, out_csv: Path) -> int:
        """Reads each (header, DID) plus the OBD-II reference PIDs in a loop and writes one CSV row
        per pass. The reference PIDs are what `analyze` correlates the unknown bytes against."""
        rows = 0
        header_row = ["t_s"] + list(TRACK_PIDS) + [f"{h}:{d}" for h, d in targets]
        with out_csv.open("w", newline="", encoding="utf-8") as fh:
            writer = csv.writer(fh)
            writer.writerow(header_row)
            t0 = time.monotonic()
            while time.monotonic() - t0 < seconds:
                row: list[object] = [f"{time.monotonic() - t0:.2f}"]
                for pid in TRACK_PIDS.values():
                    rec = self.probe._send_uds("7E0", pid, log_silent=False)
                    data = reply_data(rec["raw"], 0x01)
                    row.append(data[1:].hex() if data else "")
                for header, did in targets:
                    rec = self.probe._send_uds(header, f"22{did}", log_silent=False)
                    data = reply_data(rec["raw"], 0x22, did)
                    row.append(data.hex() if data is not None else "")
                writer.writerow(row)
                fh.flush()
                rows += 1
                time.sleep(interval_s)
        return rows


# --------------------------------------------------------------------------------------------
# Offline analysis
# --------------------------------------------------------------------------------------------

def _decode_reference(name: str, hexval: str) -> float | None:
    if not hexval:
        return None
    raw = bytes.fromhex(hexval)
    if name == "rpm" and len(raw) >= 2:
        return int.from_bytes(raw[:2], "big") / 4.0
    if name == "coolant" and raw:
        return raw[0] - 40.0
    if name in ("speed",) and raw:
        return float(raw[0])
    if name in ("load", "throttle") and raw:
        return raw[0] * 100.0 / 255.0
    return None


def _corr(a: list[float], b: list[float]) -> float | None:
    if len(a) < 5 or statistics.pstdev(a) == 0 or statistics.pstdev(b) == 0:
        return None
    return statistics.correlation(a, b)


def analyze_track(csv_path: Path) -> list[dict]:
    """For every tracked DID, tries each byte and each big-endian byte pair as a signal and
    correlates it with RPM and coolant temperature. Oil pressure typically rises with RPM and
    falls as the oil warms, so a candidate with positive RPM and negative coolant correlation is
    flagged. Returns candidates sorted by the strength of the RPM correlation."""
    with csv_path.open(newline="", encoding="utf-8") as fh:
        rows = list(csv.DictReader(fh))
    columns = [c for c in rows[0].keys() if ":" in c] if rows else []
    results: list[dict] = []
    for col in columns:
        series: dict[str, list[tuple[int, float]]] = {}
        for i, row in enumerate(rows):
            raw = row[col]
            if not raw:
                continue
            data = bytes.fromhex(raw)
            for n in range(len(data)):
                series.setdefault(f"byte{n}", []).append((i, float(data[n])))
            for n in range(len(data) - 1):
                series.setdefault(f"u16@{n}", []).append((i, float(int.from_bytes(data[n:n + 2], "big"))))
        for name, points in series.items():
            idx = [i for i, _ in points]
            vals = [v for _, v in points]
            if len(set(vals)) < 3:
                continue
            rpm = [_decode_reference("rpm", rows[i]["rpm"]) for i in idx]
            cool = [_decode_reference("coolant", rows[i]["coolant"]) for i in idx]
            pairs_rpm = [(v, r) for v, r in zip(vals, rpm) if r is not None]
            pairs_cool = [(v, c) for v, c in zip(vals, cool) if c is not None]
            c_rpm = _corr([p[0] for p in pairs_rpm], [p[1] for p in pairs_rpm]) if pairs_rpm else None
            c_cool = _corr([p[0] for p in pairs_cool], [p[1] for p in pairs_cool]) if pairs_cool else None
            if c_rpm is None:
                continue
            results.append({
                "did": col, "signal": name, "min": min(vals), "max": max(vals),
                "corr_rpm": round(c_rpm, 3),
                "corr_coolant": None if c_cool is None else round(c_cool, 3),
                "oil_pressure_like": c_rpm >= 0.5 and (c_cool is None or c_cool <= 0.0),
            })
    results.sort(key=lambda r: -abs(r["corr_rpm"]))
    return results


def compare_sweeps(a: Path, b: Path) -> list[tuple[str, str, str, str]]:
    """DIDs positive in both files whose value differs: (header, did, value_a, value_b)."""
    def load(path: Path) -> dict[tuple[str, str], str]:
        out: dict[tuple[str, str], str] = {}
        for line in path.read_text(encoding="utf-8").splitlines():
            rec = json.loads(line)
            if rec.get("status") != "positive" or not rec["request"].startswith("22"):
                continue
            did = rec["request"][2:]
            value = reply_data(rec["raw"], 0x22, did)
            out[(rec["header"], did)] = value.hex() if value is not None else rec["raw"]
        return out
    left, right = load(a), load(b)
    return [(h, d, left[(h, d)], right[(h, d)]) for (h, d) in sorted(left.keys() & right.keys())
            if left[(h, d)] != right[(h, d)]]


# --------------------------------------------------------------------------------------------
# Command line
# --------------------------------------------------------------------------------------------

def _ranges(preset: str, start: str | None, end: str | None) -> list[tuple[int, int]]:
    if start and end:
        return [(int(start, 16), int(end, 16))]
    return PRESETS[preset]


def _open(args) -> tuple[SerialTransport, Probe, Survey]:
    transport = SerialTransport(args.port)
    transport.connect()
    run_dir = Path("survey_out") / args.name
    run_dir.mkdir(parents=True, exist_ok=True)
    probe = Probe(transport, run_dir / f"{args.cmd}-{time.strftime('%Y%m%d-%H%M%S')}.jsonl")
    print("protocol:", probe.setup())
    if args.bus == "ms":
        print("MS-CAN:", probe.use_ms_can())
    return transport, probe, Survey(probe, run_dir)


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="Read-only survey of OBD modules")
    sub = p.add_subparsers(dest="cmd", required=True)

    def common(s, port=True):
        if port:
            s.add_argument("--port", required=True)
            s.add_argument("--bus", choices=("hs", "ms"), default="hs")
        s.add_argument("--name", required=True, help="run folder under survey_out/, reused to resume")

    s = sub.add_parser("all", help="discover modules, identify them, read mode 01 and 09, read DTCs")
    common(s)
    s = sub.add_parser("dids", help="mode 22 sweep of one module, resumable")
    common(s)
    s.add_argument("--module", required=True, help="request ID, e.g. 7E0")
    s.add_argument("--preset", choices=sorted(PRESETS), default="mazda")
    s.add_argument("--start")
    s.add_argument("--end")
    s.add_argument("--wait-ms", type=int, default=100)
    s = sub.add_parser("track", help="log chosen DIDs next to RPM and coolant while the engine runs")
    common(s)
    s.add_argument("--targets", help="HEADER:DID,... default: every positive DID of this run's sweeps")
    s.add_argument("--seconds", type=float, default=300)
    s.add_argument("--interval", type=float, default=0.0)
    s = sub.add_parser("analyze", help="rank tracked bytes by correlation with RPM and coolant")
    common(s, port=False)
    s.add_argument("--top", type=int, default=25)
    s = sub.add_parser("compare", help="DIDs whose value differs between two sweep files")
    s.add_argument("a")
    s.add_argument("b")
    args = p.parse_args(argv)

    if args.cmd == "compare":
        for h, d, va, vb in compare_sweeps(Path(args.a), Path(args.b)):
            print(f"{h} {d}: {va} -> {vb}")
        return 0
    if args.cmd == "analyze":
        csvs = sorted((Path("survey_out") / args.name).glob("track-*.csv"))
        if not csvs:
            print("no track CSV in that run")
            return 1
        for r in analyze_track(csvs[-1])[: args.top]:
            flag = "  <- oil-pressure-like" if r["oil_pressure_like"] else ""
            print(f"{r['did']:>12} {r['signal']:>8}  rpm {r['corr_rpm']:+.2f}  coolant {r['corr_coolant']}  "
                  f"range {r['min']:.0f}-{r['max']:.0f}{flag}")
        return 0

    transport, probe, survey = _open(args)
    try:
        if args.cmd != "track" and not survey.engine_ready():
            print("engine module did not answer; turn the ignition on and check the adapter")
            return 1
        if args.cmd == "all":
            found = probe.discover()
            print("answering request IDs:", ", ".join(found) or "none")
            probe.identify(found)
            survey.mode01("7E0")
            survey.mode09("7E0")
            survey.dtcs(found)
        elif args.cmd == "dids":
            n = survey.dids(args.module.upper(), _ranges(args.preset, args.start, args.end), args.wait_ms)
            print(f"done: {n} positive replies")
        elif args.cmd == "track":
            if args.targets:
                targets = [tuple(t.upper().split(":")) for t in args.targets.split(",")]
            else:
                targets = []
                for path in sorted(survey.dir.glob("dids-*.jsonl")):
                    for line in path.read_text(encoding="utf-8").splitlines():
                        rec = json.loads(line)
                        if rec.get("status") == "positive" and rec["request"].startswith("22"):
                            t = (rec["header"], rec["request"][2:])
                            if t not in targets:
                                targets.append(t)
            if not targets:
                print("no targets: run `dids` first or pass --targets")
                return 1
            out_csv = survey.dir / f"track-{time.strftime('%Y%m%d-%H%M%S')}.csv"
            print(f"tracking {len(targets)} DIDs for {args.seconds:.0f} s into {out_csv}")
            rows = survey.track(targets, args.seconds, args.interval, out_csv)
            print(f"{rows} passes logged")
    finally:
        restore(transport)
        probe.close()
        transport.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
