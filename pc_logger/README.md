# PC drive logger

A Windows/Python alternative to the Android app: connects to a paired
OBD adapter (ELM327-compatible or STN) over its Bluetooth virtual COM port and polls the same tiered PID
list (see `pids.py`), writing the same `samples_long.csv` / `events.csv` /
`metadata.json` schema as the app's CSV export, so `scripts/analyze_drive.py`
works against either logger's output unmodified.

Reuses the design already proven in the Android app (`app/src/main/kotlin/.../obd/`):
same PID tiers, same drop-after-repeated-failures behavior, same
exponential-backoff reconnect, same one-time VIN/DTC reads at session start.
The difference is transport: Windows exposes a paired Bluetooth Classic SPP
device as a plain COM port, so this is regular `pyserial`, no Bluetooth API
or Android toolchain involved.

There's no GPS here. Run GPSLogger on your phone during the drive (same as
originally planned) and pass its CSV export to the analysis script with
`--gps`; alignment happens by wall clock, not a shared monotonic timer,
since the laptop and phone don't share one.

## Setup

```powershell
cd projects\drivetrace-obd
python -m venv .venv
.venv\Scripts\pip install -r requirements.txt
```

## Pair the adapter

Pair the adapter in Windows Settings > Bluetooth & devices like any other
Bluetooth device. Windows will assign it a COM port automatically.

## Run

```powershell
.venv\Scripts\python -m pc_logger.main --list-ports
.venv\Scripts\python -m pc_logger.main --port COM5
```

Press Enter to stop; Ctrl+C also works. Output goes to
`data\raw\pc_session_<timestamp>\` unless `--out` is given.

## Analyze

```powershell
.venv\Scripts\python scripts\analyze_drive.py data\raw\pc_session_<ts> --gps path\to\gpslogger_export.csv
```

## Tests

```powershell
.venv\Scripts\python -m pytest pc_logger\tests\ -v
```

Covers the PID parse formulas, DTC/VIN decoding, and ELM response parsing
(SEARCHING/NO DATA/short-response handling) against known byte sequences.
These don't need real hardware; they're the same kind of coverage the
blueprint's ELM327-emulator tests were meant to provide for the Android app.

## What's not yet verified against real hardware

Everything above is unit-tested or schema-validated, but nothing has talked
to an actual ELM327 yet. The first real test is a parked session: pair the
adapter, run with the engine on, and confirm RPM/speed/coolant/voltage all
populate sensibly before trusting it on the road.

## Diagnostic probe

`python -m pc_logger.probe` is a read-only explorer for modules beyond the engine ECU:
`discover` finds which CAN request IDs answer, `candidates` tries the known TPMS requests,
and `sweep` walks a range of Mode 22 data identifiers on one module. Replies are logged
verbatim to `probe_out/*.jsonl`. Only read services leave the tool (see `READ_ONLY_SERVICES`
in `probe.py`). Run it parked with the ignition on and the phone disconnected from the adapter.

## vLinker FD first-day runbook

Pair the adapter in Windows (the Bluetooth 3.0 entry, likely named "vLinker FD"; try PIN 1234 if
asked). Find its outgoing COM port with `python -m pc_logger.probe list-ports` and the COM Ports tab
of Bluetooth settings. Car parked, ignition on, phone disconnected from the adapter. Run from the
repo root, replacing COM10:

    python -m pc_logger.vlinker selftest --port COM10
    python -m pc_logger.vlinker modules --port COM10
    python -m pc_logger.probe candidates --port COM10 --bus ms
    python -m pc_logger.vlinker dtc --port COM10 --ms-modules 720,726
    python -m pc_logger.vlinker sniff --port COM10 --bus ms --seconds 60

In `selftest`, check that `adapter.stn` is true and `ms_select.verified` is true. Pass the MS-CAN IDs
that `modules` lists to `--ms-modules`. If `candidates` finds nothing, sweep a module that answered:
`python -m pc_logger.probe sweep --port COM10 --bus ms --module 720 --start 2A00 --end 2AFF`.
All of the above is read-only. Output lands in `probe_out/`.

Clearing codes writes to the car and is a separate tool:
`python -m pc_logger.clear_dtcs --port COM10 --clear`. It saves the codes and asks you to type CLEAR.
Mode 04 also resets fuel trims and readiness monitors, which would disturb the fuel-trim
investigation.

Unverified until run on the adapter: the MS-CAN preset number, STPRS wording, silent monitoring
support, and whether the OBD port carries MS-CAN traffic on this car.

## Survey: finding values no standard PID covers

`python -m pc_logger.survey` sweeps a car's modules for everything they will report, read-only (the
probe's service whitelist applies). Steps, in order:

    python -m pc_logger.survey all     --port COM5 --name run1     # discover modules, identify, mode 01/09, DTCs
    python -m pc_logger.survey dids    --port COM5 --name run1 --module 7E0 --preset mazda
    python -m pc_logger.survey track   --port COM5 --name run1 --seconds 600   # engine running; vary RPM
    python -m pc_logger.survey analyze --name run1
    python -m pc_logger.survey compare survey_out/run1/dids-A.jsonl survey_out/run1/dids-B.jsonl

`dids` stores only positive and negative replies and resumes from `progress.json` when rerun with the
same `--name`. Presets: `ident`, `mazda` (F000-F1FF, 2000-2FFF, C000-CFFF, 0000-0FFF), `full` (the whole
16-bit range, about 1.5 hours per module at `--wait-ms 80`). `track` logs every positive DID next to RPM
and coolant temperature; `analyze` ranks each byte and byte pair by correlation with them and flags
values that rise with RPM and fall as the engine warms, which is how an oil pressure value would behave.
Run `compare` on a key-on sweep and an engine-idling sweep to see which values only exist while running.
