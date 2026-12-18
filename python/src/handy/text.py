"""Transcript text cleanup. Port of src-tauri/src/audio_toolkit/text.rs."""

from __future__ import annotations

import re
from dataclasses import dataclass

import jellyfish


# ---------------------------------------------------------------- custom words


def _match_key(word: str) -> str:
    return "".join(c.lower() for c in word if c.isalnum())


def _build_ngram(words: list[str]) -> str:
    return "".join(_match_key(w) for w in words)


def _is_supported_fuzzy_key(key: str) -> bool:
    return bool(key) and key.isascii() and key.isalnum()


def _supports_soundex(key: str) -> bool:
    return bool(key) and key.isascii() and key.isalpha()


@dataclass
class _Key:
    word_index: int
    key: str


def _custom_word_keys(word: str, index: int) -> list[_Key]:
    primary = _match_key(word)
    keys = []
    if _is_supported_fuzzy_key(primary):
        keys.append(_Key(index, primary))
    if "&" in word:
        expanded = _match_key(word.replace("&", " and "))
        if _is_supported_fuzzy_key(expanded) and expanded != primary:
            keys.append(_Key(index, expanded))
    return keys


def _find_best_match(candidate: str, custom_words: list[str], keys: list[_Key], threshold: float):
    if not _is_supported_fuzzy_key(candidate) or len(candidate) > 50:
        return None
    best, best_score = None, float("inf")
    for k in keys:
        clen, klen = len(candidate), len(k.key)
        max_len = max(clen, klen)
        if abs(clen - klen) > max(max_len * 0.25, 2.0):
            continue
        lev = jellyfish.levenshtein_distance(candidate, k.key) / max_len if max_len else 1.0
        phonetic = (
            _supports_soundex(candidate)
            and _supports_soundex(k.key)
            and jellyfish.soundex(candidate) == jellyfish.soundex(k.key)
        )
        score = lev * 0.3 if phonetic else lev
        if score < threshold and score < best_score:
            best, best_score = custom_words[k.word_index], score
    return (best, best_score) if best is not None else None


def _extract_punctuation(word: str) -> tuple[str, str]:
    start = next((i for i, c in enumerate(word) if c.isalnum()), len(word))
    end = next((i + 1 for i in range(len(word) - 1, -1, -1) if word[i].isalnum()), 0)
    prefix = word[:start] if start > 0 else ""
    suffix = word[end:] if end < len(word) else ""
    return prefix, suffix


def _preserve_case(original: str, replacement: str) -> str:
    # Rust's chars().all(is_uppercase): every char (punctuation included) must be uppercase.
    if all(c.isupper() for c in original):
        return replacement.upper()
    if original[:1].isupper():
        return replacement[:1].upper() + replacement[1:]
    return replacement


def apply_custom_words(text: str, custom_words: list[str], threshold: float) -> str:
    """Fuzzy-replace near-misses of the user's custom vocabulary (Levenshtein + Soundex, n-grams ≤ 3)."""
    if not custom_words:
        return text
    keys = [k for i, w in enumerate(custom_words) for k in _custom_word_keys(w, i)]
    words = text.split()
    out: list[str] = []
    i = 0
    while i < len(words):
        best = None  # (n, replacement, score)
        for n in (3, 2, 1):
            if i + n > len(words):
                continue
            ngram_words = words[i : i + n]
            # Do not consume across a punctuation boundary.
            if any(_extract_punctuation(w)[1] for w in ngram_words[: n - 1]):
                continue
            m = _find_best_match(_build_ngram(ngram_words), custom_words, keys, threshold)
            if m and (best is None or m[1] < best[2]):
                best = (n, m[0], m[1])
        if best:
            n, repl, _ = best
            prefix, _ = _extract_punctuation(words[i])
            _, suffix = _extract_punctuation(words[i + n - 1])
            out.append(f"{prefix}{_preserve_case(words[i], repl)}{suffix}")
            i += n
        else:
            out.append(words[i])
            i += 1
    return " ".join(out)


# ---------------------------------------------------------------- filler words

UNIVERSAL_FILLER_WORDS = ["uh", "uhm", "umm", "uhh", "uhhh", "ehh", "ehm", "ahm", "hmm", "hm", "mmm", "хм", "ммм"]


def gated_filler_words_for_language(lang: str | None) -> list[str]:
    if not lang:
        return []
    base = re.split(r"[-_]", lang)[0]
    return {"en": ["um", "ah", "eh"], "de": ["äh", "ähm"], "fr": ["euh"]}.get(base, [])


def _opens_sentence(kept: str) -> bool:
    t = kept.rstrip()
    return not t or t[-1] in ".!?…"


def _remove_filler_matches(text: str, pattern: re.Pattern[str]) -> str:
    kept: list[str] = []
    capital_owed = False

    def push(segment: str) -> None:
        nonlocal capital_owed
        if capital_owed:
            for idx, ch in enumerate(segment):
                if ch.isalnum():
                    capital_owed = False
                    kept.append(segment[:idx] + ch.upper() + segment[idx + 1 :])
                    return
        kept.append(segment)

    resume = 0
    for m in pattern.finditer(text):
        push(text[resume : m.start()])
        capital_owed |= m.group(0)[:1].isupper() and _opens_sentence("".join(kept))
        resume = m.end()
    push(text[resume:])
    return "".join(kept)


def _filler_pattern(word: str) -> re.Pattern[str]:
    return re.compile(rf"\b{re.escape(word)}\b[,.]?", re.IGNORECASE)


def remove_filler_words(
    text: str, language: str | None, custom_filler_words: list[str] | None, enabled: bool = True
) -> str:
    """`language` is the output language, or None if unknown (gated fillers then stay)."""
    if not enabled:
        return text
    words = custom_filler_words if custom_filler_words is not None else (
        UNIVERSAL_FILLER_WORDS + gated_filler_words_for_language(language)
    )
    for w in words:
        text = _remove_filler_matches(text, _filler_pattern(w))
    return text


# ---------------------------------------------------------------- normalization


def collapse_stutters(text: str) -> str:
    words = text.split()
    if not words:
        return text
    out, i = [], 0
    while i < len(words):
        w = words[i]
        lw = w.lower()
        if lw.isalpha():
            count = 1
            while i + count < len(words) and words[i + count].lower() == lw:
                count += 1
            out.append(w)
            i += count if count >= 3 else 1
        else:
            out.append(w)
            i += 1
    return " ".join(out)


_MULTI_SPACE = re.compile(r"\s{2,}")


def normalize_transcription_output(text: str) -> str:
    return _MULTI_SPACE.sub(" ", collapse_stutters(text)).strip()


# ---------------------------------------------------------------- LLM output helpers


def strip_invisible_chars(s: str) -> str:
    return re.sub("[​‌‍﻿]", "", s)


def strip_think_block(s: str) -> str:
    t = s.lstrip()
    if t.startswith("<think>"):
        end = t.find("</think>")
        if end != -1:
            return t[end + len("</think>") :].lstrip()
    return s


def build_system_prompt(template: str) -> str:
    return template.replace("${output}", "").strip()
