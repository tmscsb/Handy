"""A whole dictation, through the same interface the app uses, with fake hardware."""

import threading
import time

import numpy as np
import pytest

from handy.coordinator import IDLE, RECORDING, TRANSCRIBING, Coordinator, Events
from handy.history import HistoryManager
from handy.settings import SettingsStore
from handy.transcription import ModelNotReady, TranscriptionResult

SPEECH = np.ones(16000, dtype=np.float32)


class Rig:
    """Everything the coordinator touches. `log` is what happened, in order."""

    def __init__(self, tmp_path):
        self.log: list[str] = []
        self.notices: list[str] = []
        self.typed: list[str] = []
        self.answer = lambda: "hello"
        self.while_starting = lambda: None  # runs while the start chime plays
        self.while_muting = lambda: None
        self.mic_error = None
        self.store = SettingsStore(tmp_path / "s.json")
        self.history = HistoryManager(tmp_path)
        self.coordinator = Coordinator(
            self.store, self, self.history, recorder=self, feedback=self, deliver=self.deliver,
            events=Events(state=lambda s: self.log.append(s), notice=lambda level, msg: self.notices.append(msg)))

    # recorder
    def start(self, device):
        if self.mic_error:
            raise self.mic_error
        self.log.append("mic on")

    def stop(self):
        self.log.append("mic off")
        return SPEECH

    def keep_open(self, keep, device):
        self.log.append(f"keep open {keep} {device}")

    def close(self):
        self.log.append("mic closed")

    # feedback
    def starting(self, settings):
        self.log.append("chime")
        self.while_starting()

    def started(self, settings):
        self.while_muting()
        self.log.append("mute")

    def stopped(self, settings):
        self.log.append("unmute")

    def cancelled(self):
        self.log.append("unmute")

    # transcriber
    def load(self, model_id, device):
        pass

    def transcribe(self, samples, settings):
        self.settings_used = settings
        return TranscriptionResult(self.answer(), "", "en", 1.0, 0.0)

    def deliver(self, text, settings):
        self.typed.append(text)

    def press(self, at=0.0):
        self.coordinator.on_shortcut("transcribe", True, at)

    def release(self, at):
        self.coordinator.on_shortcut("transcribe", False, at)

    def settle(self):
        wait_for(lambda: self.coordinator.state == IDLE and self.log[-1] == IDLE)


def wait_for(condition):
    deadline = time.monotonic() + 5
    while not condition():
        assert time.monotonic() < deadline, "timed out"
        time.sleep(0.005)


@pytest.fixture
def rig(tmp_path):
    return Rig(tmp_path)


def test_a_dictation_from_start_to_finish(rig):
    rig.coordinator.toggle()
    assert rig.coordinator.state == RECORDING
    rig.coordinator.toggle()
    rig.settle()
    # The chime must not be recorded or muted.
    assert rig.log == ["chime", "mic on", "mute", RECORDING, "mic off", "unmute", TRANSCRIBING, IDLE]
    assert rig.typed == ["hello"]
    assert rig.history.latest().transcription_text == "hello"


def test_a_tap_locks_recording_on_even_if_the_chime_delays_its_release(rig):
    # The release waits in the event queue until the chime is over; `at` is when it really happened.
    rig.while_starting = lambda: time.sleep(0.35)
    rig.press(at=10.0)
    rig.release(at=10.1)
    assert rig.coordinator.state == RECORDING
    rig.press(at=12.0)
    rig.settle()
    assert rig.typed == ["hello"]


def test_a_hold_records_until_release(rig):
    rig.press(at=10.0)
    rig.release(at=10.4)
    rig.settle()
    assert rig.typed == ["hello"]


def test_push_to_talk_stops_even_after_a_short_press(rig):
    rig.store.update(shortcut_activation="push_to_talk")
    rig.press(at=10.0)
    rig.release(at=10.1)
    rig.settle()
    assert rig.typed == ["hello"]


def test_toggle_ignores_releases(rig):
    rig.store.update(shortcut_activation="toggle")
    rig.press(at=10.0)
    rig.release(at=15.0)
    assert rig.coordinator.state == RECORDING


def test_cancel_while_recording(rig):
    rig.press()
    rig.coordinator.on_shortcut("cancel", True, 1.0)
    assert rig.log[-3:] == ["mic off", "unmute", IDLE]
    assert rig.typed == [] and rig.history.entries() == []


def test_cancel_while_transcribing_then_dictate_again(rig):
    first = threading.Event()
    done = threading.Event()

    def slow():
        first.wait(5)
        done.set()
        return "stale"

    rig.answer = slow
    rig.coordinator.toggle()
    rig.coordinator.toggle()
    rig.coordinator.cancel()
    assert rig.coordinator.state == IDLE

    rig.coordinator.toggle()
    first.set()
    assert done.wait(5)
    time.sleep(0.1)  # let the stale worker finish
    assert rig.coordinator.state == RECORDING
    rig.answer = lambda: "fresh"
    rig.coordinator.toggle()
    rig.settle()
    assert rig.typed == ["fresh"]


def test_cancel_during_the_chime_never_opens_the_microphone(rig):
    rig.while_starting = rig.coordinator.cancel
    rig.coordinator.toggle()
    assert rig.coordinator.state == IDLE
    assert "mic on" not in rig.log and rig.log[-1] == IDLE


def test_cancel_while_muting_does_not_leave_the_output_muted(rig):
    rig.while_muting = rig.coordinator.cancel
    rig.coordinator.toggle()
    assert rig.coordinator.state == IDLE
    assert rig.log[-2:] == ["mute", "unmute"] and RECORDING not in rig.log


def test_stop_during_the_chime_drops_the_dictation(rig):
    rig.while_starting = rig.coordinator.toggle
    rig.coordinator.toggle()
    assert rig.coordinator.state == IDLE
    assert "mic on" not in rig.log


def test_microphone_unavailable(rig):
    rig.mic_error = RuntimeError("in use")
    rig.coordinator.toggle()
    assert rig.coordinator.state == IDLE
    assert rig.notices == ["Microphone unavailable: in use"]
    assert "mute" not in rig.log


@pytest.mark.parametrize("error, notice", [
    (ModelNotReady("No model selected"), "No model selected. Download a model in Settings → Models."),
    (RuntimeError("boom"), "Transcription failed: boom"),
])
def test_failures_are_reported_and_leave_it_ready(rig, error, notice):
    def fail():
        raise error

    rig.answer = fail
    rig.coordinator.toggle()
    rig.coordinator.toggle()
    rig.settle()
    assert rig.notices == [notice]


def test_nothing_said(rig):
    rig.answer = lambda: ""
    rig.coordinator.toggle()
    rig.coordinator.toggle()
    rig.settle()
    assert rig.typed == [] and rig.notices == ["No speech detected"]


def test_settings_changed_while_recording_apply_to_the_next_dictation(rig):
    rig.coordinator.toggle()
    rig.store.update(translate_to_english=True)
    rig.coordinator.toggle()
    rig.settle()
    assert rig.settings_used.translate_to_english is False


def test_the_microphone_setting_reaches_the_recorder(rig):
    rig.coordinator.apply_settings(rig.store.update(always_on_microphone=True, selected_microphone="USB"))
    rig.coordinator.apply_settings(rig.store.update(always_on_microphone=False))
    assert rig.log == ["keep open True USB", "keep open False USB"]


def test_close_ends_a_running_dictation(rig):
    rig.coordinator.toggle()
    rig.coordinator.close()
    assert rig.log[-4:] == ["mic off", "unmute", IDLE, "mic closed"]
