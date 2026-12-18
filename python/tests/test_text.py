"""Ports of the Rust unit tests in audio_toolkit/text.rs (behavioural subset)."""

from handy.text import (
    apply_custom_words, collapse_stutters, normalize_transcription_output, remove_filler_words,
)


def test_custom_words_exact_and_fuzzy():
    assert apply_custom_words("hello world", ["Hello", "World"], 0.5) == "Hello World"  # Rust keeps the replacement's case for lowercase input
    assert apply_custom_words("I use chat gpt daily", ["ChatGPT"], 0.18) == "I use ChatGPT daily"


def test_custom_words_ngram():
    assert apply_custom_words("we pay with Charge B every month", ["ChargeBee"], 0.18) == "we pay with ChargeBee every month"


def test_custom_words_preserves_punctuation_and_case():
    assert apply_custom_words("Kubernetis, please.", ["Kubernetes"], 0.3) == "Kubernetes, please."
    assert apply_custom_words("KUBERNETIS", ["Kubernetes"], 0.3) == "KUBERNETES"


def test_custom_words_do_not_cross_punctuation():
    out = apply_custom_words("Charge B, che", ["ChargeBee"], 0.18)
    assert out.startswith("ChargeBee,") and out.endswith("che")


def test_custom_words_empty_list_is_noop():
    assert apply_custom_words("anything", [], 0.5) == "anything"


def test_filler_universal_and_gated():
    assert remove_filler_words("so uh I think", None, None) == "so  I think"
    assert remove_filler_words("um, I think", None, None) == "um, I think"  # unknown language keeps gated
    assert normalize_transcription_output(remove_filler_words("Um, so I think", "en", None)) == "So I think"


def test_filler_portuguese_um_kept():
    assert remove_filler_words("é um carro", "pt", None) == "é um carro"


def test_custom_filler_list_and_disable():
    assert normalize_transcription_output(remove_filler_words("like you know like", "en", ["like"])) == "you know"
    assert remove_filler_words("uh hi", "en", []) == "uh hi"
    assert remove_filler_words("uh hi", "en", None, enabled=False) == "uh hi"


def test_stutters():
    assert collapse_stutters("I I I I think") == "I think"
    assert collapse_stutters("no no way") == "no no way"


def test_normalize():
    assert normalize_transcription_output("  a   b  ") == "a b"


def test_pick_language():
    from handy.transcription import pick_language

    class FakeModel:
        def detect_language(self, audio, vad_filter=False):
            return "en", 0.9, [("en", 0.9), ("de", 0.06), ("hu", 0.03)]

    m = FakeModel()
    assert pick_language(m, None, [], True) is None  # no preference: Whisper decides
    assert pick_language(m, None, ["hu"], True) == "hu"  # one language: always that one
    assert pick_language(m, None, ["hu", "en"], True) == "en"
    assert pick_language(m, None, ["hu", "de"], True) == "de"  # best among the allowed ones


def test_hotkey_names():
    from handy.hotkeys import evdev_key_name, normalize_combo

    assert normalize_combo("vk65509") == frozenset({"caps_lock"})
    assert normalize_combo("CapsLock") == frozenset({"caps_lock"})
    assert evdev_key_name("KEY_CAPSLOCK") == "caps_lock"
    assert evdev_key_name("KEY_LEFTCTRL") == "ctrl"
    assert normalize_combo("Option+Space") == frozenset({"alt", "space"})
