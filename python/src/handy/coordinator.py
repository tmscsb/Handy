"""Record → transcribe → post-process → paste pipeline.

Port of actions.rs + transcription_coordinator.rs. UI-agnostic: the app
subscribes through the `Events` callbacks (called from worker threads).
"""

from __future__ import annotations

import logging
import shutil
import subprocess
import sys
import threading
import time
from dataclasses import dataclass, field
from typing import Callable

from . import audio, paste
from .history import HistoryManager
from .llm import process_transcription_output
from .settings import SettingsStore
from .transcription import ModelNotReady, TranscriptionManager

log = logging.getLogger(__name__)

IDLE, RECORDING, TRANSCRIBING, POST_PROCESSING = "idle", "recording", "transcribing", "post_processing"
POST_PROCESS_BINDING = "transcribe_with_post_process"


@dataclass
class Events:
    state: Callable[[str], None] = lambda s: None
    level: Callable[[float], None] = lambda v: None
    result: Callable[[str], None] = lambda t: None
    notice: Callable[[str, str], None] = lambda level, msg: None  # level: error | warning
    history_changed: Callable[[], None] = lambda: None


def _set_output_mute(mute: bool) -> bool | None:
    """Mute system output while recording; returns the previous state if known."""
    try:
        if sys.platform.startswith("linux") and shutil.which("wpctl"):
            prev = "MUTED" in subprocess.run(["wpctl", "get-volume", "@DEFAULT_AUDIO_SINK@"],
                                             capture_output=True, text=True).stdout
            subprocess.run(["wpctl", "set-mute", "@DEFAULT_AUDIO_SINK@", "1" if mute else "0"])
            return prev
        if sys.platform.startswith("linux") and shutil.which("pactl"):
            subprocess.run(["pactl", "set-sink-mute", "@DEFAULT_SINK@", "1" if mute else "0"])
            return False
        if sys.platform.startswith("win"):
            from comtypes import CLSCTX_ALL
            from pycaw.pycaw import AudioUtilities, IAudioEndpointVolume

            dev = AudioUtilities.GetSpeakers()
            vol = dev.Activate(IAudioEndpointVolume._iid_, CLSCTX_ALL, None).QueryInterface(IAudioEndpointVolume)
            prev = bool(vol.GetMute())
            vol.SetMute(1 if mute else 0, None)
            return prev
        if sys.platform == "darwin":
            prev = subprocess.run(["osascript", "-e", "output muted of (get volume settings)"],
                                  capture_output=True, text=True).stdout.strip() == "true"
            subprocess.run(["osascript", "-e", f"set volume output muted {'true' if mute else 'false'}"])
            return prev
    except Exception:
        log.debug("mute failed", exc_info=True)
    return None


@dataclass
class _Session:
    binding_id: str
    post_process: bool
    started: float = field(default_factory=time.monotonic)
    locked: bool = False  # hold-or-toggle: a short tap locks recording on
    prev_mute: bool | None = None


