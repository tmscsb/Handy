"""Transcription history in SQLite plus saved recordings. Port of managers/history.rs."""

from __future__ import annotations

import logging
import sqlite3
import threading
import time
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

import numpy as np

from .audio import save_wav
from .settings import data_dir

log = logging.getLogger(__name__)

MIGRATIONS = [
    """CREATE TABLE IF NOT EXISTS transcription_history (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        file_name TEXT NOT NULL,
        timestamp INTEGER NOT NULL,
        saved BOOLEAN NOT NULL DEFAULT 0,
        title TEXT NOT NULL,
        transcription_text TEXT NOT NULL
    );""",
    "ALTER TABLE transcription_history ADD COLUMN post_processed_text TEXT;",
    "ALTER TABLE transcription_history ADD COLUMN post_process_prompt TEXT;",
    "ALTER TABLE transcription_history ADD COLUMN post_process_requested BOOLEAN NOT NULL DEFAULT 0;",
    "ALTER TABLE transcription_history ADD COLUMN language TEXT;",
]

RETENTION_SECONDS = {"days3": 3 * 86400, "weeks2": 14 * 86400, "months3": 90 * 86400}


@dataclass
class HistoryEntry:
    id: int
    file_name: str
    timestamp: int
    saved: bool
    title: str
    transcription_text: str
    post_processed_text: str | None
    post_process_prompt: str | None
    post_process_requested: bool
    language: str | None

    @property
    def display_text(self) -> str:
        return self.post_processed_text or self.transcription_text


class HistoryManager:
    def __init__(self, root: Path | None = None):
        root = root or data_dir()
        self.recordings_dir = root / "recordings"
        self.recordings_dir.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(root / "history.db", check_same_thread=False)
        self._db.row_factory = sqlite3.Row
        self._lock = threading.Lock()
        self._migrate()

    def _migrate(self) -> None:
        with self._lock, self._db:
            version = self._db.execute("PRAGMA user_version").fetchone()[0]
            for i, sql in enumerate(MIGRATIONS[version:], start=version):
                self._db.execute(sql)
                self._db.execute(f"PRAGMA user_version = {i + 1}")

    def add(
        self,
        audio: np.ndarray,
        text: str,
        post_processed: str | None = None,
        prompt: str | None = None,
        post_process_requested: bool = False,
        language: str | None = None,
    ) -> int:
        ts = int(time.time())
        file_name = f"handy-{ts}-{int(time.time_ns() % 1_000_000)}.wav"
        if audio.size:
            save_wav(self.recordings_dir / file_name, audio)
        dt = datetime.fromtimestamp(ts)  # %l / %-I aren't portable (Windows)
        title = f"{dt:%B} {dt.day}, {dt.year} - {dt.hour % 12 or 12}:{dt:%M%p}"
        with self._lock, self._db:
            cur = self._db.execute(
                """INSERT INTO transcription_history
                   (file_name, timestamp, saved, title, transcription_text, post_processed_text,
                    post_process_prompt, post_process_requested, language)
                   VALUES (?, ?, 0, ?, ?, ?, ?, ?, ?)""",
                (file_name, ts, title, text, post_processed, prompt, post_process_requested, language),
            )
            return cur.lastrowid

    def entries(self) -> list[HistoryEntry]:
        with self._lock:
            rows = self._db.execute(
                "SELECT id, file_name, timestamp, saved, title, transcription_text, post_processed_text,"
                " post_process_prompt, post_process_requested, language"
                " FROM transcription_history ORDER BY timestamp DESC, id DESC"
            ).fetchall()
        return [HistoryEntry(**{**dict(r), "saved": bool(r["saved"]),
                                "post_process_requested": bool(r["post_process_requested"])}) for r in rows]

    def latest(self) -> HistoryEntry | None:
        e = self.entries()
        return e[0] if e else None

    def toggle_saved(self, entry_id: int) -> None:
        with self._lock, self._db:
            self._db.execute("UPDATE transcription_history SET saved = NOT saved WHERE id = ?", (entry_id,))

    def delete(self, entry_id: int) -> None:
        with self._lock, self._db:
            row = self._db.execute("SELECT file_name FROM transcription_history WHERE id = ?", (entry_id,)).fetchone()
            self._db.execute("DELETE FROM transcription_history WHERE id = ?", (entry_id,))
        if row:
            (self.recordings_dir / row["file_name"]).unlink(missing_ok=True)

    def audio_path(self, entry: HistoryEntry) -> Path | None:
        p = self.recordings_dir / entry.file_name
        return p if p.exists() else None

    def cleanup(self, retention: str, limit: int) -> None:
        """Apply the recording retention policy; saved (starred) entries are always kept."""
        unsaved = [e for e in self.entries() if not e.saved]
        if retention == "never":  # "never delete"
            doomed = []
        elif retention == "preserve_limit":
            doomed = unsaved[max(limit, 0):]
        elif retention in RETENTION_SECONDS:
            cutoff = time.time() - RETENTION_SECONDS[retention]
            doomed = [e for e in unsaved if e.timestamp < cutoff]
        else:
            doomed = []
        for e in doomed:
            self.delete(e.id)
