"""Ports of the Rust unit tests in audio_toolkit/text.rs (behavioural subset)."""

from handy.text import (
    apply_custom_words, collapse_stutters, normalize_transcription_output, remove_filler_words,
    strip_think_block, build_system_prompt,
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


def test_llm_helpers():
    assert strip_think_block("<think>hmm</think>  Hello") == "Hello"
    assert strip_think_block("Hello") == "Hello"
    assert build_system_prompt("Fix: ${output}") == "Fix:"
