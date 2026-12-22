"""One dictation from start to finish: record, transcribe, deliver.

Port of actions.rs + transcription_coordinator.rs. It decides what happens and in which order;
the hardware is passed in, so tests can replace it. UI-agnostic: the app subscribes through the
`Events` callbacks (called from worker threads).
"""

from __future__ import annotations

import logging
import threading
import time
from dataclasses import dataclass
from typing import Callable, Protocol

import numpy as np

from .history import HistoryManager
from .settings import AppSettings, SettingsStore
from .transcription import ModelNotReady, TranscriptionResult

log = logging.getLogger(__name__)

IDLE, RECORDING, TRANSCRIBING = "idle", "recording", "transcribing"


class Recorder(Protocol):
    def start(self, device: str | None) -> None: ...
    def stop(self) -> np.ndarray: ...
    def keep_open(self, keep: bool, device: str | None) -> None: ...
    def close(self) -> None: ...


class Feedback(Protocol):
    def starting(self, s: AppSettings) -> None: ...  # the microphone opens once this returns
    def started(self, s: AppSettings) -> None: ...
    def stopped(self, s: AppSettings) -> None: ...
    def cancelled(self) -> None: ...


class Transcriber(Protocol):
    def load(self, model_id: str, device_pref: str) -> None: ...
    def transcribe(self, audio: np.ndarray, settings: AppSettings) -> TranscriptionResult: ...


@dataclass
class Events:
    state: Callable[[str], None] = lambda s: None
    result: Callable[[str], None] = lambda t: None
    notice: Callable[[str, str], None] = lambda level, msg: None  # level: error | warning
    history_changed: Callable[[], None] = lambda: None


@dataclass(eq=False)
class _Session:
    """One dictation. It keeps the settings it started with."""
    settings: AppSettings
    binding_id: str | None = None  # the shortcut that started it, if one did
    pressed_at: float | None = None  # None once a tap has locked recording on
    mic_open: bool = False


class Coordinator:
    def __init__(self, store: SettingsStore, transcriber: Transcriber, history: HistoryManager, *,
                 recorder: Recorder, feedback: Feedback, deliver: Callable[[str, AppSettings], None],
                 events: Events | None = None):
        self._store = store
        self._transcriber = transcriber
        self._history = history
        self._recorder = recorder
        self._feedback = feedback
        self._deliver = deliver
        self._events = events or Events()
        self._lock = threading.Lock()
        self._state = IDLE
        self._session: _Session | None = None  # a worker whose session isn't this one drops its output

    @property
    def state(self) -> str:
        return self._state

    def on_shortcut(self, binding_id: str, pressed: bool, at: float) -> None:
        """`at`: when the key moved (time.monotonic). Handling can lag behind, so a hold isn't timed here."""
        if binding_id == "cancel":
            if pressed:
                self.cancel()
            return
        with self._lock:
            sess = self._session if self._state == RECORDING else None
        s = sess.settings if sess else self._store.get()
        mine = sess is not None and sess.binding_id == binding_id
        if s.shortcut_activation == "push_to_talk":
            if pressed and not sess:
                self._start(binding_id, at)
            elif not pressed and mine:
                self._stop()
        elif s.shortcut_activation == "toggle":
            if pressed:
                self.toggle()
        elif pressed:  # hold_or_toggle
            if sess:
                self._stop()
            else:
                self._start(binding_id, at)
        elif mine and sess.pressed_at is not None:
            if at - sess.pressed_at >= s.hold_threshold_ms / 1000:
                self._stop()  # held: push-to-talk
            else:
                sess.pressed_at = None  # tapped: stays on until next press

    def toggle(self) -> None:
        if self._state == RECORDING:
            self._stop()
        elif self._state == IDLE:
            self._start()

    def cancel(self) -> None:
        with self._lock:
            sess = self._session
            if sess is None:
                return
            self._session, self._state = None, IDLE
            mic_open, sess.mic_open = sess.mic_open, False
        if mic_open:
            self._recorder.stop()
            self._feedback.cancelled()
        log.info("Cancelled")
        self._events.state(IDLE)

    def apply_settings(self, s: AppSettings) -> None:
        """Call at startup and whenever settings change. A running dictation keeps its own."""
        try:
            self._recorder.keep_open(s.always_on_microphone, s.selected_microphone)
        except Exception:
            log.exception("Could not open the microphone ahead of time")

    def close(self) -> None:
        self.cancel()
        self._recorder.close()

    # ---- recording ---------------------------------------------------------
    def _start(self, binding_id: str | None = None, at: float | None = None) -> None:
        s = self._store.get()
        sess = _Session(s, binding_id, at)
        with self._lock:
            if self._state != IDLE:
                return
            self._session, self._state = sess, RECORDING
        self._feedback.starting(s)
        if self._session is not sess:  # cancelled during the chime
            return
        try:
            self._recorder.start(s.selected_microphone)
        except Exception as e:
            log.exception("Could not start recording")
            if self._finish(sess):
                self._events.notice("error", f"Microphone unavailable: {e}")
                self._events.state(IDLE)
            return
        with self._lock:
            sess.mic_open = self._session is sess
        if not sess.mic_open:  # cancelled while the microphone was opening
            self._recorder.stop()
            return
        self._feedback.started(s)
        if not sess.mic_open:  # cancelled meanwhile: don't leave the output muted
            self._feedback.cancelled()
            return
        self._events.state(RECORDING)
        # Warm the model while the user speaks.
        if s.selected_model:
            threading.Thread(target=self._preload, args=(s,), daemon=True).start()

    def _preload(self, s: AppSettings) -> None:
        try:
            self._transcriber.load(s.selected_model, s.transcribe_device)
        except Exception:
            log.debug("preload failed", exc_info=True)

    def _stop(self) -> None:
        with self._lock:
            sess = self._session
            if self._state != RECORDING or sess is None:
                return
            nothing_recorded = not sess.mic_open
            if not nothing_recorded:
                self._state = TRANSCRIBING
                sess.mic_open = False
        if nothing_recorded:  # still in the start chime
            return self.cancel()
        samples = self._recorder.stop()
        self._feedback.stopped(sess.settings)
        self._events.state(TRANSCRIBING)
        threading.Thread(target=self._process, args=(samples, sess), daemon=True).start()

    def _finish(self, sess: _Session) -> bool:
        """Back to idle, unless this session was cancelled and another may be running."""
        with self._lock:
            if self._session is not sess:
                return False
            self._session, self._state = None, IDLE
            return True

    # ---- processing --------------------------------------------------------
    def _process(self, samples: np.ndarray, sess: _Session) -> None:
        s = sess.settings
        try:
            result = self._transcriber.transcribe(samples, s)
            if self._session is not sess:
                return
            text = result.text
            if text:
                time.sleep(0.05)
                try:
                    self._deliver(text, s)
                except Exception as e:
                    log.exception("Paste failed")
                    self._events.notice("error", f"Could not paste: {e}")
                self._events.result(text)
            else:
                self._events.notice("warning", "No speech detected")
            if samples.size:
                self._history.add(samples, text, language=result.language)
                self._history.cleanup(s.recording_retention_period, s.history_limit)
                self._events.history_changed()
        except Exception as e:
            if self._session is not sess:
                log.debug("Cancelled transcription failed", exc_info=True)
            elif isinstance(e, ModelNotReady):
                self._events.notice("error", f"{e}. Download a model in Settings → Models.")
            else:
                log.exception("Transcription failed")
                self._events.notice("error", f"Transcription failed: {e}")
        finally:
            if self._finish(sess):
                self._events.state(IDLE)
