"""Speech-to-text with faster-whisper. Port of managers/transcription.rs.

Silero VAD runs inside faster-whisper (vad_filter), replacing Handy's
capture-side VAD. The model is loaded lazily and unloaded after the
configured idle timeout.
"""

from __future__ import annotations

import logging
import threading
import time
from dataclasses import dataclass

import numpy as np

from . import models
from .settings import MODEL_UNLOAD_TIMEOUTS, AppSettings
from .text import apply_custom_words, normalize_transcription_output, remove_filler_words

log = logging.getLogger(__name__)


@dataclass
class TranscriptionResult:
    text: str
    raw_text: str
    language: str | None
    duration_s: float
    elapsed_s: float


class ModelNotReady(Exception):
    pass


def _device_and_compute(pref: str) -> tuple[str, str]:
    if pref == "cpu":
        return "cpu", "int8"
    try:
        import ctranslate2

        if ctranslate2.get_cuda_device_count() > 0:
            return "cuda", "float16"
    except Exception:
        pass
    if pref == "cuda":
        log.warning("CUDA requested but not available; using CPU")
    return "cpu", "int8"


class TranscriptionManager:
    def __init__(self):
        self._lock = threading.RLock()
        self._model = None
        self._model_id: str | None = None
        self._device_pref: str | None = None
        self._last_used = 0.0
        self._loading = threading.Event()
        self._watchdog = threading.Thread(target=self._unload_loop, daemon=True)
        self._unload_after: float | None = 300
        self._gpu_broken = False  # CUDA present but its runtime libs (cuBLAS/cuDNN) aren't
        self._watchdog.start()

    # ---- lifecycle ---------------------------------------------------------
    @property
    def loaded_model(self) -> str | None:
        return self._model_id if self._model is not None else None

    @property
    def is_loading(self) -> bool:
        return self._loading.is_set()

    def load(self, model_id: str, device_pref: str = "auto") -> None:
        from faster_whisper import WhisperModel

        if self._gpu_broken:
            device_pref = "cpu"
        with self._lock:
            if self._model is not None and self._model_id == model_id and self._device_pref == device_pref:
                return
            if not models.is_downloaded(model_id):
                raise ModelNotReady(f"Model {model_id!r} is not downloaded")
            self.unload()
            device, compute = _device_and_compute("cpu" if self._gpu_broken else device_pref)
            self._loading.set()
            t0 = time.monotonic()
            try:
                try:
                    self._model = WhisperModel(str(models.model_path(model_id)), device=device, compute_type=compute)
                except Exception:
                    if device == "cpu":
                        raise
                    log.exception("GPU load failed; falling back to CPU")
                    self._model = WhisperModel(str(models.model_path(model_id)), device="cpu", compute_type="int8")
            finally:
                self._loading.clear()
            self._model_id, self._device_pref = model_id, device_pref
            self._last_used = time.monotonic()
            log.info("Loaded %s on %s (%s) in %.1fs", model_id, device, compute, time.monotonic() - t0)

    def unload(self) -> None:
        with self._lock:
            if self._model is not None:
                log.info("Unloading model %s", self._model_id)
            self._model = None
            self._model_id = None

    def set_unload_timeout(self, key: str) -> None:
        self._unload_after = MODEL_UNLOAD_TIMEOUTS.get(key, 300)

    def _unload_loop(self) -> None:
        while True:
            time.sleep(5)
            after = self._unload_after
            if after is None or self._model is None or after == 0:
                continue
            if time.monotonic() - self._last_used > after and self._lock.acquire(blocking=False):
                try:
                    self.unload()
                finally:
                    self._lock.release()

    # ---- transcription -----------------------------------------------------
    def transcribe(self, audio: np.ndarray, settings: AppSettings) -> TranscriptionResult:
        duration = audio.size / 16000
        if audio.size < 1600:  # < 0.1 s: nothing worth decoding
            return TranscriptionResult("", "", None, duration, 0.0)
        if not settings.selected_model:
            raise ModelNotReady("No model selected")
        self.load(settings.selected_model, settings.transcribe_device)
        info = models.get_model(settings.selected_model)
        language = "en" if info and info.english_only else None
        hotwords = ", ".join(settings.custom_words) if settings.custom_words else None
        t0 = time.monotonic()
        try:
            raw, tinfo = self._run(audio, language, settings, info, hotwords)
        except RuntimeError as e:
            if self._gpu_broken or not any(k in str(e).lower() for k in ("cuda", "cublas", "cudnn")):
                raise
            log.warning("GPU inference failed (%s); falling back to CPU", e)
            self._gpu_broken = True
            self.unload()
            self.load(settings.selected_model, "cpu")
            raw, tinfo = self._run(audio, language, settings, info, hotwords)
        elapsed = time.monotonic() - t0
        out_lang = "en" if settings.translate_to_english else (language or getattr(tinfo, "language", None))
        text = postprocess_text(raw, out_lang, settings, custom_words_prompted=False)
        if MODEL_UNLOAD_TIMEOUTS.get(settings.model_unload_timeout) == 0:
            self.unload()
        log.info("Transcribed %.1fs of audio in %.2fs: %r", duration, elapsed, text)
        return TranscriptionResult(text, raw, out_lang, duration, elapsed)

    def _run(self, audio, language, settings, info, hotwords):
        with self._lock:
            model = self._model
            if language is None:
                language = pick_language(model, audio, settings.preferred_languages, settings.vad_enabled)
            segments, tinfo = model.transcribe(
                audio,
                language=language,
                task="translate" if settings.translate_to_english and not (info and info.english_only) else "transcribe",
                beam_size=5,
                vad_filter=settings.vad_enabled,
                vad_parameters={"threshold": 0.3, "min_silence_duration_ms": 500},
                hotwords=hotwords,
                condition_on_previous_text=False,
            )
            raw = "".join(s.text for s in segments).strip()
            self._last_used = time.monotonic()
        return raw, tinfo


def pick_language(model, audio, preferred: list[str], vad: bool) -> str | None:
    """Restrict Whisper's language guess to the user's preferred languages.

    None (no preference) lets Whisper detect any language itself.
    """
    preferred = [c for c in preferred if c]
    if not preferred:
        return None
    if len(preferred) == 1:
        return preferred[0]
    try:
        _, _, probs = model.detect_language(audio, vad_filter=vad)
    except Exception as e:
        if any(k in str(e).lower() for k in ("cuda", "cublas", "cudnn")):
            raise  # let transcribe() fall back to the CPU and retry
        log.warning("Language detection failed; using %s", preferred[0], exc_info=True)
        return preferred[0]
    scores = dict(probs)
    best = max(preferred, key=lambda c: scores.get(c, 0.0))
    log.info("Language: %s (%s)", best, ", ".join(f"{c} {scores.get(c, 0.0):.2f}" for c in preferred))
    return best


def postprocess_text(raw: str, language: str | None, settings: AppSettings, custom_words_prompted: bool) -> str:
    """Same order as transcription.rs: custom words → filler removal → normalization."""
    corrected = raw
    if settings.custom_words and not custom_words_prompted:
        corrected = apply_custom_words(raw, settings.custom_words, settings.word_correction_threshold)
    no_fillers = remove_filler_words(
        corrected, language, settings.custom_filler_words, settings.filler_word_removal_enabled
    )
    text = normalize_transcription_output(no_fillers)
    # Short, wordless clips often come back as just "." or "?".
    return text if any(c.isalnum() for c in text) else ""
