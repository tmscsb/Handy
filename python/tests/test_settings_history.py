import json

import numpy as np

from handy.history import HistoryManager
from handy.settings import AppSettings, SettingsStore


def test_roundtrip_and_merge(tmp_path):
    p = tmp_path / "s.json"
    store = SettingsStore(p)
    store.update(custom_words=["Foo"], selected_model="small")
    store.set_binding("transcribe", "ctrl+shift+k")
    raw = json.loads(p.read_text())
    del raw["bindings"]["cancel"]  # older store missing a binding
    raw["push_to_talk"] = True
    del raw["shortcut_activation"]
    p.write_text(json.dumps(raw))
    s = SettingsStore(p).get()
    assert s.custom_words == ["Foo"] and s.selected_model == "small"
    assert s.bindings["transcribe"].current_binding == "ctrl+shift+k"
    assert "cancel" in s.bindings
    assert s.shortcut_activation == "push_to_talk"


def test_defaults():
    s = AppSettings()
    assert s.preferred_languages == []
    assert set(s.bindings) == {"transcribe", "cancel"}


def test_post_processing_settings_dropped_and_language_migrated(tmp_path):
    p = tmp_path / "s.json"
    raw = AppSettings().to_dict()
    raw["post_process_enabled"] = True
    raw["post_process_api_keys"] = {"openai": "sk-x"}
    raw["bindings"]["transcribe_with_post_process"] = dict(
        id="transcribe_with_post_process", name="x", description="x",
        default_binding="ctrl+alt+shift+space", current_binding="ctrl+alt+shift+space")
    raw["selected_language"] = "hu"
    del raw["preferred_languages"]
    p.write_text(json.dumps(raw))
    store = SettingsStore(p)
    s = store.get()
    assert "transcribe_with_post_process" not in s.bindings
    assert s.preferred_languages == ["hu"]
    store.update(history_limit=3)  # rewritten file has no post-processing keys left
    assert not any(k.startswith("post_process") for k in json.loads(p.read_text()))


def test_history_retention(tmp_path):
    h = HistoryManager(tmp_path)
    ids = [h.add(np.zeros(1600, dtype=np.float32), f"t{i}") for i in range(5)]
    h.toggle_saved(ids[0])
    h.cleanup("preserve_limit", 2)
    texts = {e.transcription_text for e in h.entries()}
    assert texts == {"t0", "t3", "t4"}
    h.cleanup("never", 0)
    assert len(h.entries()) == 3
