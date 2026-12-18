"""Microphone capture and feedback sounds. Port of managers/audio.rs + audio_feedback.rs.

Captures at the device's native rate, downmixes to mono and resamples to 16 kHz,
the rate every Whisper model expects.
"""

from __future__ import annotations

import logging
import threading
from importlib import resources
from pathlib import Path
from typing import Callable

import numpy as np
import sounddevice as sd
import soundfile as sf

log = logging.getLogger(__name__)

WHISPER_SAMPLE_RATE = 16000


def list_input_devices() -> list[str]:
    try:
        return [d["name"] for d in sd.query_devices() if d["max_input_channels"] > 0]
    except Exception:
        log.exception("Could not list input devices")
        return []


def list_output_devices() -> list[str]:
    try:
        return [d["name"] for d in sd.query_devices() if d["max_output_channels"] > 0]
    except Exception:
        return []


def _device_index(name: str | None, kind: str) -> int | None:
    if not name or name == "default":
        return None
    for i, d in enumerate(sd.query_devices()):
        if d["name"] == name and d[f"max_{kind}_channels"] > 0:
            return i
    log.warning("%s device %r not found; using default", kind, name)
    return None


def resample(audio: np.ndarray, src_rate: int, dst_rate: int = WHISPER_SAMPLE_RATE) -> np.ndarray:
    if src_rate == dst_rate or audio.size == 0:
        return audio.astype(np.float32, copy=False)
    n = int(round(audio.size * dst_rate / src_rate))
    x_old = np.linspace(0.0, 1.0, audio.size, endpoint=False)
    x_new = np.linspace(0.0, 1.0, n, endpoint=False)
    return np.interp(x_new, x_old, audio).astype(np.float32)


class Recorder:
    """Records from a microphone into memory.

    With `always_on=True` the stream stays open between recordings (lower start
    latency, like Handy's always-on microphone setting); otherwise it is opened
    on start and closed on stop.
    """

    def __init__(self, level_callback: Callable[[float], None] | None = None):
        self._lock = threading.Lock()
        self._stream: sd.InputStream | None = None
        self._chunks: list[np.ndarray] = []
        self._recording = False
        self._rate = WHISPER_SAMPLE_RATE
        self._device: str | None = None
        self._level_callback = level_callback

    def _callback(self, indata, frames, time_info, status):  # audio thread
        if status:
            log.debug("audio status: %s", status)
        mono = indata.mean(axis=1) if indata.ndim > 1 and indata.shape[1] > 1 else indata.reshape(-1)
        if self._recording:
            self._chunks.append(mono.copy())
            if self._level_callback:
                self._level_callback(float(np.sqrt(np.mean(mono**2))) if mono.size else 0.0)

    def open(self, device: str | None) -> None:
        with self._lock:
            if self._stream is not None and device == self._device:
                return
            self._close_locked()
            idx = _device_index(device, "input")
            info = sd.query_devices(idx, "input")
            self._rate = int(info["default_samplerate"])
            channels = max(1, min(2, int(info["max_input_channels"])))
            self._stream = sd.InputStream(
                device=idx, samplerate=self._rate, channels=channels, dtype="float32", callback=self._callback
            )
            self._stream.start()
            self._device = device
            log.info("Opened microphone %r at %d Hz", info["name"], self._rate)

    def _close_locked(self) -> None:
        if self._stream is not None:
            try:
                self._stream.stop()
                self._stream.close()
            except Exception:
                log.exception("Error closing stream")
            self._stream = None

    def close(self) -> None:
        with self._lock:
            self._close_locked()

    @property
    def is_recording(self) -> bool:
        return self._recording

    def start(self, device: str | None) -> None:
        self.open(device)
        self._chunks = []
        self._recording = True

    def stop(self, keep_open: bool = False) -> np.ndarray:
        self._recording = False
        chunks, self._chunks = self._chunks, []
        if not keep_open:
            self.close()
        if not chunks:
            return np.zeros(0, dtype=np.float32)
        return resample(np.concatenate(chunks), self._rate)

    def cancel(self, keep_open: bool = False) -> None:
        self.stop(keep_open)


# ---------------------------------------------------------------- feedback sounds


def _resource(name: str) -> Path:
    return Path(str(resources.files("handy") / "resources" / name))


def play_feedback(kind: str, theme: str = "marimba", volume: float = 1.0, device: str | None = None,
                  wait: bool = False) -> None:
    """kind: 'start' | 'stop'. With wait=True, returns once the sound has finished."""

    def run():
        try:
            data, rate = sf.read(_resource(f"{theme}_{kind}.wav"), dtype="float32")
            sd.play(data * float(volume), rate, device=_device_index(device, "output"), blocking=wait)
        except Exception:
            log.exception("Could not play feedback sound")

    if wait:
        run()
    else:
        threading.Thread(target=run, daemon=True).start()


def save_wav(path: Path, audio: np.ndarray, rate: int = WHISPER_SAMPLE_RATE) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    sf.write(str(path), audio, rate, subtype="PCM_16")


def load_audio_file(path: str | Path) -> np.ndarray:
    """Decode an audio/video file into 16 kHz mono float32.

    libsndfile handles WAV/FLAC/OGG/MP3; PyAV (FFmpeg) covers the rest (M4A, Opus, video).
    """
    try:
        data, rate = sf.read(str(path), dtype="float32", always_2d=True)
        return resample(data.mean(axis=1), rate)
    except Exception:
        pass
    import av

    chunks = []
    with av.open(str(path)) as container:
        stream = container.streams.audio[0]
        resampler = av.AudioResampler(format="flt", layout="mono", rate=WHISPER_SAMPLE_RATE)
        for frame in container.decode(stream):
            for out in resampler.resample(frame):
                chunks.append(out.to_ndarray().reshape(-1))
        for out in resampler.resample(None):
            chunks.append(out.to_ndarray().reshape(-1))
    return np.concatenate(chunks).astype(np.float32) if chunks else np.zeros(0, dtype=np.float32)
