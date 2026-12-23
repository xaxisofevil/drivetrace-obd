import csv
import json

from pc_logger.probe import Probe
from pc_logger.survey import PRESETS, Survey, analyze_track, compare_sweeps, reply_data


def test_reply_data_single_frame_strips_the_did():
    assert reply_data("72804622A05B7", 0x22, "2A05").hex() == "b7"


def test_reply_data_multi_frame_is_joined():
    raw = "7E8101262F188505834 7E8214D4B3231383853 7E8224344454647"
    # length 0x12 = 18 bytes: 62 F188 + 15 data bytes
    data = reply_data(raw, 0x22, "F188")
    assert data is not None and data.hex().startswith("505834")
    assert len(data) == 18 - 3


def test_reply_data_ignores_negative_and_silent():
    assert reply_data("7E8037F2231", 0x22, "F187") is None
    assert reply_data("NO DATA", 0x22, "F187") is None


def test_reply_data_mode01():
    assert reply_data("7E8034105 7B".replace(" ", ""), 0x01).hex() == "057b"


class _Fake:
    """Answers 220102 and 2A05 on 7E0, and logs everything sent."""

    def __init__(self):
        self.sent = []

    def send_command(self, cmd, timeout_s=None):
        self.sent.append(cmd)
        if cmd == "220102":
            return "7E8056201023344", 5
        if cmd == "222A05":
            return "7E804622A05B7", 5
        return "NO DATA", 1


def test_sweep_stores_only_replies_and_resumes(tmp_path):
    fake = _Fake()
    probe = Probe(fake, tmp_path / "out.jsonl")
    survey = Survey(probe, tmp_path / "run")
    n = survey.dids("7E0", [(0x0100, 0x01FF)], 100)
    assert n == 1
    probe.close()
    lines = (tmp_path / "out.jsonl").read_text().splitlines()
    assert len(lines) == 1 and json.loads(lines[0])["request"] == "220102"
    # one ATSH for the whole sweep, then the requests
    assert fake.sent.count("ATSH7E0") == 1
    assert fake.sent[0] == "ATST19"
    # a second run with the same folder has nothing left to do
    fake2 = _Fake()
    survey2 = Survey(Probe(fake2, tmp_path / "out2.jsonl"), tmp_path / "run")
    assert survey2.dids("7E0", [(0x0100, 0x01FF)], 100) == 0
    assert [c for c in fake2.sent if c.startswith("22")] == []


def test_write_services_still_blocked(tmp_path):
    probe = Probe(_Fake(), tmp_path / "o.jsonl")
    try:
        probe._send_uds("7E0", "2E1234AA")
    except ValueError:
        return
    raise AssertionError("a write request was sent")


def test_analyze_flags_a_signal_that_rises_with_rpm_and_falls_with_heat(tmp_path):
    path = tmp_path / "track.csv"
    with path.open("w", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(["t_s", "rpm", "coolant", "speed", "load", "throttle", "7E0:2222"])
        for i in range(30):
            rpm = 800 + i * 100
            coolant = 90 - i // 3 + 40  # raw coolant byte: falls over the run
            pressure = 20 + i * 3        # rises with rpm
            w.writerow([i, f"{int(rpm * 4):04x}", f"{coolant:02x}", "00", "00", "00", f"{pressure:02x}"])
    top = analyze_track(path)[0]
    assert top["did"] == "7E0:2222" and top["corr_rpm"] > 0.99 and top["oil_pressure_like"]


def test_compare_lists_changed_values(tmp_path):
    def write(name, value):
        rec = {"header": "7E0", "request": "220102", "status": "positive", "raw": f"7E805620102{value}"}
        (tmp_path / name).write_text(json.dumps(rec) + "\n")
        return tmp_path / name
    diff = compare_sweeps(write("a.jsonl", "33"), write("b.jsonl", "44"))
    assert diff == [("7E0", "0102", "33", "44")]


def test_presets_are_valid_ranges():
    for ranges in PRESETS.values():
        assert all(0 <= lo <= hi <= 0xFFFF for lo, hi in ranges)
