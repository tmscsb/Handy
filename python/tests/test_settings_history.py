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
    assert s.active_post_process_provider().id == "openai"
    assert s.selected_prompt().id == "default_improve_transcriptions"


def test_history_retention(tmp_path):
    h = HistoryManager(tmp_path)
    ids = [h.add(np.zeros(1600, dtype=np.float32), f"t{i}") for i in range(5)]
    h.toggle_saved(ids[0])
    h.cleanup("preserve_limit", 2)
    texts = {e.transcription_text for e in h.entries()}
    assert texts == {"t0", "t3", "t4"}
    h.cleanup("never", 0)
    assert len(h.entries()) == 3
