"""Application settings, persisted as JSON. Port of src-tauri/src/settings.rs."""

from __future__ import annotations

import dataclasses
import json
import logging
import os
import sys
import threading
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

from platformdirs import user_config_dir, user_data_dir

log = logging.getLogger(__name__)

APP_NAME = "handy-py"
SETTINGS_SCHEMA_VERSION = 1


def config_dir() -> Path:
    p = Path(os.environ.get("HANDY_CONFIG_DIR") or user_config_dir(APP_NAME))
    p.mkdir(parents=True, exist_ok=True)
    return p


def data_dir() -> Path:
    p = Path(os.environ.get("HANDY_DATA_DIR") or user_data_dir(APP_NAME))
    p.mkdir(parents=True, exist_ok=True)
    return p


# --- enums (stored as their snake_case string values, like serde does) -------

SHORTCUT_ACTIVATIONS = ["hold_or_toggle", "toggle", "push_to_talk"]
PASTE_METHODS = ["ctrl_v", "direct", "none", "shift_insert", "ctrl_shift_v", "external_script"]
CLIPBOARD_HANDLING = ["dont_modify", "copy_to_clipboard"]
AUTO_SUBMIT_KEYS = ["enter", "ctrl_enter", "cmd_enter"]
OVERLAY_POSITIONS = ["top", "bottom", "none"]
MODEL_UNLOAD_TIMEOUTS = {  # value -> seconds (None = never)
    "never": None,
    "immediately": 0,
    "min2": 120,
    "min5": 300,
    "min10": 600,
    "min15": 900,
    "hour1": 3600,
}
RECORDING_RETENTION = ["never", "preserve_limit", "days3", "weeks2", "months3"]
SOUND_THEMES = ["marimba", "pop"]
THEMES = ["system", "light", "dark"]
TYPING_TOOLS = ["auto", "wtype", "kwtype", "dotool", "ydotool", "xdotool"]
API_FORMATS = ["openai", "anthropic"]


@dataclass
class ShortcutBinding:
    id: str
    name: str
    description: str
    default_binding: str
    current_binding: str


def default_shortcut() -> str:
    if sys.platform == "darwin":
        return "alt+space"
    if sys.platform.startswith("win"):
        return "ctrl+space"
    return "ctrl+alt+space"


def default_bindings() -> dict[str, ShortcutBinding]:
    main = default_shortcut()
    B = ShortcutBinding
    return {
        "transcribe": B("transcribe", "Transcribe", "Converts your speech into text.", main, main),
        "cancel": B("cancel", "Cancel", "Cancels the current recording.", "esc", "esc"),
    }


@dataclass
class AppSettings:
    settings_schema_version: int = SETTINGS_SCHEMA_VERSION
    bindings: dict[str, ShortcutBinding] = field(default_factory=default_bindings)
    shortcut_activation: str = "hold_or_toggle"
    hold_threshold_ms: int = 300
    audio_feedback: bool = False
    audio_feedback_volume: float = 1.0
    sound_theme: str = "marimba"
    start_hidden: bool = False
    show_tray_icon: bool = True
    selected_model: str = ""
    onboarding_completed: bool = False
    always_on_microphone: bool = False
    selected_microphone: str | None = None
    selected_output_device: str | None = None
    translate_to_english: bool = False
    selected_language: str = "auto"  # legacy single choice; migrated into preferred_languages
    # Whisper only picks among these (ISO 639-1 codes). Empty = any language; one = always that one.
    preferred_languages: list[str] = field(default_factory=list)
    overlay_position: str = "bottom"
    debug_mode: bool = False
    log_level: str = "info"
    custom_words: list[str] = field(default_factory=list)
    model_unload_timeout: str = "min5"
    word_correction_threshold: float = 0.18
    history_limit: int = 5
    recording_retention_period: str = "preserve_limit"
    paste_method: str = "direct" if sys.platform.startswith("linux") else "ctrl_v"
    clipboard_handling: str = "dont_modify"
    auto_submit: bool = False
    auto_submit_key: str = "enter"
    mute_while_recording: bool = False
    append_trailing_space: bool = False
    theme: str = "system"
    paste_delay_ms: int = 60
    paste_delay_after_ms: int = 450
    typing_tool: str = "auto"
    external_script_path: str | None = None
    filler_word_removal_enabled: bool = True
    custom_filler_words: list[str] | None = None
    transcribe_device: str = "auto"  # auto | cpu | cuda
    vad_enabled: bool = True

    # ---- serialization -------------------------------------------------------
    def to_dict(self) -> dict[str, Any]:
        return dataclasses.asdict(self)

    @classmethod
    def from_dict(cls, raw: dict[str, Any]) -> "AppSettings":
        defaults = cls()
        known = {f.name for f in dataclasses.fields(cls)}
        kwargs: dict[str, Any] = {k: v for k, v in raw.items() if k in known}
        # Nested types, merged with defaults like the Rust load path does.
        bindings = default_bindings()
        for k, v in (raw.get("bindings") or {}).items():
            if k not in bindings:  # e.g. the removed post-processing shortcut
                continue
            try:
                bindings[k] = ShortcutBinding(**v)
            except TypeError:
                log.warning("Ignoring malformed binding %s", k)
        kwargs["bindings"] = bindings
        if "preferred_languages" not in raw and raw.get("selected_language") not in (None, "", "auto"):
            kwargs["preferred_languages"] = [raw["selected_language"]]
        if raw.get("shortcut_activation") is None and "push_to_talk" in raw:
            kwargs["shortcut_activation"] = "push_to_talk" if raw["push_to_talk"] else "toggle"
        return cls(**kwargs)


SETTINGS_FILE = "settings_store.json"


class SettingsStore:
    """Thread-safe settings holder with change listeners."""

    def __init__(self, path: Path | None = None):
        self.path = path or config_dir() / SETTINGS_FILE
        self._lock = threading.RLock()
        self._listeners: list[Callable[[AppSettings], None]] = []
        self._settings = self._load()

    def _load(self) -> AppSettings:
        if self.path.exists():
            try:
                return AppSettings.from_dict(json.loads(self.path.read_text()))
            except Exception:  # corrupt store: keep a backup and start fresh
                log.exception("Failed to read settings; resetting")
                self.path.replace(self.path.with_suffix(".bak"))
        s = AppSettings()
        self._write(s)
        return s

    def _write(self, s: AppSettings) -> None:
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(s.to_dict(), indent=2))
        tmp.replace(self.path)

    def get(self) -> AppSettings:
        with self._lock:
            return dataclasses.replace(self._settings)

    def update(self, **changes: Any) -> AppSettings:
        with self._lock:
            self._settings = dataclasses.replace(self._settings, **changes)
            self._write(self._settings)
            snapshot = dataclasses.replace(self._settings)
        for fn in list(self._listeners):
            try:
                fn(snapshot)
            except Exception:
                log.exception("settings listener failed")
        return snapshot

    def set_binding(self, binding_id: str, combo: str) -> AppSettings:
        s = self.get()
        bindings = dict(s.bindings)
        b = bindings[binding_id]
        bindings[binding_id] = dataclasses.replace(b, current_binding=combo)
        return self.update(bindings=bindings)

    def on_change(self, fn: Callable[[AppSettings], None]) -> None:
        self._listeners.append(fn)
