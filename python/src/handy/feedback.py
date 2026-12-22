"""What the user hears while dictating: start/stop chimes, and muting everything else.

Port of audio_feedback.rs and the mute part of managers/audio.rs.
"""

from __future__ import annotations

import logging
import os
import shutil
import subprocess
import sys
import threading
from typing import Callable

import sounddevice as sd
import soundfile as sf

from .audio import _device_index, _resource
from .settings import AppSettings

log = logging.getLogger(__name__)


class SystemFeedback:
    """Remembers what it muted, so it only ever undoes its own muting."""

    def __init__(self):
        self._unmute: Callable[[], None] | None = None

    def starting(self, s: AppSettings) -> None:
        """Before the microphone opens. Returns once the chime is over: Bluetooth headsets switch
        to their call profile when a mic opens, which cuts off a sound that is still playing.
        It also keeps the chime out of the recording."""
        if s.audio_feedback:
            _play("start", s)

    def started(self, s: AppSettings) -> None:
        """The microphone is open."""
        if not s.mute_while_recording:
            return
        try:
            if output := _system_output():
                is_muted, set_muted = output
                if not is_muted():
                    set_muted(True)
                    self._unmute = lambda: set_muted(False)
        except Exception:
            log.debug("mute failed", exc_info=True)

    def stopped(self, s: AppSettings) -> None:
        self._restore()
        if s.audio_feedback:
            threading.Thread(target=_play, args=("stop", s), daemon=True).start()

    def cancelled(self) -> None:
        self._restore()

    def _restore(self) -> None:
        unmute, self._unmute = self._unmute, None
        if unmute:
            try:
                unmute()
            except Exception:
                log.warning("Could not unmute the output", exc_info=True)


def _play(kind: str, s: AppSettings) -> None:
    try:
        data, rate = sf.read(_resource(f"{s.sound_theme}_{kind}.wav"), dtype="float32")
        sd.play(data * float(s.audio_feedback_volume), rate,
                device=_device_index(s.selected_output_device, "output"), blocking=True)
    except Exception:
        log.exception("Could not play feedback sound")


def _system_output() -> tuple[Callable[[], bool], Callable[[bool], None]] | None:
    """How to read and set the mute of the default output, or None if this system has no known way."""
    def run(*args: str) -> str:
        return subprocess.run(args, capture_output=True, text=True, env={**os.environ, "LC_ALL": "C"}).stdout

    if sys.platform.startswith("linux") and shutil.which("wpctl"):
        sink = "@DEFAULT_AUDIO_SINK@"
        return (lambda: "MUTED" in run("wpctl", "get-volume", sink),
                lambda mute: run("wpctl", "set-mute", sink, "1" if mute else "0"))
    if sys.platform.startswith("linux") and shutil.which("pactl"):
        sink = "@DEFAULT_SINK@"
        return (lambda: "yes" in run("pactl", "get-sink-mute", sink),
                lambda mute: run("pactl", "set-sink-mute", sink, "1" if mute else "0"))
    if sys.platform.startswith("win"):
        from comtypes import CLSCTX_ALL
        from pycaw.pycaw import AudioUtilities, IAudioEndpointVolume

        vol = AudioUtilities.GetSpeakers().Activate(
            IAudioEndpointVolume._iid_, CLSCTX_ALL, None).QueryInterface(IAudioEndpointVolume)
        return lambda: bool(vol.GetMute()), lambda mute: vol.SetMute(1 if mute else 0, None)
    if sys.platform == "darwin":
        return (lambda: run("osascript", "-e", "output muted of (get volume settings)").strip() == "true",
                lambda mute: run("osascript", "-e", f"set volume output muted {'true' if mute else 'false'}"))
    return None
