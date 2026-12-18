"""Model catalog, download and deletion. Port of managers/model.rs for faster-whisper (CTranslate2) models."""

from __future__ import annotations

import logging
import shutil
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from .settings import data_dir

log = logging.getLogger(__name__)

_MODEL_FILES = ["config.json", "preprocessor_config.json", "model.bin", "tokenizer.json", "vocabulary.*"]


@dataclass(frozen=True)
class ModelInfo:
    id: str
    name: str
    description: str
    repo_id: str
    size_mb: int
    english_only: bool = False
    accuracy: float = 0.0  # 0..1, for the UI bars
    speed: float = 0.0


CATALOG: list[ModelInfo] = [
    ModelInfo("tiny", "Whisper Tiny", "Fastest, least accurate.", "Systran/faster-whisper-tiny", 75, False, 0.35, 0.98),
    ModelInfo("base", "Whisper Base", "Very fast, basic accuracy.", "Systran/faster-whisper-base", 145, False, 0.45, 0.92),
    ModelInfo("small", "Whisper Small", "Fast, good accuracy.", "Systran/faster-whisper-small", 484, False, 0.6, 0.85),
    ModelInfo("distil-large-v3", "Distil Whisper Large v3", "English only. Large-model accuracy at small-model speed.",
              "Systran/faster-distil-whisper-large-v3", 1510, True, 0.8, 0.8),
    ModelInfo("large-v3-turbo", "Whisper Turbo", "Balanced accuracy and speed.",
              "mobiuslabsgmbh/faster-whisper-large-v3-turbo", 1620, False, 0.8, 0.6),
    ModelInfo("medium", "Whisper Medium", "Good accuracy, medium speed.", "Systran/faster-whisper-medium", 1530, False, 0.75, 0.5),
    ModelInfo("large-v3", "Whisper Large v3", "Best accuracy, slowest.", "Systran/faster-whisper-large-v3", 3090, False, 0.85, 0.3),
]
RECOMMENDED_MODEL = "small"


def get_model(model_id: str) -> ModelInfo | None:
    return next((m for m in CATALOG if m.id == model_id), None)


def models_dir() -> Path:
    p = data_dir() / "models"
    p.mkdir(parents=True, exist_ok=True)
    return p


def model_path(model_id: str) -> Path:
    return models_dir() / model_id


def is_downloaded(model_id: str) -> bool:
    p = model_path(model_id)
    return (p / "model.bin").exists() and (p / "config.json").exists() and not (p / ".partial").exists()


def downloaded_models() -> list[str]:
    return [m.id for m in CATALOG if is_downloaded(m.id)]


class DownloadCancelled(Exception):
    pass


class ModelDownloader:
    """Downloads one model at a time from Hugging Face, reporting (downloaded, total) bytes."""

    def __init__(self):
        self._cancel: dict[str, threading.Event] = {}

    def cancel(self, model_id: str) -> None:
        if ev := self._cancel.get(model_id):
            ev.set()

    def download(self, model_id: str, progress: Callable[[int, int], None] | None = None) -> Path:
        import fnmatch

        from huggingface_hub import HfApi, hf_hub_download

        info = get_model(model_id)
        if info is None:
            raise ValueError(f"Unknown model {model_id}")
        dest = model_path(model_id)
        dest.mkdir(parents=True, exist_ok=True)
        marker = dest / ".partial"
        marker.touch()
        cancel = self._cancel.setdefault(model_id, threading.Event())
        cancel.clear()

        files = [
            s for s in HfApi().model_info(info.repo_id, files_metadata=True).siblings
            if any(fnmatch.fnmatch(s.rfilename, pat) for pat in _MODEL_FILES)
        ]
        total = sum(s.size or 0 for s in files) or info.size_mb * 1024 * 1024
        finished = 0

        # hf_hub doesn't expose per-byte callbacks, so poll the bytes on disk.
        stop_poll = threading.Event()

        def poll():
            while not stop_poll.wait(0.5):
                on_disk = sum(f.stat().st_size for f in dest.rglob("*") if f.is_file())
                if progress:
                    progress(min(on_disk, total), total)

        poller = threading.Thread(target=poll, daemon=True)
        poller.start()
        try:
            for s in files:  # cancellation is honoured between files
                if cancel.is_set():
                    raise DownloadCancelled(model_id)
                hf_hub_download(info.repo_id, s.rfilename, local_dir=str(dest))
                finished += s.size or 0
            if cancel.is_set():
                raise DownloadCancelled(model_id)
        except BaseException:
            if cancel.is_set():
                shutil.rmtree(dest, ignore_errors=True)
            raise
        finally:
            stop_poll.set()
            self._cancel.pop(model_id, None)
        shutil.rmtree(dest / ".cache", ignore_errors=True)
        total_hint = total
        marker.unlink(missing_ok=True)
        if progress:
            progress(total_hint, total_hint)
        log.info("Downloaded %s to %s", model_id, dest)
        return dest


def delete_model(model_id: str) -> None:
    shutil.rmtree(model_path(model_id), ignore_errors=True)
