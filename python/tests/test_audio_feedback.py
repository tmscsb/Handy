"""The two adapters that touch sound hardware, with the hardware itself replaced."""

import numpy as np
import pytest

from handy import audio, feedback
from handy.settings import AppSettings


class FakeStream:
    open = 0

    def __init__(self, device, samplerate, channels, dtype, callback):
        self.callback = callback
        FakeStream.last = self

    def start(self):
        FakeStream.open += 1

    def stop(self):
        FakeStream.open -= 1

    def close(self):
        pass

    def hear(self, n):
        self.callback(np.ones((n, 1), dtype=np.float32), n, None, None)


@pytest.fixture
def recorder(monkeypatch):
    FakeStream.open = 0
    monkeypatch.setattr(audio.sd, "InputStream", FakeStream)
    monkeypatch.setattr(audio.sd, "query_devices", lambda *a: {
        "name": "Mic", "default_samplerate": 16000, "max_input_channels": 1})
    return audio.Recorder()


def test_the_microphone_is_open_only_while_recording(recorder):
    recorder.start(None)
    FakeStream.last.hear(100)
    assert FakeStream.open == 1
    assert recorder.stop().size == 100
    assert FakeStream.open == 0


def test_kept_open_but_recording_only_between_start_and_stop(recorder):
    recorder.keep_open(True, None)
    assert FakeStream.open == 1
    FakeStream.last.hear(50)
    recorder.start(None)
    FakeStream.last.hear(100)
    assert recorder.stop().size == 100
    assert FakeStream.open == 1
    recorder.keep_open(False, None)
    assert FakeStream.open == 0


def test_turning_it_off_while_recording_closes_it_afterwards(recorder):
    recorder.keep_open(True, None)
    recorder.start(None)
    recorder.keep_open(False, None)
    FakeStream.last.hear(100)
    assert recorder.stop().size == 100
    assert FakeStream.open == 0


@pytest.fixture
def output(monkeypatch):
    """The system's output: `muted` and how often anyone touched it."""
    class Output:
        muted = False
        calls = 0

        def is_muted(self):
            return self.muted

        def set_muted(self, muted):
            self.muted = muted
            self.calls += 1

    out = Output()
    monkeypatch.setattr(feedback, "_system_output", lambda: (out.is_muted, out.set_muted))
    return out


def test_output_is_muted_while_recording(output):
    f = feedback.SystemFeedback()
    s = AppSettings(mute_while_recording=True)
    f.started(s)
    assert output.muted
    f.stopped(s)
    assert not output.muted


def test_output_the_user_muted_stays_muted(output):
    output.muted = True
    f = feedback.SystemFeedback()
    f.started(AppSettings(mute_while_recording=True))
    f.cancelled()
    assert output.muted and output.calls == 0


def test_output_is_left_alone_by_default(output):
    f = feedback.SystemFeedback()
    f.started(AppSettings())
    f.stopped(AppSettings())
    assert output.calls == 0
