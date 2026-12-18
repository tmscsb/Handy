"""LLM post-processing. Port of llm_client.rs and post_process_transcription in actions.rs."""

from __future__ import annotations

import json
import logging
from dataclasses import dataclass
from urllib.parse import urlparse

import httpx

from .settings import AppSettings, PostProcessProvider
from .text import build_system_prompt, strip_invisible_chars, strip_think_block

log = logging.getLogger(__name__)

POST_PROCESS_TIMEOUT = 30.0
ANTHROPIC_MAX_TOKENS = 8192
TRANSCRIPTION_FIELD = "transcription"
_rejected_reasoning: set[str] = set()


class LLMError(Exception):
    pass


def _headers(p: PostProcessProvider, api_key: str) -> dict[str, str]:
    h = {"Content-Type": "application/json", "User-Agent": "Handy"}
    if p.api_format == "anthropic":
        if api_key:
            h["x-api-key"] = api_key
        h["anthropic-version"] = "2023-06-01"
    elif api_key:
        h["Authorization"] = f"Bearer {api_key}"
    if p.id == "openrouter":
        h["HTTP-Referer"] = "https://github.com/cjpais/Handy"
        h["X-Title"] = "Handy"
    return h


def _is_loopback(url: str) -> bool:
    host = (urlparse(url).hostname or "").lower()
    return host in ("localhost", "127.0.0.1", "::1") or host.endswith(".localhost")


def _client(p: PostProcessProvider, api_key: str, timeout: float) -> httpx.Client:
    # Local servers bypass any proxy, like the Rust client.
    return httpx.Client(headers=_headers(p, api_key), timeout=timeout, trust_env=not _is_loopback(p.base_url))


def _reasoning_disable(p: PostProcessProvider) -> dict:
    if "api.deepseek.com" in p.base_url.lower():
        return {"thinking": {"type": "disabled"}}
    if p.id == "openrouter":
        return {"reasoning": {"effort": "none", "exclude": True}}
    return {"reasoning_effort": "none"}


def chat_completion(
    p: PostProcessProvider,
    api_key: str,
    model: str,
    user: str,
    system: str | None = None,
    json_schema: dict | None = None,
    disable_reasoning: bool = False,
    timeout: float = POST_PROCESS_TIMEOUT,
) -> str | None:
    base = p.base_url.rstrip("/")
    with _client(p, api_key, timeout) as c:
        if p.api_format == "anthropic":
            body: dict = {"model": model, "max_tokens": ANTHROPIC_MAX_TOKENS,
                          "messages": [{"role": "user", "content": user}]}
            if system:
                body["system"] = system
            r = c.post(f"{base}/messages", json=body)
            if r.status_code >= 400:
                raise LLMError(f"API request failed with status {r.status_code}: {r.text}")
            data = r.json()
            if data.get("stop_reason") == "max_tokens":
                raise LLMError(f"Response was truncated at the {ANTHROPIC_MAX_TOKENS} token limit")
            text = "".join(b.get("text", "") for b in data.get("content", []) if b.get("type") == "text")
            return text or None

        messages = ([{"role": "system", "content": system}] if system else []) + [{"role": "user", "content": user}]
        body = {"model": model, "messages": messages}
        if json_schema is not None:
            body["response_format"] = {
                "type": "json_schema",
                "json_schema": {"name": "transcription_output", "strict": True, "schema": json_schema},
            }
        key = f"{base}|{model}"
        extra = _reasoning_disable(p) if disable_reasoning and key not in _rejected_reasoning else {}
        r = c.post(f"{base}/chat/completions", json={**body, **extra})
        if extra and 400 <= r.status_code < 500:
            log.info("Endpoint rejected reasoning-disable params; retrying without them")
            _rejected_reasoning.add(key)
            r = c.post(f"{base}/chat/completions", json=body)
        if r.status_code >= 400:
            raise LLMError(f"API request failed with status {r.status_code}: {r.text}")
        choices = r.json().get("choices") or []
        if not choices:
            return None
        return (choices[0].get("message") or {}).get("content")


def fetch_models(p: PostProcessProvider, api_key: str) -> list[str]:
    with _client(p, api_key, 15) as c:
        r = c.get(f"{p.base_url.rstrip('/')}/models")
        r.raise_for_status()
        data = r.json()
    items = data.get("data", data) if isinstance(data, dict) else data
    out = []
    for m in items or []:
        mid = m.get("id") if isinstance(m, dict) else m
        if isinstance(mid, str):
            out.append(mid)
    return out


# ---------------------------------------------------------------- orchestration


@dataclass
class ProcessedTranscription:
    final_text: str
    post_processed_text: str | None = None
    post_process_prompt: str | None = None
    post_process_failed: bool = False


SKIPPED, FAILED = object(), object()


def post_process_transcription(settings: AppSettings, transcription: str):
    """Returns cleaned text, SKIPPED (nothing to do) or FAILED."""
    if not transcription.strip():
        return SKIPPED
    provider = settings.active_post_process_provider()
    if provider is None:
        return FAILED
    model = settings.post_process_models.get(provider.id, "").strip()
    prompt = settings.selected_prompt()
    if not model or prompt is None or not prompt.prompt.strip():
        log.debug("Post-processing not configured (model=%r prompt=%r)", model, prompt)
        return FAILED
    api_key = settings.post_process_api_keys.get(provider.id, "")
    disable_reasoning = provider.id in ("custom", "openrouter")

    if provider.supports_structured_output:
        schema = {
            "type": "object",
            "properties": {TRANSCRIPTION_FIELD: {"type": "string", "description": "The cleaned and processed transcription text"}},
            "required": [TRANSCRIPTION_FIELD],
            "additionalProperties": False,
        }
        try:
            content = chat_completion(provider, api_key, model, transcription,
                                      build_system_prompt(prompt.prompt), schema, disable_reasoning)
            if content is None:
                return FAILED
            content = strip_think_block(content)
            try:
                value = json.loads(content).get(TRANSCRIPTION_FIELD)
                if isinstance(value, str):
                    return strip_invisible_chars(value)
            except (json.JSONDecodeError, AttributeError):
                pass
            return strip_invisible_chars(content)
        except (LLMError, httpx.HTTPError) as e:
            log.warning("Structured output failed for %s: %s; falling back to legacy mode", provider.id, e)

    try:
        content = chat_completion(provider, api_key, model, prompt.prompt.replace("${output}", transcription),
                                  disable_reasoning=disable_reasoning)
    except (LLMError, httpx.HTTPError) as e:
        log.error("Post-processing with %s failed: %s", provider.id, e)
        return FAILED
    if content is None:
        return FAILED
    return strip_invisible_chars(strip_think_block(content))


def process_transcription_output(settings: AppSettings, transcription: str, post_process: bool) -> ProcessedTranscription:
    result = ProcessedTranscription(final_text=transcription)
    if not post_process:
        return result
    outcome = post_process_transcription(settings, transcription)
    if outcome is SKIPPED:
        return result
    if outcome is FAILED or not str(outcome).strip():
        result.post_process_failed = True
        return result
    result.final_text = result.post_processed_text = outcome
    prompt = settings.selected_prompt()
    result.post_process_prompt = prompt.prompt if prompt else None
    return result
