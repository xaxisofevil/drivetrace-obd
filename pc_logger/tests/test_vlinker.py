import pytest

from pc_logger import clear_dtcs
from pc_logger.probe import READ_ONLY_SERVICES, Probe
from pc_logger.stn import identify_adapter, is_ms_can_description, select_ms_can
from pc_logger.vlinker import MonitorLog, read_codes


class Fake:
    def __init__(self, replies=None, default="OK"):
        self.sent = []
        self.replies = replies or {}
        self.default = default

    def send_command(self, cmd, timeout_s=None):
        self.sent.append(cmd)
        return self.replies.get(cmd, self.default), 1


def test_plain_elm_never_gets_ms_can():
    fake = Fake(default="?")
    info = identify_adapter(fake)
    assert not info["stn"]
    assert select_ms_can(fake, info) is None
    assert not any(c.startswith("STP") for c in fake.sent)


def test_preset_is_confirmed_by_description():
    class Presets(Fake):
        preset = None

        def send_command(self, cmd, timeout_s=None):
            self.sent.append(cmd)
            if cmd == "STPRS":
                return {"53": "SW CAN (ISO 11898)", "61": "MS CAN (ISO 15765, 11/125)"}[self.preset], 1
            if cmd.startswith("STP"):
                self.preset = cmd[3:]
            return "OK", 1

    selected = select_ms_can(Presets(), {"stn": True, "vgate": False})
    assert selected["preset"] == "61" and selected["verified"]


def test_wrong_bus_descriptions_are_rejected():
    assert is_ms_can_description("MS CAN (ISO 15765, 11-bit, 125kbps)")
    assert not is_ms_can_description("SW CAN (ISO 15765, 33.3kbps)")
    assert not is_ms_can_description("MS CAN (ISO 11898 raw)")
    assert not is_ms_can_description("HS CAN (ISO 15765, 500kbps)")


def test_monitor_log_splits_lines_and_flags_overflow():
    log = MonitorLog("ms")
    first, restart = log.feed(b"433 00 11 22\r4", 1.0)
    assert [r["frame"] for r in first] == ["433 00 11 22"] and not restart
    second, restart = log.feed(b"34 AA\rBUFFER FULL\r>", 2.0)
    assert second[0]["frame"] == "434 AA" and restart and log.overflows == 1


def test_dtc_read_sends_only_read_services(tmp_path):
    fake = Fake(default="NO DATA")
    probe = Probe(fake, tmp_path / "o.jsonl")
    read_codes(probe, ["7E0"], [])
    requests = [c for c in fake.sent if not c.startswith("AT")]
    assert requests == ["03", "07", "0A", "1902FF"]
    assert all(int(r[:2], 16) in READ_ONLY_SERVICES for r in requests)
    probe.close()


def test_clear_services_are_not_on_the_read_only_list():
    assert 0x04 not in READ_ONLY_SERVICES and 0x14 not in READ_ONLY_SERVICES


@pytest.mark.parametrize("typed,interactive,mode03,sent", [
    ("CLEAR", True, "7E804430101", True),
    ("clear", True, "7E804430101", False),
    ("CLEAR", False, "7E804430101", False),
    ("CLEAR", True, "NO DATA", False),
])
def test_clear_needs_saved_codes_and_typed_confirmation(tmp_path, typed, interactive, mode03, sent):
    fake = Fake({"03": mode03, "07": "NO DATA", "0A": "NO DATA"})
    probe = Probe(fake, tmp_path / "o.jsonl")
    assert clear_dtcs.clear(probe, None, confirm=lambda _: typed, interactive=interactive) is sent
    assert ("04" in fake.sent) is sent
    probe.close()


def test_clear_requires_the_flag():
    with pytest.raises(SystemExit):
        clear_dtcs.main(["--port", "COM99"])