class Coordinator:
    def __init__(self, store: SettingsStore, transcriber: TranscriptionManager, history: HistoryManager,
                 events: Events | None = None):
        self.store = store
        self.transcriber = transcriber
        self.history = history
        self.events = events or Events()
        self.recorder = audio.Recorder(level_callback=lambda v: self.events.level(v))
        self._lock = threading.Lock()
        self._state = IDLE
        self._session: _Session | None = None
        self._generation = 0  # bumps on cancel so stale workers drop their output

    @property
    def state(self) -> str:
        return self._state

    def _set_state(self, s: str) -> None:
        self._state = s
        self.events.state(s)

    # ---- shortcut entry point ---------------------------------------------
    def on_shortcut(self, binding_id: str, pressed: bool) -> None:
        if binding_id == "cancel":
            if pressed:
                self.cancel()
            return
        mode = self.store.get().shortcut_activation
        with self._lock:
            sess = self._session
            recording = self._state == RECORDING and sess is not None
        if mode == "push_to_talk":
            if pressed and not recording:
                self.start(binding_id)
            elif not pressed and recording and sess.binding_id == binding_id:
                self.stop()
        elif mode == "toggle":
            if pressed:
                self.toggle(binding_id)
        else:  # hold_or_toggle
            threshold = self.store.get().hold_threshold_ms / 1000
            if pressed:
                if recording:
                    self.stop()
                else:
                    self.start(binding_id)
            elif recording and sess.binding_id == binding_id and not sess.locked:
                if time.monotonic() - sess.started >= threshold:
                    self.stop()  # held: push-to-talk
                else:
                    sess.locked = True  # tapped: stays on until next press

    def toggle(self, binding_id: str = "transcribe") -> None:
        if self._state == RECORDING:
            self.stop()
        elif self._state == IDLE:
            self.start(binding_id)

    # ---- recording ---------------------------------------------------------
    def start(self, binding_id: str = "transcribe") -> None:
        s = self.store.get()
        with self._lock:
            if self._state != IDLE:
                return
            self._session = _Session(binding_id, binding_id == POST_PROCESS_BINDING)
            self._state = RECORDING
        if s.audio_feedback:
            audio.play_feedback("start", s.sound_theme, s.audio_feedback_volume, s.selected_output_device)
            time.sleep(0.12)  # keep the chime out of the recording
        try:
            self.recorder.start(s.selected_microphone)
        except Exception as e:
            log.exception("Could not start recording")
            with self._lock:
                self._session, self._state = None, IDLE
            self.events.notice("error", f"Microphone unavailable: {e}")
            self._set_state(IDLE)
            return
        if s.mute_while_recording:
            self._session.prev_mute = _set_output_mute(True)
        self._set_state(RECORDING)
        # Warm the model while the user speaks.
        if s.selected_model:
            threading.Thread(target=self._preload, args=(s.selected_model, s.transcribe_device), daemon=True).start()

    def _preload(self, model_id: str, device: str) -> None:
        try:
            self.transcriber.load(model_id, device)
        except Exception:
            log.debug("preload failed", exc_info=True)

    def stop(self) -> None:
        s = self.store.get()
        with self._lock:
            if self._state != RECORDING or self._session is None:
                return
            sess = self._session
            self._state = TRANSCRIBING
            gen = self._generation
        samples = self.recorder.stop(keep_open=s.always_on_microphone)
        if sess.prev_mute is not None or s.mute_while_recording:
            _set_output_mute(bool(sess.prev_mute))
        if s.audio_feedback:
            audio.play_feedback("stop", s.sound_theme, s.audio_feedback_volume, s.selected_output_device)
        self._set_state(TRANSCRIBING)
        threading.Thread(target=self._process, args=(samples, sess, gen), daemon=True).start()

    def cancel(self) -> None:
        s = self.store.get()
        with self._lock:
            if self._state == IDLE:
                return
            was_recording = self._state == RECORDING
            sess = self._session
            self._generation += 1
            self._session = None
            self._state = IDLE
        if was_recording:
            self.recorder.cancel(keep_open=s.always_on_microphone)
            if sess and (sess.prev_mute is not None or s.mute_while_recording):
                _set_output_mute(bool(sess.prev_mute))
        log.info("Cancelled")
        self._set_state(IDLE)

    # ---- processing --------------------------------------------------------
    def _process(self, samples, sess: _Session, gen: int) -> None:
        s = self.store.get()
        try:
            result = self.transcriber.transcribe(samples, s)
            if gen != self._generation:
                return
            text = result.text
            processed = None
            if text:
                post = sess.post_process
                if post:
                    self._set_state(POST_PROCESSING)
                processed = process_transcription_output(s, text, post)
                if gen != self._generation:
                    return
                if processed.post_process_failed:
                    self.events.notice("warning", "Post-processing failed; pasted the original transcript")
                final = processed.final_text
                time.sleep(0.05)
                try:
                    paste.paste(final, s)
                except Exception as e:
                    log.exception("Paste failed")
                    self.events.notice("error", f"Could not paste: {e}")
                self.events.result(final)
            else:
                self.events.notice("warning", "No speech detected")
            if samples.size:
                self.history.add(
                    samples, text,
                    processed.post_processed_text if processed else None,
                    processed.post_process_prompt if processed else None,
                    sess.post_process, result.language,
                )
                self.history.cleanup(s.recording_retention_period, s.history_limit)
                self.events.history_changed()
        except ModelNotReady as e:
            self.events.notice("error", f"{e}. Download a model in Settings → Models.")
        except Exception as e:
            log.exception("Transcription failed")
            self.events.notice("error", f"Transcription failed: {e}")
        finally:
            with self._lock:
                if gen == self._generation:
                    self._session = None
                    self._state = IDLE
                    done = True
                else:
                    done = False
            if done:
                self._set_state(IDLE)

    def transcribe_file(self, path: str, post_process: bool = False) -> str:
        """Transcribe an audio file (no paste). Used by the CLI and the UI's file drop."""
        s = self.store.get()
        samples = audio.load_audio_file(path)
        text = self.transcriber.transcribe(samples, s).text
        return process_transcription_output(s, text, post_process).final_text if text else ""
