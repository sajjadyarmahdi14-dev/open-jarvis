"""Pure-httpx REST client for Google Gemini and OpenAI/OpenRouter APIs.

Provides direct HTTP/2 & SSE streaming implementations with zero dependencies
on the official google-genai or openai SDKs, enabling lightweight execution
on Android / Termux and low-resource environments.
"""

from __future__ import annotations

import asyncio
from concurrent.futures import ThreadPoolExecutor
import json
import logging
import os
import re
import time
import uuid
from collections.abc import AsyncIterator, Sequence
from typing import Any, Dict, List, Optional, Tuple

import httpx

from openjarvis.core.types import Message
from openjarvis.engine._base import (
    EngineConnectionError,
    EngineContextLengthError,
    estimate_prompt_tokens,
    looks_like_context_length_error,
    messages_to_dicts,
)
from openjarvis.engine._stubs import StreamChunk

logger = logging.getLogger(__name__)

GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
GOOGLE_OPENAI_COMPAT_BASE = "https://generativelanguage.googleapis.com/v1beta/openai"
GROQ_API_BASE = "https://api.groq.com/openai/v1"
OPENAI_API_BASE = "https://api.openai.com/v1"
XAI_API_BASE = "https://api.x.ai/v1"
OPENROUTER_API_BASE = "https://openrouter.ai/api/v1"
DEFAULT_GEMINI_CHAT_MODEL = "gemini-2.5-flash"


# ---------------------------------------------------------------------------
# Google Gemini REST Helpers
# ---------------------------------------------------------------------------


def normalize_openai_tools(tools: Any) -> List[Dict[str, Any]]:
    """Convert any tool definitions (BaseTool, ToolSpec, dict) to standard OpenAI tool dicts."""
    if not tools:
        return []
    normalized: List[Dict[str, Any]] = []
    for item in tools:
        if hasattr(item, "to_openai_function") and callable(item.to_openai_function):
            normalized.append(item.to_openai_function())
        elif isinstance(item, dict):
            if "type" in item and "function" in item:
                normalized.append(item)
            elif "name" in item:
                normalized.append({
                    "type": "function",
                    "function": {
                        "name": item.get("name"),
                        "description": item.get("description", ""),
                        "parameters": item.get("parameters", {"type": "object", "properties": {}}),
                    },
                })
        elif hasattr(item, "spec"):
            spec = getattr(item, "spec")
            normalized.append({
                "type": "function",
                "function": {
                    "name": getattr(spec, "name", str(item)),
                    "description": getattr(spec, "description", ""),
                    "parameters": getattr(spec, "parameters", {"type": "object", "properties": {}}),
                },
            })
    return normalized


def convert_tools_to_gemini(
    openai_tools: Sequence[Any],
) -> List[Dict[str, Any]]:
    """Convert OpenAI-format function tools to Gemini function declarations."""
    normalized = normalize_openai_tools(openai_tools)
    declarations = []
    for tool in normalized:
        func = tool.get("function", {})
        declarations.append(
            {
                "name": func.get("name", ""),
                "description": func.get("description", ""),
                "parameters": func.get("parameters", {}),
            }
        )
    return declarations


def build_gemini_contents(
    messages: Sequence[Message],
    thought_sigs: Optional[Dict[str, bytes]] = None,
) -> Tuple[str, List[Dict[str, Any]]]:
    """Convert openjarvis Message sequence into Gemini contents and system text."""
    system_text = ""
    contents: List[Dict[str, Any]] = []

    for m in messages:
        role = m.role.value
        if role == "system":
            system_text = m.content
        elif role == "tool":
            fn_response = {
                "functionResponse": {
                    "name": m.name or "unknown",
                    "response": {"result": m.content},
                }
            }
            # Merge consecutive tool responses into one user turn if previous was user
            if (
                contents
                and contents[-1]["role"] == "user"
                and contents[-1]["parts"]
                and "functionResponse" in contents[-1]["parts"][-1]
            ):
                contents[-1]["parts"].append(fn_response)
            else:
                contents.append({"role": "user", "parts": [fn_response]})
        elif role == "assistant" and m.tool_calls:
            parts: List[Dict[str, Any]] = []
            if m.content:
                parts.append({"text": m.content})
            for tc in m.tool_calls:
                args = tc.arguments
                if isinstance(args, str):
                    try:
                        args = json.loads(args)
                    except (json.JSONDecodeError, TypeError):
                        args = {"input": args}
                fc_part: Dict[str, Any] = {
                    "functionCall": {
                        "name": tc.name,
                        "args": args if isinstance(args, dict) else {},
                    }
                }
                if thought_sigs and tc.id in thought_sigs:
                    fc_part["thoughtSignature"] = thought_sigs[tc.id]
                parts.append(fc_part)
            contents.append({"role": "model", "parts": parts})
        elif role == "assistant":
            contents.append({"role": "model", "parts": [{"text": m.content}]})
        else:
            contents.append({"role": "user", "parts": [{"text": m.content}]})

    return system_text, contents


def build_gemini_payload(
    system_text: str,
    contents: List[Dict[str, Any]],
    temperature: float,
    max_tokens: int,
    tools: Optional[List[Dict[str, Any]]] = None,
    response_format: Optional[Any] = None,
    thinking_budget: Optional[int] = None,
) -> Dict[str, Any]:
    """Construct JSON payload for Gemini generateContent / streamGenerateContent."""
    gen_cfg: Dict[str, Any] = {
        "temperature": temperature,
        "maxOutputTokens": max_tokens,
    }
    if thinking_budget is not None:
        gen_cfg["thinkingConfig"] = {"thinkingBudget": int(thinking_budget)}
    payload: Dict[str, Any] = {
        "contents": contents,
        "generationConfig": gen_cfg,
    }
    if system_text:
        payload["systemInstruction"] = {"parts": [{"text": system_text}]}
    if tools:
        declarations = convert_tools_to_gemini(tools)
        payload["tools"] = [{"functionDeclarations": declarations}]
    if response_format is not None:
        from openjarvis.engine._stubs import ResponseFormat

        if isinstance(response_format, ResponseFormat):
            payload["generationConfig"]["responseMimeType"] = "application/json"
            if response_format.schema:
                payload["generationConfig"]["responseSchema"] = response_format.schema
    return payload


def generate_gemini_rest(
    client: httpx.Client,
    api_key: str,
    model: str,
    messages: Sequence[Message],
    temperature: float = 0.7,
    max_tokens: int = 2500,
    thought_sigs: Optional[Dict[str, bytes]] = None,
    **kwargs: Any,
) -> Dict[str, Any]:
    """Synchronous Gemini completion via REST."""
    system_text, contents = build_gemini_contents(messages, thought_sigs)
    raw_tools = kwargs.pop("tools", None)
    response_format = kwargs.pop("response_format", None)
    thinking_budget = kwargs.pop("thinking_budget", None)
    voice_fast = bool(kwargs.pop("voice_fast", False))
    if thinking_budget is None and voice_fast:
        thinking_budget = 0
    payload = build_gemini_payload(
        system_text=system_text,
        contents=contents,
        temperature=temperature,
        max_tokens=max_tokens,
        tools=raw_tools,
        response_format=response_format,
        thinking_budget=thinking_budget,
    )

    url = f"{GEMINI_API_BASE}/{model}:generateContent?key={api_key}"
    t0 = time.monotonic()
    try:
        resp = client.post(url, json=payload)
        resp.raise_for_status()
    except httpx.HTTPStatusError as exc:
        err_msg = exc.response.text
        if looks_like_context_length_error(err_msg):
            raise EngineContextLengthError(f"Gemini context overflow: {err_msg}") from exc
        raise EngineConnectionError(f"Gemini API returned HTTP {exc.response.status_code}: {err_msg}") from exc
    except (httpx.ConnectError, httpx.TimeoutException) as exc:
        raise EngineConnectionError("Failed to connect to Gemini API") from exc

    elapsed = time.monotonic() - t0
    data = resp.json()

    text_parts: List[str] = []
    tool_calls: List[Dict[str, Any]] = []
    candidates = data.get("candidates", [])
    finish_reason = "stop"

    if candidates:
        first = candidates[0]
        finish_reason = first.get("finishReason", "stop").lower()
        parts = first.get("content", {}).get("parts", [])
        tool_idx = 0
        for part in parts:
            if not isinstance(part, dict) or part.get("thought") is True:
                continue
            if "text" in part and part["text"]:
                text_parts.append(part["text"])
            fc = part.get("functionCall") or part.get("function_call")
            if fc:
                name = fc.get("name", "")
                args = fc.get("args", {})
                tool_id = f"google_{uuid.uuid4().hex[:8]}_{tool_idx}"
                tool_idx += 1
                tc_item = {
                    "id": tool_id,
                    "index": tool_idx - 1,
                    "name": name,
                    "arguments": json.dumps(args),
                }
                sig = part.get("thoughtSignature") or part.get("thought_signature")
                if sig and thought_sigs is not None:
                    thought_sigs[tool_id] = sig
                    tc_item["thought_signature"] = sig
                tool_calls.append(tc_item)

    usage_meta = data.get("usageMetadata", {})
    prompt_tokens = usage_meta.get("promptTokenCount", 0)
    completion_tokens = usage_meta.get("candidatesTokenCount", 0)
    total_tokens = usage_meta.get("totalTokenCount", prompt_tokens + completion_tokens)

    res: Dict[str, Any] = {
        "content": sanitize_model_output("\n".join(text_parts)) if text_parts else "",
        "usage": {
            "prompt_tokens": prompt_tokens,
            "completion_tokens": completion_tokens,
            "total_tokens": total_tokens,
        },
        "model": model,
        "finish_reason": finish_reason,
        "ttft": elapsed,
        "cost_usd": 0.0,
    }
    if tool_calls:
        res["tool_calls"] = tool_calls
    return res


async def stream_full_gemini_rest(
    async_client: httpx.AsyncClient,
    api_key: str,
    model: str,
    messages: Sequence[Message],
    temperature: float = 0.7,
    max_tokens: int = 2500,
    thought_sigs: Optional[Dict[str, bytes]] = None,
    **kwargs: Any,
) -> AsyncIterator[StreamChunk]:
    """Async SSE streaming for Gemini with full tool_calls support."""
    system_text, contents = build_gemini_contents(messages, thought_sigs)
    raw_tools = kwargs.pop("tools", None)
    response_format = kwargs.pop("response_format", None)
    thinking_budget = kwargs.pop("thinking_budget", None)
    voice_fast = bool(kwargs.pop("voice_fast", False))
    if thinking_budget is None and voice_fast:
        thinking_budget = 0
    payload = build_gemini_payload(
        system_text=system_text,
        contents=contents,
        temperature=temperature,
        max_tokens=max_tokens,
        tools=raw_tools,
        response_format=response_format,
        thinking_budget=thinking_budget,
    )

    url = f"{GEMINI_API_BASE}/{model}:streamGenerateContent?alt=sse&key={api_key}"
    stream_id = uuid.uuid4().hex[:8]
    tool_idx = 0
    final_usage: Optional[Dict[str, Any]] = None
    finish_reason: Optional[str] = None

    try:
        async with async_client.stream("POST", url, json=payload) as resp:
            if not resp.is_success:
                await resp.aread()
                err_text = resp.text
                if looks_like_context_length_error(err_text):
                    raise EngineContextLengthError(f"Gemini context overflow: {err_text}")
                raise EngineConnectionError(f"Gemini stream returned HTTP {resp.status_code}: {err_text}")

            async for line in resp.aiter_lines():
                if not line.startswith("data:"):
                    continue
                data_str = line[len("data:") :].strip()
                if not data_str or data_str == "[DONE]":
                    break
                try:
                    data = json.loads(data_str)
                except json.JSONDecodeError:
                    continue

                usage_meta = data.get("usageMetadata")
                if usage_meta:
                    p = usage_meta.get("promptTokenCount", 0)
                    c = usage_meta.get("candidatesTokenCount", 0)
                    final_usage = {
                        "prompt_tokens": p,
                        "completion_tokens": c,
                        "total_tokens": usage_meta.get("totalTokenCount", p + c),
                    }

                candidates = data.get("candidates", [])
                if not candidates:
                    continue

                candidate = candidates[0]
                if "finishReason" in candidate:
                    finish_reason = candidate["finishReason"].lower()

                parts = candidate.get("content", {}).get("parts", [])
                calls: List[Dict[str, Any]] = []

                for part in parts:
                    if not isinstance(part, dict) or part.get("thought") is True:
                        continue
                    text = part.get("text")
                    if text:
                        yield StreamChunk(content=text)

                    fc = part.get("functionCall") or part.get("function_call")
                    if fc:
                        name = fc.get("name", "")
                        args = fc.get("args", {})
                        tool_id = f"google_{stream_id}_{tool_idx}"
                        tool_idx += 1
                        tool_call = {
                            "index": tool_idx - 1,
                            "id": tool_id,
                            "type": "function",
                            "function": {
                                "name": name,
                                "arguments": json.dumps(args),
                            },
                        }
                        sig = part.get("thoughtSignature") or part.get("thought_signature")
                        if sig and thought_sigs is not None:
                            thought_sigs[tool_id] = sig
                            tool_call["thought_signature"] = sig
                        calls.append(tool_call)

                if calls:
                    yield StreamChunk(tool_calls=calls)

    except (httpx.ConnectError, httpx.TimeoutException) as exc:
        raise EngineConnectionError("Gemini streaming connection failed") from exc

    if finish_reason or final_usage:
        yield StreamChunk(finish_reason=finish_reason, usage=final_usage)


# ---------------------------------------------------------------------------
# OpenAI-Compatible & OpenRouter REST Helpers
# ---------------------------------------------------------------------------

QUOTA_EXHAUSTED_REPLY_FA = (
    "سهمیه روزانه مدل هوش مصنوعی تموم شده قربان؛ ولی تمام دستورات آفلاین گوشی "
    "مثل موزیک، تماس، دوربین و تنظیمات هنوز کامل کار میکنن. میتونید از تنظیمات مدل رو عوض کنید."
)
QUOTA_EXHAUSTED_REPLY_EN = (
    "Daily AI quota is exhausted, sir. Offline device controls remain fully active—you can switch models in Settings."
)


def safe_get_dict(obj: Any, key: str) -> Dict[str, Any]:
    """Safely extract a dict from obj[key], returning {} if missing or not a dict."""
    if not isinstance(obj, dict):
        return {}
    val = obj.get(key)
    return val if isinstance(val, dict) else {}


def safe_get_list(obj: Any, key: str) -> List[Any]:
    """Safely extract a list from obj[key], returning [] if missing or not a list."""
    if not isinstance(obj, dict):
        return []
    val = obj.get(key)
    return val if isinstance(val, list) else []


_META_MONOLOGUE_LINE_RE = (
    r"^(?:"
    r"The user is (?:asking|saying|requesting|trying to|wondering|looking for|inquiring)\b|"
    r"As (?:J\.?A\.?R\.?V\.?I\.?S\.?|an AI(?: assistant)?),?\s+I (?:should|need to|must|will|have to|ought to)\b|"
    r"(?:Thinking Process|Thought Process|Internal Thought|Chain of Thought)\s*:|"
    r"Let me think(?:\s+about|\s+through)?\b|"
    r"I should (?:provide|check|respond|answer)\b|"
    r"First,?\s+the user\b"
    r")"
)


def sanitize_model_output(raw: Any) -> str:
    """Strip <think>/<thought> blocks and leading untagged chain-of-thought monologue."""
    if raw is None:
        return ""
    import re
    text = str(raw)
    if not text.strip():
        return ""
    # Strip closed and unclosed <think>, <thinking>, and <thought> blocks
    text = re.sub(r"<(?:think(?:ing)?|thought)\b[^>]*>[\s\S]*?</(?:think(?:ing)?|thought)>", "", text, flags=re.IGNORECASE)
    text = re.sub(r"<(?:think(?:ing)?|thought)\b[^>]*>[\s\S]*$", "", text, flags=re.IGNORECASE)
    text = re.sub(r"</(?:think(?:ing)?|thought)>", "", text, flags=re.IGNORECASE).strip()
    if not text:
        return ""

    # Strip explicit leading thinking-process paragraphs or meta-monologue sentences
    meta_hdr = re.compile(
        r"^\s*(?:Thinking Process|Thought Process|Internal Thought|Chain of Thought)\s*:[\s\S]*?(?:\n\s*\n|$)",
        flags=re.IGNORECASE,
    )
    text = meta_hdr.sub("", text).strip()
    sentence_prefix_re = re.compile(_META_MONOLOGUE_LINE_RE, flags=re.IGNORECASE)
    for _ in range(10):
        stripped = text.lstrip()
        if not stripped or not sentence_prefix_re.match(stripped):
            break
        # Drop up to first newline or sentence terminator
        m_end = re.search(r"(?:[.!?؟؛](?=\s|$)|\n+)", stripped)
        if not m_end:
            text = ""
            break
        text = stripped[m_end.end():].strip()

    return text.strip()


def _clean_reasoning_fallback_text(raw: Any) -> str:
    """Internal reasoning must NEVER leak as assistant output."""
    return ""


def safe_extract_message_content(data: Any) -> str:
    """Never-throw safe extractor for LLM assistant content ONLY (never leaks reasoning/thought)."""
    if not isinstance(data, dict):
        return ""
    choices = safe_get_list(data, "choices")
    if not choices:
        return ""
    first = choices[0] if isinstance(choices[0], dict) else {}
    msg = safe_get_dict(first, "message")
    content = msg.get("content")
    if isinstance(content, list):
        parts_text: List[str] = []
        for part in content:
            if not isinstance(part, dict):
                continue
            if part.get("thought") is True:
                continue
            ptype = str(part.get("type") or "").lower()
            if ptype in ("thinking", "thought", "reasoning"):
                continue
            ptxt = part.get("text")
            if ptxt:
                parts_text.append(str(ptxt))
        return sanitize_model_output("".join(parts_text))
    if content is not None:
        return sanitize_model_output(str(content))
    return ""


def safe_extract_tool_calls(data: Any) -> List[Dict[str, Any]]:
    """Never-throw safe extractor for OpenAI-style tool calls."""
    if not isinstance(data, dict):
        return []
    choices = safe_get_list(data, "choices")
    if not choices:
        return []
    first = choices[0] if isinstance(choices[0], dict) else {}
    msg = safe_get_dict(first, "message")
    raw_calls = safe_get_list(msg, "tool_calls")
    results: List[Dict[str, Any]] = []
    for tc in raw_calls:
        if not isinstance(tc, dict):
            continue
        fn = safe_get_dict(tc, "function")
        args_raw = fn.get("arguments", "{}")
        if isinstance(args_raw, dict):
            args_str = json.dumps(args_raw)
        else:
            args_str = str(args_raw or "{}")
        results.append({
            "id": str(tc.get("id") or ""),
            "name": str(fn.get("name") or ""),
            "arguments": args_str,
        })
    return results


def _safe_resp_text(resp: Any) -> str:
    """Safely read response text without raising on mocks or stream states."""
    try:
        txt = getattr(resp, "text", "")
        return txt if isinstance(txt, str) else ""
    except Exception:
        return ""


def is_quota_status_or_text(status_code: Optional[int], err_text: str = "") -> bool:
    """Detect if HTTP error or response body represents quota or rate-limit exhaustion."""
    if status_code in (402, 429):
        return True
    if not isinstance(err_text, str):
        return False
    t_lower = err_text.lower()
    return any(k in t_lower for k in ("quota", "insufficient_quota", "rate limit", "credits", "free request limit", "exceeded your current quota"))


def _log_upstream_failure(
    phase: str,
    model: str,
    status_code: Optional[int],
    err_snippet: str = "",
) -> None:
    """Log exact HTTP status code, model name, and upstream error snippet."""
    snippet = (err_snippet or "").replace("\n", " ").strip()[:300]
    logger.warning(
        "OpenAI-compat %s failed: model=%s status=%s error=%s",
        phase,
        model,
        status_code if status_code is not None else "N/A",
        snippet or "<empty>",
    )


def _should_send_openrouter_reasoning(model_id: str) -> bool:
    """Return True ONLY for known reasoning model IDs/prefixes (never arbitrary free models)."""
    ml = (model_id or "").strip().lower()
    if not ml:
        return False
    base = ml.split("/", 1)[-1]
    if (
        "deepseek-r1" in ml
        or "nemotron" in ml
        or "qwq" in ml
        or "thinking" in ml
        or "reasoner" in ml
    ):
        return True
    if base.startswith(("o1-", "o3-", "o4-", "o1:", "o3:", "o4:")) or base in ("o1", "o3", "o4"):
        return True
    return False


def _build_minimal_clean_payload(
    model_id: str,
    messages_dicts: List[Dict[str, Any]],
    max_tokens: Optional[int] = None,
) -> Dict[str, Any]:
    """Construct a bare-minimum non-streaming payload stripped of optional parameters."""
    payload: Dict[str, Any] = {
        "model": model_id,
        "messages": messages_dicts,
        "stream": False,
    }
    if max_tokens is not None and max_tokens > 0:
        payload["max_tokens"] = int(max_tokens)
    return payload


DEAD_MODEL_TTL_S: float = 3600.0       # 60 minutes for confirmed HTTP 404 dead models
RATE_LIMIT_COOLDOWN_S: float = 120.0   # 2 minutes for HTTP 429 rate-limited models
OPENROUTER_CATALOG_TTL_S: float = 1800.0  # 30 minutes live catalog cache
OPENROUTER_CATALOG_FAILURE_COOLDOWN_S: float = 30.0

LOCAL_FREE_FALLBACK_POOL: List[str] = ["openrouter/free"]
FREE_MODEL_FALLBACK_POOL: List[str] = list(LOCAL_FREE_FALLBACK_POOL)
VOICE_FAST_MODEL_POOL: List[str] = list(LOCAL_FREE_FALLBACK_POOL)
CURATED_FREE_MODELS: List[Dict[str, Any]] = []

# In-memory health & discovery caches
dead_models_cache: Dict[str, float] = {}
rate_limit_cooldown_cache: Dict[str, float] = {}

_OPENROUTER_LIVE_FREE_MODELS: List[str] = []
_OPENROUTER_LIVE_MODELS_DETAILED: List[Dict[str, Any]] = []
_OPENROUTER_FULL_CATALOG_IDS: List[str] = []
_OPENROUTER_LIVE_MODELS_TS: float = 0.0
_OPENROUTER_LIVE_MODELS_FAIL_TS: float = 0.0
_OPENROUTER_LIVE_MODELS_FETCHED: bool = False

_EXCLUDED_CATALOG_SUBSTRINGS = (
    "embed",
    "embedding",
    "moderation",
    "llama-guard",
    "safeguard",
    "rerank",
    "lyria",
    "whisper",
    "tts",
    "dall-e",
    "imagen",
    "flux",
    "stable-diffusion",
    "midjourney",
    "sora",
    "veo",
)

_DEAD_MODEL_ERROR_PHRASES = (
    "unavailable for free",
    "no longer available",
    "no endpoints found",
    "is not a valid model",
    "model not found",
    "does not exist",
)

_CONTEXT_BLOCK_PREFIX_RE = re.compile(
    r"^(?:\[(?:CURRENT DATE|LONG-TERM MEMORY|LANGUAGE OVERRIDE|RELEVANT APPS|"
    r"Screen Context|REAL WEB SEARCH RESULTS|LIVE WEB SEARCH RESULTS|"
    r"CRITICAL IMAGE RULE|ACTIVE[^\]]*)\]:?[\s\S]*?(?:\n\n|\Z))+",
    re.IGNORECASE,
)


def _prune_expired_caches(now: Optional[float] = None) -> None:
    """Drop expired TTL entries from dead_models_cache and rate_limit_cooldown_cache."""
    ts = time.monotonic() if now is None else now
    for cache in (dead_models_cache, rate_limit_cooldown_cache):
        expired = [k for k, exp in cache.items() if ts >= exp]
        for k in expired:
            cache.pop(k, None)


def mark_model_dead(model_id: str, reason: str = "", ttl: float = DEAD_MODEL_TTL_S) -> None:
    """Blacklist a confirmed 404/unavailable model slug for 60 minutes."""
    clean = (model_id or "").strip()
    if not clean:
        return
    dead_models_cache[clean] = time.monotonic() + max(1.0, float(ttl))
    logger.warning(
        "Blacklisted dead OpenRouter model=%s for %.0fm (reason=%s)",
        clean,
        ttl / 60.0,
        (reason or "").replace("\n", " ").strip()[:160] or "HTTP 404",
    )


def is_model_dead(model_id: str) -> bool:
    """Return True if model_id is currently blacklisted due to HTTP 404 / unavailability."""
    clean = (model_id or "").strip()
    if not clean:
        return False
    _prune_expired_caches()
    return clean in dead_models_cache


def get_blacklisted_dead_models() -> List[str]:
    """Return currently active blacklisted dead model IDs."""
    _prune_expired_caches()
    return sorted(dead_models_cache.keys())


def cooldown_rate_limited_model(model_id: str, ttl: float = RATE_LIMIT_COOLDOWN_S) -> None:
    """Temporarily cool down a HTTP 429 rate-limited model for 2 minutes."""
    clean = (model_id or "").strip()
    if not clean:
        return
    rate_limit_cooldown_cache[clean] = time.monotonic() + max(1.0, float(ttl))
    logger.warning("Cooling down rate-limited model=%s for %.0fs", clean, ttl)


def is_model_cooled_down(model_id: str) -> bool:
    """Return True if model_id is in temporary HTTP 429 cooldown."""
    clean = (model_id or "").strip()
    if not clean:
        return False
    _prune_expired_caches()
    return clean in rate_limit_cooldown_cache


def get_rate_limited_models() -> List[str]:
    """Return currently cooled-down HTTP 429 model IDs."""
    _prune_expired_caches()
    return sorted(rate_limit_cooldown_cache.keys())


def clear_model_penalties(model_id: Optional[str] = None) -> None:
    """Clear blacklisted 404 / cooldown state for a specific model (e.g. saved in Settings) or all."""
    if model_id is None:
        dead_models_cache.clear()
        rate_limit_cooldown_cache.clear()
        return
    clean = model_id.strip()
    if clean:
        dead_models_cache.pop(clean, None)
        rate_limit_cooldown_cache.pop(clean, None)


def _is_dead_model_error(status_code: Optional[int], err_text: str = "") -> bool:
    """Detect HTTP 404 or explicit unavailable-model error responses that must NEVER be retried non-streaming."""
    if status_code == 404:
        return True
    t = (err_text or "").lower()
    if not t:
        return False
    return any(p in t for p in _DEAD_MODEL_ERROR_PHRASES)


def _extract_error_code_and_message(obj: Any) -> Tuple[Optional[int], str]:
    """Safely extract numeric error code and error text from a JSON error response/chunk."""
    if not isinstance(obj, dict):
        return None, ""
    err = obj.get("error")
    if not err:
        return None, ""
    if isinstance(err, dict):
        raw_code = err.get("code")
        try:
            code = int(raw_code) if raw_code is not None and str(raw_code).isdigit() else None
        except (TypeError, ValueError):
            code = None
        msg = str(err.get("message") or err)
        return code, msg
    return None, str(err)


def _extract_user_prompt_for_language(
    messages: Sequence[Message],
    user_prompt: Optional[str] = None,
) -> str:
    """Return the clean user prompt text (excluding system/history/injected memory/app headers)."""
    if isinstance(user_prompt, str) and user_prompt.strip():
        return user_prompt.strip()
    for m in reversed(list(messages)):
        role = getattr(m, "role", None)
        role_val = getattr(role, "value", role)
        if str(role_val).lower() == "user":
            raw = str(getattr(m, "content", "") or "").strip()
            if not raw:
                continue
            stripped = _CONTEXT_BLOCK_PREFIX_RE.sub("", raw).strip()
            return stripped or raw
    return ""


def detect_user_prompt_is_persian(
    messages: Sequence[Message],
    user_prompt: Optional[str] = None,
) -> bool:
    """Detect Persian/Arabic script strictly from the user's own prompt (never history/memory/apps)."""
    clean_prompt = _extract_user_prompt_for_language(messages, user_prompt=user_prompt)
    return bool(clean_prompt and re.search(r"[\u0600-\u06FF]", clean_prompt))


def _is_reasoning_model_id(model_id: str) -> bool:
    ml = (model_id or "").lower()
    return any(k in ml for k in ("reasoning", "reasoner", "nemotron", "deepseek-r1", "qwq", "thinking", ":thinking"))


def _is_heavy_reasoning_model(model_id: str) -> bool:
    """Identify heavy reasoning or giant (>150B) models sorted behind fast general instruct models."""
    ml = (model_id or "").lower()
    if any(k in ml for k in ("reasoning", "reasoner", "deepseek-r1", "qwq", "thinking", ":thinking", "ultra")):
        return True
    m_sz = re.search(r"(?:^|[-_/:])(\d+(?:\.\d+)?)b(?:[-_/:]|$)", ml)
    if m_sz:
        try:
            if float(m_sz.group(1)) >= 150.0:
                return True
        except ValueError:
            pass
    return False


def _extract_param_billions(model_id: str) -> float:
    m_sz = re.search(r"(?:^|[-_/:])(\d+(?:\.\d+)?)b(?:[-_/:]|$)", (model_id or "").lower())
    if m_sz:
        try:
            return float(m_sz.group(1))
        except ValueError:
            return 0.0
    return 0.0


def _is_zero_price(val: Any) -> bool:
    if val is None or val == "":
        return False
    try:
        return float(str(val).strip()) == 0.0
    except (TypeError, ValueError):
        return False


def _is_non_chat_catalog_item(model_id: str, item: Dict[str, Any]) -> bool:
    """Exclude embedding, image-only, moderation, and audio/music generation models."""
    if model_id == "openrouter/free":
        return False
    name_str = str(item.get("name") or "")
    combined = f"{model_id} {name_str}".lower()
    if any(tok in combined for tok in _EXCLUDED_CATALOG_SUBSTRINGS):
        return True

    arch = item.get("architecture")
    if isinstance(arch, dict):
        out_mods = [str(m).strip().lower() for m in (arch.get("output_modalities") or []) if m]
        if out_mods:
            if "text" not in out_mods:
                return True
            if any(m in out_mods for m in ("image", "embedding", "embeddings", "video")):
                return True
            if "audio" in out_mods and "omni" not in model_id.lower():
                return True
        modality = str(arch.get("modality") or "").strip().lower()
        if "embedding" in modality:
            return True
        if "->" in modality:
            out_side = modality.split("->", 1)[1].strip()
            if out_side in ("image", "audio", "embedding", "embeddings", "video"):
                return True
    return False


def _rank_free_model_key(meta: Dict[str, Any]) -> Tuple[int, int, int, int, str]:
    """Rank discovered free models: fast general instruct (non-tiny, non-heavy, good ctx) first."""
    mid = meta["id"]
    ml = mid.lower()
    ctx = int(meta.get("context_length") or 32768)
    params_b = _extract_param_billions(mid)
    is_heavy = _is_heavy_reasoning_model(mid)
    is_tiny = 0.0 < params_b < 4.0

    if is_heavy:
        tier = 2
    elif is_tiny:
        tier = 3
    else:
        tier = 0

    instruct_hints = ("flash", "lightning", "instruct", "-it:", "-it", "gemma", "llama", "qwen", "mistral", "ernie", "flint", "chat")
    has_fast_hint = 0 if any(k in ml for k in instruct_hints) else 1
    if ctx >= 128000:
        ctx_bucket = 0
    elif ctx >= 32768:
        ctx_bucket = 1
    elif ctx >= 8192:
        ctx_bucket = 2
    else:
        ctx_bucket = 3
    size_bucket = 0 if (7.0 <= params_b <= 75.0 or "flash" in ml or "lightning" in ml) else 1
    return (tier, has_fast_hint, ctx_bucket, size_bucket, ml)


def _parse_and_rank_openrouter_catalog(catalog_json: Any) -> Tuple[List[Dict[str, Any]], List[str], List[str]]:
    """Filter live OpenRouter catalog for chat-capable free models and rank for fast chat/voice."""
    raw_items = catalog_json.get("data", []) if isinstance(catalog_json, dict) else []
    if not isinstance(raw_items, list):
        return [], list(LOCAL_FREE_FALLBACK_POOL), []

    all_ids: List[str] = []
    seen_all = set()
    free_items: List[Dict[str, Any]] = []
    seen_free = set()
    router_meta: Optional[Dict[str, Any]] = None

    for item in raw_items:
        if not isinstance(item, dict):
            continue
        m_id = str(item.get("id") or "").strip()
        if not m_id:
            continue
        if m_id not in seen_all:
            seen_all.add(m_id)
            all_ids.append(m_id)

        pricing = item.get("pricing") or {}
        if not isinstance(pricing, dict):
            pricing = {}
        has_pricing = "prompt" in pricing or "completion" in pricing
        is_zero_priced = _is_zero_price(pricing.get("prompt")) and _is_zero_price(pricing.get("completion"))
        is_free = (m_id == "openrouter/free") or m_id.endswith(":free") or (has_pricing and is_zero_priced)
        if not is_free:
            continue
        if _is_non_chat_catalog_item(m_id, item):
            continue
        if m_id in seen_free:
            continue
        seen_free.add(m_id)

        arch = item.get("architecture") if isinstance(item.get("architecture"), dict) else {}
        in_mods = [str(m).strip().lower() for m in (arch.get("input_modalities") or []) if m]
        meta = {
            "id": m_id,
            "name": str(item.get("name") or m_id),
            "context_length": int(item.get("context_length") or 32768),
            "pricing": "free",
            "description": str(item.get("description") or "")[:160],
            "input_modalities": in_mods,
            "is_reasoning": _is_heavy_reasoning_model(m_id),
            "is_vision": ("image" in in_mods) or any(k in m_id.lower() for k in ("vision", "-vl", "gemma-4", "omni")),
        }
        if m_id == "openrouter/free":
            router_meta = meta
        else:
            free_items.append(meta)

    free_items.sort(key=_rank_free_model_key)

    if router_meta is None:
        router_meta = {
            "id": "openrouter/free",
            "name": "OpenRouter: Free Models Router",
            "context_length": 200000,
            "pricing": "free",
            "description": "OpenRouter automatic router across currently active free models.",
            "input_modalities": ["text", "image"],
            "is_reasoning": False,
            "is_vision": True,
        }

    # Place openrouter/free right near the top (#2 after fastest general instruct model, or #1 if solo)
    if free_items:
        ranked_detailed = [free_items[0], router_meta] + free_items[1:]
    else:
        ranked_detailed = [router_meta]

    ranked_ids = [m["id"] for m in ranked_detailed]
    return ranked_detailed, ranked_ids, all_ids


def _catalog_headers(api_key: Optional[str] = None) -> Dict[str, str]:
    headers: Dict[str, str] = {}
    effective_key = (
        (api_key or "").strip()
        or os.environ.get("OPENROUTER_API_KEY", "").strip()
        or os.environ.get("OPENAI_API_KEY", "").strip()
    )
    if effective_key:
        headers["Authorization"] = f"Bearer {effective_key}"
    return headers


def _update_catalog_cache(
    detailed: List[Dict[str, Any]],
    ids: List[str],
    all_ids: List[str],
    *,
    succeeded: bool,
) -> None:
    global _OPENROUTER_LIVE_FREE_MODELS, _OPENROUTER_LIVE_MODELS_DETAILED
    global _OPENROUTER_FULL_CATALOG_IDS, _OPENROUTER_LIVE_MODELS_TS
    global _OPENROUTER_LIVE_MODELS_FAIL_TS, _OPENROUTER_LIVE_MODELS_FETCHED
    now = time.monotonic()
    _OPENROUTER_LIVE_MODELS_DETAILED = detailed
    _OPENROUTER_LIVE_FREE_MODELS = ids
    if all_ids:
        _OPENROUTER_FULL_CATALOG_IDS = all_ids
    _OPENROUTER_LIVE_MODELS_FETCHED = True
    if succeeded:
        _OPENROUTER_LIVE_MODELS_TS = now
        _OPENROUTER_LIVE_MODELS_FAIL_TS = 0.0
    else:
        _OPENROUTER_LIVE_MODELS_TS = 0.0
        _OPENROUTER_LIVE_MODELS_FAIL_TS = now


def _is_catalog_cache_valid(force_refresh: bool = False) -> bool:
    if force_refresh:
        return False
    now = time.monotonic()
    if _OPENROUTER_LIVE_MODELS_TS > 0.0 and _OPENROUTER_LIVE_FREE_MODELS:
        if (now - _OPENROUTER_LIVE_MODELS_TS) < OPENROUTER_CATALOG_TTL_S:
            return True
    if _OPENROUTER_LIVE_MODELS_FAIL_TS > 0.0 and _OPENROUTER_LIVE_FREE_MODELS:
        if (now - _OPENROUTER_LIVE_MODELS_FAIL_TS) < OPENROUTER_CATALOG_FAILURE_COOLDOWN_S:
            return True
    return False


def fetch_live_free_models(
    force_refresh: bool = False,
    api_key: Optional[str] = None,
) -> List[str]:
    """Query OpenRouter live catalog (5s timeout, 30-min cache) and return ranked free model IDs."""
    if _is_catalog_cache_valid(force_refresh=force_refresh):
        return list(_OPENROUTER_LIVE_FREE_MODELS)

    headers = _catalog_headers(api_key)
    try:
        with httpx.Client(timeout=5.0) as client:
            resp = client.get(f"{OPENROUTER_API_BASE}/models", headers=headers)
        if resp.is_success:
            detailed, ids, all_ids = _parse_and_rank_openrouter_catalog(resp.json())
            if ids:
                _update_catalog_cache(detailed, ids, all_ids, succeeded=True)
                return list(ids)
        else:
            logger.warning("OpenRouter /models returned HTTP %s during free-model discovery", resp.status_code)
    except Exception as exc:
        logger.warning("Error fetching live free models from OpenRouter: %s", exc)

    fallback_detailed = [
        {
            "id": "openrouter/free",
            "name": "OpenRouter: Free Models Router",
            "context_length": 200000,
            "pricing": "free",
            "description": "Local fallback to OpenRouter Free Models Router when catalog fetch fails.",
            "input_modalities": ["text", "image"],
            "is_reasoning": False,
            "is_vision": True,
        }
    ]
    _update_catalog_cache(fallback_detailed, list(LOCAL_FREE_FALLBACK_POOL), [], succeeded=False)
    return list(LOCAL_FREE_FALLBACK_POOL)


async def afetch_live_free_models(
    force_refresh: bool = False,
    api_key: Optional[str] = None,
) -> List[str]:
    """Async version of fetch_live_free_models using 5s httpx timeout and 30-min cache."""
    if _is_catalog_cache_valid(force_refresh=force_refresh):
        return list(_OPENROUTER_LIVE_FREE_MODELS)

    headers = _catalog_headers(api_key)
    try:
        async with httpx.AsyncClient(timeout=5.0) as client:
            resp = await client.get(f"{OPENROUTER_API_BASE}/models", headers=headers)
        if resp.is_success:
            detailed, ids, all_ids = _parse_and_rank_openrouter_catalog(resp.json())
            if ids:
                _update_catalog_cache(detailed, ids, all_ids, succeeded=True)
                return list(ids)
        else:
            logger.warning("OpenRouter /models returned HTTP %s during async free-model discovery", resp.status_code)
    except Exception as exc:
        logger.warning("Error fetching live free models (async) from OpenRouter: %s", exc)

    fallback_detailed = [
        {
            "id": "openrouter/free",
            "name": "OpenRouter: Free Models Router",
            "context_length": 200000,
            "pricing": "free",
            "description": "Local fallback to OpenRouter Free Models Router when catalog fetch fails.",
            "input_modalities": ["text", "image"],
            "is_reasoning": False,
            "is_vision": True,
        }
    ]
    _update_catalog_cache(fallback_detailed, list(LOCAL_FREE_FALLBACK_POOL), [], succeeded=False)
    return list(LOCAL_FREE_FALLBACK_POOL)


def fetch_detailed_free_models(
    api_key: Optional[str] = None,
    force_refresh: bool = False,
) -> List[Dict[str, Any]]:
    """Fetch live free models with metadata from OpenRouter, cached for 30 minutes."""
    fetch_live_free_models(force_refresh=force_refresh, api_key=api_key)
    return [dict(item) for item in _OPENROUTER_LIVE_MODELS_DETAILED]


def get_openrouter_free_models(
    api_key: Optional[str] = None,
    force_refresh: bool = False,
) -> List[str]:
    """Compatibility wrapper returning live discovered free OpenRouter model IDs."""
    return fetch_live_free_models(force_refresh=force_refresh, api_key=api_key)


_PROVIDER_ALIAS_MAP: Dict[str, str] = {
    "google": "google_ai_studio",
    "gemini": "google_ai_studio",
    "google_ai_studio": "google_ai_studio",
    "openrouter": "openrouter",
    "groq": "groq",
    "xai": "xai",
    "openai": "openai",
    "custom": "custom",
}

_EXCLUDED_NON_CHAT_MODEL_TOKENS = (
    "embedding",
    "embed-",
    "text-embedding",
    "aqa",
    "imagen",
    "veo",
    "lyria",
    "-tts",
    "tts-",
    "whisper",
    "guard",
    "moderation",
    "native-audio",
    "audio-preview",
    "realtime-preview",
    "robotics",
    "dall-e",
)


def detect_provider(
    api_key: Optional[str] = None,
    explicit_provider: Optional[str] = None,
    custom_base_url: Optional[str] = None,
) -> str:
    """Strictly detect the target AI provider from API key prefix, optional explicit provider, or base URL."""
    key = (api_key or "").strip()
    if key.startswith("AIza"):
        return "google_ai_studio"
    if key.startswith("sk-or-"):
        return "openrouter"
    if key.startswith("gsk_"):
        return "groq"
    if key.startswith("xai-"):
        return "xai"
    if key.startswith("sk-"):
        base_low = (custom_base_url or "").strip().lower()
        if base_low and not any(d in base_low for d in ("openrouter.ai", "api.openai.com", "api.groq.com", "generativelanguage.googleapis.com", "api.x.ai")):
            return "custom"
        return "openai"

    exp = _PROVIDER_ALIAS_MAP.get((explicit_provider or "").strip().lower(), "")
    if exp:
        return exp

    base_low = (custom_base_url or "").strip().lower()
    if "generativelanguage.googleapis.com" in base_low:
        return "google_ai_studio"
    if "api.groq.com" in base_low:
        return "groq"
    if "api.x.ai" in base_low:
        return "xai"
    if "openrouter.ai" in base_low:
        return "openrouter"
    if "api.openai.com" in base_low:
        return "openai"
    if base_low:
        return "custom"
    return "openrouter"


def provider_display_label(provider: str) -> str:
    return {
        "google_ai_studio": "Google AI Studio",
        "openrouter": "OpenRouter",
        "groq": "Groq",
        "xai": "xAI",
        "openai": "OpenAI",
        "custom": "Custom OpenAI-Compatible",
    }.get(provider, provider or "Unknown")


def normalize_model_for_provider(provider: str, model: Optional[str]) -> str:
    """Cleanly adapt model IDs for a detected provider (strip accidental ':free' / 'models/' prefixes)."""
    m = (model or "").strip()
    if provider == "google_ai_studio":
        if m.startswith("models/"):
            m = m[len("models/") :]
        if m.startswith("openrouter/"):
            m = m[len("openrouter/") :]
        if m.endswith(":free"):
            m = m[: -len(":free")]
        if m.startswith("google/"):
            m = m[len("google/") :]
        low = m.lower()
        if not m or m == "free" or ("gemini" not in low and not low.startswith("gemma")):
            return DEFAULT_GEMINI_CHAT_MODEL
        return m

    if provider in ("groq", "xai", "openai", "custom"):
        if m.startswith("openrouter/"):
            m = m[len("openrouter/") :]
        if m.endswith(":free"):
            m = m[: -len(":free")]
        return m

    return _normalize_openrouter_slug(m)


def resolve_provider_chat_target(
    api_key: Optional[str],
    base_url: Optional[str],
    model: Optional[str],
    explicit_provider: Optional[str] = None,
) -> Tuple[str, str, str]:
    """Resolve `(provider, chat_base_url, cleaned_model)` with strict API-key precedence."""
    prov = detect_provider(api_key=api_key, explicit_provider=explicit_provider, custom_base_url=base_url)
    clean_base = (base_url or "").strip().rstrip("/")

    if prov == "google_ai_studio":
        eff_base = GOOGLE_OPENAI_COMPAT_BASE
    elif prov == "groq":
        eff_base = GROQ_API_BASE
    elif prov == "xai":
        eff_base = XAI_API_BASE
    elif prov == "openrouter":
        eff_base = clean_base if "openrouter" in clean_base.lower() else OPENROUTER_API_BASE
    elif prov == "custom" and clean_base:
        eff_base = clean_base
    else:
        eff_base = clean_base or OPENAI_API_BASE

    eff_model = normalize_model_for_provider(prov, model)
    return prov, eff_base, eff_model


def _rank_google_model_key(model_id: str) -> Tuple[int, str]:
    low = model_id.lower()
    if low == "gemini-2.5-flash":
        return (0, low)
    if low == "gemini-2.5-flash-lite":
        return (1, low)
    if low == "gemini-2.0-flash":
        return (2, low)
    if low == "gemini-2.5-pro":
        return (3, low)
    if low == "gemini-2.0-flash-lite":
        return (4, low)
    if low.startswith("gemini-2.5"):
        return (5, low)
    if low.startswith("gemini-2.0"):
        return (6, low)
    if "flash" in low and "exp" not in low:
        return (7, low)
    if "pro" in low and "exp" not in low:
        return (8, low)
    return (9, low)


def _rank_groq_model_key(model_id: str) -> Tuple[int, str]:
    low = model_id.lower()
    if "llama-3.3-70b" in low:
        return (0, low)
    if "llama-3.1-8b-instant" in low:
        return (1, low)
    if "llama-4" in low:
        return (2, low)
    if "qwen" in low:
        return (3, low)
    if "gemma" in low:
        return (4, low)
    return (5, low)


def _probe_single_openai_compat_model(
    chat_base_url: str,
    api_key: str,
    model_id: str,
    *,
    extra_headers: Optional[Dict[str, str]] = None,
    timeout_s: float = 4.0,
) -> Dict[str, Any]:
    """Run a 1-token chat probe to confirm whether *model_id* returns HTTP 200 for *api_key*."""
    probe_url = f"{chat_base_url.rstrip('/')}/chat/completions"
    headers: Dict[str, str] = {"Content-Type": "application/json"}
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"
    if extra_headers:
        headers.update(extra_headers)
    payload = {
        "model": model_id,
        "messages": [{"role": "user", "content": "hi"}],
        "max_tokens": 1,
    }
    try:
        try:
            ctx = httpx.Client(timeout=timeout_s)
        except TypeError:
            ctx = httpx.Client()
        with ctx as client:
            post_fn = getattr(client, "post", None)
            if not callable(post_fn):
                return {"model": model_id, "state": "unprobed"}
            try:
                resp = post_fn(probe_url, headers=headers, json=payload, timeout=timeout_s)
            except TypeError:
                resp = post_fn(probe_url, headers=headers, json=payload)
        code = int(getattr(resp, "status_code", 200) or 200)
        text = _safe_resp_text(resp)
        if 200 <= code < 300:
            return {"model": model_id, "state": "verified", "code": code}
        err_msg = text
        try:
            body_json = resp.json()
            if isinstance(body_json, dict) and "error" in body_json:
                _, extracted = _extract_error_code_and_message(body_json)
                if extracted:
                    err_msg = extracted
        except Exception:
            pass
        return {"model": model_id, "state": "failed", "code": code, "error": err_msg[:200]}
    except Exception as exc:
        return {"model": model_id, "state": "unprobed", "error": str(exc)[:120]}


def _probe_models_concurrently(
    chat_base_url: str,
    api_key: str,
    candidates: List[Dict[str, Any]],
    *,
    max_probes: int = 6,
    extra_headers: Optional[Dict[str, str]] = None,
) -> Dict[str, Dict[str, Any]]:
    """Concurrently verify up to *max_probes* candidate chat models with max_tokens=1, 4s timeout."""
    probe_targets = [str(m.get("id") or "") for m in candidates[:max_probes] if m.get("id")]
    if not probe_targets:
        return {}
    results: Dict[str, Dict[str, Any]] = {}
    with ThreadPoolExecutor(max_workers=min(max_probes, len(probe_targets))) as pool:
        futs = {
            pool.submit(
                _probe_single_openai_compat_model,
                chat_base_url,
                api_key,
                mid,
                extra_headers=extra_headers,
                timeout_s=4.0,
            ): mid
            for mid in probe_targets
        }
        for fut, mid in futs.items():
            try:
                results[mid] = fut.result(timeout=5.0)
            except Exception as exc:
                results[mid] = {"model": mid, "state": "unprobed", "error": str(exc)[:120]}
    return results


def _discover_google_ai_studio_models(
    api_key: str,
    *,
    verify_live: bool = True,
) -> Dict[str, Any]:
    """Fetch and live-verify real models from Google AI Studio (`generativelanguage.googleapis.com`)."""
    clean_key = (api_key or "").strip()
    if not clean_key or len(clean_key) < 12:
        return {
            "status": "error",
            "provider": "google_ai_studio",
            "provider_label": provider_display_label("google_ai_studio"),
            "verified": False,
            "verified_count": 0,
            "models": [],
            "error": "Google AI Studio API key is missing or too short.",
            "status_code": 401,
        }

    catalog_url = f"{GEMINI_API_BASE}?key={clean_key}"
    try:
        try:
            ctx = httpx.Client(timeout=8.0)
        except TypeError:
            ctx = httpx.Client()
        with ctx as client:
            resp = client.get(catalog_url)
    except Exception as exc:
        return {
            "status": "error",
            "provider": "google_ai_studio",
            "provider_label": provider_display_label("google_ai_studio"),
            "verified": False,
            "verified_count": 0,
            "models": [],
            "error": f"Failed reaching Google AI Studio: {exc}",
            "status_code": 504,
        }

    status_code = int(getattr(resp, "status_code", 200) or 200)
    if not (200 <= status_code < 300):
        err_msg = _safe_resp_text(resp)
        try:
            err_json = resp.json()
            if isinstance(err_json, dict) and "error" in err_json:
                err_msg = err_json["error"].get("message") or str(err_json["error"])
        except Exception:
            pass
        return {
            "status": "error",
            "provider": "google_ai_studio",
            "provider_label": provider_display_label("google_ai_studio"),
            "verified": False,
            "verified_count": 0,
            "models": [],
            "error": f"Google AI Studio key verification failed (HTTP {status_code}): {err_msg}",
            "status_code": status_code,
        }

    data = resp.json() if hasattr(resp, "json") else {}
    raw_models = data.get("models", []) if isinstance(data, dict) else []
    parsed: List[Dict[str, Any]] = []
    seen_ids = set()

    for item in raw_models:
        if not isinstance(item, dict):
            continue
        methods = item.get("supportedGenerationMethods") or []
        if "generateContent" not in methods:
            continue
        raw_name = str(item.get("name") or "").strip()
        mid = raw_name[len("models/") :] if raw_name.startswith("models/") else raw_name
        if not mid or mid in seen_ids:
            continue
        low = mid.lower()
        if any(tok in low for tok in _EXCLUDED_NON_CHAT_MODEL_TOKENS):
            continue
        seen_ids.add(mid)
        display_name = str(item.get("displayName") or mid).strip()
        in_toks = int(item.get("inputTokenLimit") or 1048576)
        desc = str(item.get("description") or f"Google AI Studio ({mid})").strip()
        parsed.append({
            "id": mid,
            "name": display_name,
            "context_length": in_toks,
            "pricing": "free_tier",
            "description": desc,
            "provider": "google_ai_studio",
            "verified": False,
        })

    parsed.sort(key=lambda m: _rank_google_model_key(m["id"]))

    if not parsed:
        return {
            "status": "error",
            "provider": "google_ai_studio",
            "provider_label": provider_display_label("google_ai_studio"),
            "verified": False,
            "verified_count": 0,
            "models": [],
            "error": "No chat-capable Gemini models returned for this Google AI Studio key.",
            "status_code": 404,
        }

    verified_count = 0
    if verify_live:
        probes = _probe_models_concurrently(GOOGLE_OPENAI_COMPAT_BASE, clean_key, parsed, max_probes=6)
        auth_failures = [p for p in probes.values() if p.get("code") in (401, 403)]
        if len(auth_failures) == len(probes) and probes:
            first_err = auth_failures[0].get("error") or "API key invalid or forbidden"
            code = auth_failures[0].get("code") or 403
            return {
                "status": "error",
                "provider": "google_ai_studio",
                "provider_label": provider_display_label("google_ai_studio"),
                "verified": False,
                "verified_count": 0,
                "models": [],
                "error": f"Google AI Studio key failed verification (HTTP {code}): {first_err}",
                "status_code": code,
            }
        kept: List[Dict[str, Any]] = []
        for entry in parsed:
            pr = probes.get(entry["id"])
            if pr is None:
                kept.append(entry)
                continue
            if pr.get("state") == "verified":
                entry["verified"] = True
                entry["description"] = f"Verified Live (Google AI Studio) • {entry['description']}"
                verified_count += 1
                kept.append(entry)
            elif pr.get("state") == "unprobed":
                kept.append(entry)
            else:
                pcode = pr.get("code")
                # Drop confirmed 400/404 unavailable models when live probing is active; keep 429 only if nothing verified
                if pcode not in (400, 404, 429):
                    kept.append(entry)
        if not kept:
            kept = [entry for entry in parsed if probes.get(entry["id"], {}).get("code") not in (400, 404)]
        kept.sort(key=lambda m: (0 if m.get("verified") else 1, _rank_google_model_key(m["id"])))
        parsed = kept

    return {
        "status": "success",
        "provider": "google_ai_studio",
        "provider_label": provider_display_label("google_ai_studio"),
        "verified": verified_count > 0,
        "verified_count": verified_count,
        "models": parsed,
        "error": None,
        "status_code": 200,
    }


def _discover_openai_compat_provider_models(
    provider: str,
    base_url: str,
    api_key: str,
    *,
    verify_live: bool = True,
) -> Dict[str, Any]:
    """Fetch and live-verify real models from Groq, xAI, OpenAI, or a custom OpenAI-compatible endpoint."""
    label = provider_display_label(provider)
    clean_key = (api_key or "").strip()
    clean_base = base_url.rstrip("/")
    headers = {"Accept": "application/json"}
    if clean_key:
        headers["Authorization"] = f"Bearer {clean_key}"

    try:
        try:
            ctx = httpx.Client(timeout=8.0)
        except TypeError:
            ctx = httpx.Client()
        with ctx as client:
            resp = client.get(f"{clean_base}/models", headers=headers)
    except Exception as exc:
        return {
            "status": "error",
            "provider": provider,
            "provider_label": label,
            "verified": False,
            "verified_count": 0,
            "models": [],
            "error": f"Failed reaching {label} /models: {exc}",
            "status_code": 504,
        }

    status_code = int(getattr(resp, "status_code", 200) or 200)
    if not (200 <= status_code < 300):
        err_msg = _safe_resp_text(resp)
        try:
            ej = resp.json()
            if isinstance(ej, dict) and "error" in ej:
                _, extracted = _extract_error_code_and_message(ej)
                if extracted:
                    err_msg = extracted
        except Exception:
            pass
        return {
            "status": "error",
            "provider": provider,
            "provider_label": label,
            "verified": False,
            "verified_count": 0,
            "models": [],
            "error": f"{label} rejected key (HTTP {status_code}): {err_msg}",
            "status_code": status_code,
        }

    data = resp.json() if hasattr(resp, "json") else {}
    raw_items = data.get("data", []) if isinstance(data, dict) else []
    parsed: List[Dict[str, Any]] = []
    seen = set()

    for item in raw_items:
        if not isinstance(item, dict):
            continue
        mid = str(item.get("id") or "").strip()
        if not mid or mid in seen:
            continue
        low = mid.lower()
        if any(tok in low for tok in _EXCLUDED_NON_CHAT_MODEL_TOKENS):
            continue
        seen.add(mid)
        ctx_len = int(item.get("context_window") or item.get("context_length") or 32768)
        parsed.append({
            "id": mid,
            "name": str(item.get("name") or mid).strip(),
            "context_length": ctx_len,
            "pricing": "free_tier" if provider == "groq" else "provider",
            "description": f"{label} live model",
            "provider": provider,
            "verified": False,
        })

    if provider == "groq":
        parsed.sort(key=lambda m: _rank_groq_model_key(m["id"]))

    if not parsed:
        return {
            "status": "error",
            "provider": provider,
            "provider_label": label,
            "verified": False,
            "verified_count": 0,
            "models": [],
            "error": f"No chat models found on {label}.",
            "status_code": 404,
        }

    verified_count = 0
    if verify_live and clean_key:
        probes = _probe_models_concurrently(clean_base, clean_key, parsed, max_probes=6)
        kept: List[Dict[str, Any]] = []
        for entry in parsed:
            pr = probes.get(entry["id"])
            if pr is None:
                kept.append(entry)
            elif pr.get("state") == "verified":
                entry["verified"] = True
                entry["description"] = f"Verified Live ({label})"
                verified_count += 1
                kept.append(entry)
            elif pr.get("state") == "unprobed" or pr.get("code") not in (400, 404):
                kept.append(entry)
        if kept:
            kept.sort(key=lambda m: (0 if m.get("verified") else 1))
            parsed = kept

    return {
        "status": "success",
        "provider": provider,
        "provider_label": label,
        "verified": verified_count > 0,
        "verified_count": verified_count,
        "models": parsed,
        "error": None,
        "status_code": 200,
    }


def discover_provider_models(
    api_key: Optional[str] = None,
    *,
    provider: Optional[str] = None,
    base_url: Optional[str] = None,
    force_refresh: bool = False,
    verify_live: bool = True,
) -> Dict[str, Any]:
    """Discover & optionally verify live models specifically for the user's detected AI provider."""
    clean_key = (api_key or "").strip()
    detected = detect_provider(api_key=clean_key, explicit_provider=provider, custom_base_url=base_url)

    if detected == "google_ai_studio":
        eff_key = clean_key or (os.environ.get("GEMINI_API_KEY") or "").strip()
        return _discover_google_ai_studio_models(eff_key, verify_live=verify_live)

    if detected == "groq":
        eff_key = clean_key or (os.environ.get("OPENAI_API_KEY") or "").strip()
        return _discover_openai_compat_provider_models("groq", GROQ_API_BASE, eff_key, verify_live=verify_live)

    if detected == "xai":
        eff_key = clean_key or (os.environ.get("OPENAI_API_KEY") or "").strip()
        return _discover_openai_compat_provider_models("xai", XAI_API_BASE, eff_key, verify_live=verify_live)

    if detected in ("openai", "custom"):
        eff_key = clean_key or (os.environ.get("OPENAI_API_KEY") or "").strip()
        eff_base = (base_url or os.environ.get("OPENAI_BASE_URL") or OPENAI_API_BASE).strip().rstrip("/")
        return _discover_openai_compat_provider_models(detected, eff_base, eff_key, verify_live=verify_live)

    # OpenRouter free catalog
    models = fetch_detailed_free_models(api_key=clean_key, force_refresh=force_refresh)
    verified_count = 0
    or_models: List[Dict[str, Any]] = []
    for item in models:
        mid = str(item.get("id") or "")
        if not mid or is_model_dead(mid):
            continue
        copy_item = dict(item)
        copy_item["provider"] = "openrouter"
        copy_item.setdefault("verified", False)
        or_models.append(copy_item)

    if verify_live and clean_key.startswith("sk-or-") and "test" not in clean_key.lower() and or_models:
        probe_candidates = [m for m in or_models if m["id"] != "openrouter/free"][:5]
        probes = _probe_models_concurrently(
            OPENROUTER_API_BASE,
            clean_key,
            probe_candidates,
            max_probes=5,
            extra_headers={
                "HTTP-Referer": "https://github.com/sajjadyarmahdi14-dev/open-jarvis",
                "X-Title": "Open Jarvis",
            },
        )
        filtered: List[Dict[str, Any]] = []
        for entry in or_models:
            pr = probes.get(entry["id"])
            if pr is None:
                filtered.append(entry)
            elif pr.get("state") == "verified":
                entry["verified"] = True
                verified_count += 1
                filtered.append(entry)
            elif pr.get("code") == 404:
                mark_model_dead(entry["id"], pr.get("error") or "probe 404")
            elif pr.get("code") == 429:
                # Keep transiently rate-limited OpenRouter free models visible cleanly
                entry["rate_limited"] = True
                filtered.append(entry)
            else:
                filtered.append(entry)
        if filtered:
            filtered.sort(key=lambda m: (0 if m.get("verified") else (1 if m.get("id") != "openrouter/free" else 2)))
            or_models = filtered

    return {
        "status": "success",
        "provider": "openrouter",
        "provider_label": provider_display_label("openrouter"),
        "verified": verified_count > 0,
        "verified_count": verified_count,
        "models": or_models,
        "error": None,
        "status_code": 200,
    }


def _normalize_openrouter_slug(model: Optional[str]) -> str:
    """Normalize user model strings without breaking 'openrouter/free' or full slugs."""
    m = (model or "").strip()
    if not m:
        return ""
    if m.lower() == "free" or m.lower() == "openrouter/free":
        return "openrouter/free"
    if m.startswith("openrouter/") and m.count("/") >= 2:
        return m.removeprefix("openrouter/")
    return m


def resolve_openrouter_model_name(
    requested_model: str,
    catalog_ids: Optional[Sequence[str]] = None,
    all_catalog_ids: Optional[Sequence[str]] = None,
) -> List[str]:
    """Resolve exact, missing-:free, or short partial model names against live OpenRouter catalog."""
    clean = _normalize_openrouter_slug(requested_model)
    if not clean:
        return []
    if clean in ("openrouter/free", "openrouter/auto"):
        return [clean]

    free_pool = [c for c in (catalog_ids if catalog_ids is not None else _OPENROUTER_LIVE_FREE_MODELS) if c]
    full_pool = [c for c in (all_catalog_ids if all_catalog_ids is not None else _OPENROUTER_FULL_CATALOG_IDS) if c]
    combined = list(dict.fromkeys(free_pool + full_pool))

    resolved: List[str] = []
    q_low = clean.lower()

    def _add(cand: str) -> None:
        if cand and cand not in resolved:
            resolved.append(cand)

    # Full slug (vendor/model...)
    if "/" in clean:
        exact_free = next((c for c in free_pool if c.lower() == f"{q_low}:free"), None)
        exact_in_free = next((c for c in free_pool if c.lower() == q_low), None)
        exact_in_full = next((c for c in full_pool if c.lower() == q_low), None)

        if exact_in_free:
            _add(exact_in_free)
        elif exact_in_full:
            _add(exact_in_full)
            if exact_free:
                _add(exact_free)
        else:
            # Prefer exact slug first if not in catalog, or matched :free variant immediately next
            _add(clean)
            if exact_free:
                _add(exact_free)
            else:
                # Partial vendor/model prefix or substring match in live catalog (preferring :free)
                partial_matches = [
                    c for c in combined
                    if c != "openrouter/free"
                    and (
                        c.lower().startswith(q_low)
                        or q_low in c.lower().removesuffix(":free")
                    )
                ]
                partial_matches.sort(key=lambda c: (0 if c.endswith(":free") else 1, len(c), c.lower()))
                for pm in partial_matches[:3]:
                    _add(pm)
        return resolved

    # Short / partial name without vendor slash (e.g. "flint", "gemma-4", "ernie")
    short_matches: List[Tuple[int, int, str]] = []
    for c in combined:
        if c in ("openrouter/free", "openrouter/auto"):
            continue
        cl = c.lower()
        tail = cl.split("/", 1)[-1]
        tail_base = tail.removesuffix(":free")
        is_free_tier = 0 if c.endswith(":free") or c in free_pool else 1
        if tail_base == q_low or tail == q_low:
            short_matches.append((is_free_tier, 0, c))
        elif tail_base.startswith(q_low):
            short_matches.append((is_free_tier, 1, c))
        elif q_low in tail_base:
            short_matches.append((is_free_tier, 2, c))
        elif q_low in cl:
            short_matches.append((is_free_tier, 3, c))

    short_matches.sort(key=lambda t: (t[0], t[1], len(t[2]), t[2].lower()))
    for _, _, matched_id in short_matches[:3]:
        _add(matched_id)

    if not resolved:
        _add(clean)
    return resolved


def _select_candidate_models(
    base_url: str,
    api_key: Optional[str],
    model: str,
    *,
    voice_fast: bool = False,
    is_async: bool = False,
    respect_selected_first: bool = True,
) -> List[str]:
    """Select healthy live candidate models, honoring user's selection first and skipping dead 404 slugs."""
    _prune_expired_caches()
    is_openrouter = "openrouter" in (base_url or "").lower()
    norm_model = _normalize_openrouter_slug(model) if is_openrouter else (model or "").strip()

    if not is_openrouter:
        return [norm_model] if norm_model else list(LOCAL_FREE_FALLBACK_POOL)

    if not is_async:
        live_free = fetch_live_free_models(api_key=api_key)
    elif _OPENROUTER_LIVE_MODELS_FETCHED and _OPENROUTER_LIVE_FREE_MODELS:
        live_free = list(_OPENROUTER_LIVE_FREE_MODELS)
    else:
        live_free = list(LOCAL_FREE_FALLBACK_POOL)

    user_candidates = resolve_openrouter_model_name(
        norm_model,
        catalog_ids=live_free,
        all_catalog_ids=_OPENROUTER_FULL_CATALOG_IDS,
    ) if norm_model else []

    ordered: List[str] = []

    def _push(cand: str) -> None:
        if cand and cand not in ordered:
            ordered.append(cand)

    # Always honor user's explicitly selected/resolved model FIRST (unless caller explicitly prefers fast-first)
    if respect_selected_first or not voice_fast:
        for uc in user_candidates:
            _push(uc)
    else:
        for uc in user_candidates:
            if not _is_heavy_reasoning_model(uc):
                _push(uc)

    # Append live discovered free models (already ranked: fast general instruct + openrouter/free near top)
    for lm in live_free:
        _push(lm)

    if voice_fast and not respect_selected_first:
        for uc in user_candidates:
            _push(uc)

    # Skip confirmed HTTP 404 dead models immediately; also skip 429-cooled-down models when healthy ones exist
    non_dead = [m for m in ordered if not is_model_dead(m)]
    if not non_dead:
        non_dead = ["openrouter/free"]

    healthy = [m for m in non_dead if not is_model_cooled_down(m)]
    if healthy:
        final_pool = healthy
    else:
        # When every live candidate is in 2-min 429 cooldown, keep non_dead sorted by earliest expiry
        # so multi-candidate failover/recovery remains intact.
        final_pool = sorted(non_dead, key=lambda m: rate_limit_cooldown_cache.get(m, 0.0))

    limit = 6 if voice_fast else 8
    return final_pool[:limit]


def generate_openai_compat_rest(
    client: httpx.Client,
    base_url: str,
    api_key: Optional[str],
    model: str,
    messages: Sequence[Message],
    temperature: float = 0.7,
    max_tokens: int = 2500,
    extra_headers: Optional[Dict[str, str]] = None,
    **kwargs: Any,
) -> Dict[str, Any]:
    """Synchronous OpenAI-compatible completion with live free-model failover and 404 blacklisting."""
    headers = {"Content-Type": "application/json"}
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"
    if extra_headers:
        headers.update(extra_headers)

    voice_fast = bool(kwargs.pop("voice_fast", False))
    respect_selected_first = bool(kwargs.pop("respect_selected_first", True))
    user_prompt = kwargs.pop("user_prompt", None)
    raise_on_error = bool(kwargs.pop("raise_on_error", False))
    per_model_timeout = float(kwargs.pop("per_model_timeout", 8.0))
    overall_deadline_s = max(2.0, float(kwargs.pop("overall_deadline_s", 18.0)))

    prov, eff_base_url, eff_model = resolve_provider_chat_target(api_key, base_url, model)
    is_openrouter = (prov == "openrouter") and ("openrouter" in eff_base_url.lower())

    raw_tools = kwargs.pop("tools", None)
    payload: Dict[str, Any] = {
        "model": eff_model,
        "messages": messages_to_dicts(messages),
        "temperature": temperature,
        "max_tokens": max_tokens,
        "stream": False,
        **kwargs,
    }
    if raw_tools:
        norm_tools = normalize_openai_tools(raw_tools)
        if norm_tools:
            payload["tools"] = norm_tools
            if "tool_choice" not in payload:
                payload["tool_choice"] = "auto"
    elif "tools" in payload:
        payload["tools"] = normalize_openai_tools(payload["tools"])
        if "tool_choice" not in payload:
            payload["tool_choice"] = "auto"

    url = f"{eff_base_url.rstrip('/')}/chat/completions"
    t0 = time.monotonic()
    overall_deadline = t0 + overall_deadline_s

    models_to_try = _select_candidate_models(
        eff_base_url,
        api_key,
        eff_model,
        voice_fast=voice_fast,
        is_async=False,
        respect_selected_first=respect_selected_first,
    )
    initial_model = models_to_try[0]

    data = None
    selected_model = initial_model
    saw_quota = False
    last_http_exc: Optional[httpx.HTTPStatusError] = None
    is_real_httpx = isinstance(client, httpx.Client)

    for idx, candidate in enumerate(models_to_try):
        remaining_budget = overall_deadline - time.monotonic()
        if remaining_budget <= 0.4:
            logger.warning("Generate hit %.1fs overall deadline before trying %s", overall_deadline_s, candidate)
            break
        attempt_timeout = min(per_model_timeout, remaining_budget)
        has_next = idx < (len(models_to_try) - 1)

        cand_payload = dict(payload)
        cand_payload["model"] = candidate
        if is_openrouter and _should_send_openrouter_reasoning(candidate):
            if "reasoning" not in cand_payload:
                cand_payload["reasoning"] = {"effort": "none" if voice_fast else "low", "exclude": True}
        elif prov == "google_ai_studio" and voice_fast:
            cand_payload.pop("reasoning", None)
            if "reasoning_effort" not in cand_payload:
                cand_payload["reasoning_effort"] = "none"
        else:
            cand_payload.pop("reasoning", None)

        def _post_with_kwargs(req_payload: Dict[str, Any]) -> Any:
            pk: Dict[str, Any] = {"json": req_payload, "headers": headers}
            if is_real_httpx:
                pk["timeout"] = attempt_timeout
            return client.post(url, **pk)

        try:
            resp = _post_with_kwargs(cand_payload)
            resp_text = _safe_resp_text(resp)
            status_code = int(getattr(resp, "status_code", 200) or 200)
            if is_quota_status_or_text(status_code, resp_text):
                saw_quota = True

            # HTTP 404 or dead-model message: blacklist 60m & rotate immediately (NEVER retry same dead slug!)
            if _is_dead_model_error(status_code, resp_text):
                _log_upstream_failure("generate-dead-404", candidate, status_code, resp_text)
                mark_model_dead(candidate, resp_text)
                last_http_exc = httpx.HTTPStatusError(f"HTTP {status_code}", request=httpx.Request("POST", url), response=resp)
                if has_next:
                    continue
                break

            # HTTP 429 rate-limited: cool down 2m & immediately rotate
            if status_code == 429:
                _log_upstream_failure("generate-rate-limit-429", candidate, status_code, resp_text)
                cooldown_rate_limited_model(candidate)
                last_http_exc = httpx.HTTPStatusError(f"HTTP {status_code}", request=httpx.Request("POST", url), response=resp)
                if has_next:
                    continue
                break

            # Auth / payment / server / timeout errors: rotate cleanly without redundant same-model retry
            if status_code in (401, 402, 403, 408, 500, 502, 503, 504):
                _log_upstream_failure("generate", candidate, status_code, resp_text)
                last_http_exc = httpx.HTTPStatusError(f"HTTP {status_code}", request=httpx.Request("POST", url), response=resp)
                if has_next:
                    continue
                break

            # Parameter compatibility issue (HTTP 400/422, not dead slug): retry same model once with minimal clean payload
            if status_code in (400, 422):
                _log_upstream_failure("generate", candidate, status_code, resp_text)
                minimal_payload = _build_minimal_clean_payload(candidate, payload["messages"], max_tokens=max_tokens)
                resp = _post_with_kwargs(minimal_payload)
                resp_text = _safe_resp_text(resp)
                status_code = int(getattr(resp, "status_code", 200) or 200)
                if is_quota_status_or_text(status_code, resp_text):
                    saw_quota = True
                if _is_dead_model_error(status_code, resp_text):
                    _log_upstream_failure("generate-minimal-dead", candidate, status_code, resp_text)
                    mark_model_dead(candidate, resp_text)
                    if has_next:
                        continue
                    break
                if status_code == 429:
                    _log_upstream_failure("generate-minimal-429", candidate, status_code, resp_text)
                    cooldown_rate_limited_model(candidate)
                    if has_next:
                        continue
                    break
                if not (200 <= status_code < 300):
                    _log_upstream_failure("generate-minimal-retry", candidate, status_code, resp_text)
                    if has_next:
                        continue
                    break

            resp.raise_for_status()
            cand_data = resp.json()
            if not isinstance(cand_data, dict):
                if has_next:
                    continue
                cand_data = {}

            if "error" in cand_data and cand_data["error"]:
                body_code, err_text = _extract_error_code_and_message(cand_data)
                _log_upstream_failure("generate-body", candidate, body_code or status_code, err_text)
                if is_quota_status_or_text(body_code or status_code, err_text):
                    saw_quota = True
                if _is_dead_model_error(body_code, err_text):
                    mark_model_dead(candidate, err_text)
                elif body_code == 429:
                    cooldown_rate_limited_model(candidate)
                if has_next:
                    continue
                break

            cand_content = safe_extract_message_content(cand_data).strip()
            cand_tool_calls = safe_extract_tool_calls(cand_data)
            if not cand_content and not cand_tool_calls and has_next:
                logger.warning("Model %s returned blank content and no tool calls, rotating...", candidate)
                continue

            data = cand_data
            selected_model = candidate
            break
        except httpx.HTTPStatusError as exc:
            err_msg = _safe_resp_text(exc.response)
            code = exc.response.status_code
            _log_upstream_failure("generate-exc", candidate, code, err_msg)
            if is_quota_status_or_text(code, err_msg):
                saw_quota = True
            if _is_dead_model_error(code, err_msg):
                mark_model_dead(candidate, err_msg)
                if has_next:
                    continue
                break
            if code == 429:
                cooldown_rate_limited_model(candidate)
                if has_next:
                    continue
                break
            if code in (400, 422):
                try:
                    minimal_payload = _build_minimal_clean_payload(candidate, payload["messages"], max_tokens=max_tokens)
                    retry_resp = _post_with_kwargs(minimal_payload)
                    retry_text = _safe_resp_text(retry_resp)
                    retry_code = int(getattr(retry_resp, "status_code", 200) or 200)
                    if is_quota_status_or_text(retry_code, retry_text):
                        saw_quota = True
                    if _is_dead_model_error(retry_code, retry_text):
                        mark_model_dead(candidate, retry_text)
                        if has_next:
                            continue
                        break
                    retry_resp.raise_for_status()
                    retry_data = retry_resp.json()
                    if isinstance(retry_data, dict) and (
                        safe_extract_message_content(retry_data).strip() or safe_extract_tool_calls(retry_data)
                    ):
                        data = retry_data
                        selected_model = candidate
                        break
                except Exception as retry_exc:
                    _log_upstream_failure("generate-exc-minimal-retry", candidate, getattr(getattr(retry_exc, "response", None), "status_code", None), str(retry_exc))
            if code in (400, 401, 402, 403, 408, 422, 500, 502, 503, 504) and has_next:
                continue
            if looks_like_context_length_error(err_msg):
                raise EngineContextLengthError(f"Context length overflow: {err_msg}") from exc
            if not has_next and not saw_quota:
                raise EngineConnectionError(f"All models failed. Last error HTTP {code}: {err_msg}") from exc
        except (httpx.ConnectError, httpx.TimeoutException) as exc:
            _log_upstream_failure("generate-net", candidate, None, str(exc))
            if has_next:
                continue
            if not saw_quota:
                raise EngineConnectionError(f"Connection failed to {url}") from exc

    is_fa = detect_user_prompt_is_persian(messages, user_prompt=user_prompt)

    if data is None:
        if raise_on_error and last_http_exc is not None:
            raise last_http_exc
        if saw_quota:
            quota_reply = QUOTA_EXHAUSTED_REPLY_FA if is_fa else QUOTA_EXHAUSTED_REPLY_EN
            return {
                "content": quota_reply,
                "usage": {},
                "model": selected_model,
                "finish_reason": "quota_exhausted",
                "cost_usd": 0.0,
                "ttft": time.monotonic() - t0,
            }
        fallback_reply = (
            "ارتباط با سرور مدل هوش مصنوعی در حال حاضر مقدور نیست قربان؛ اما تمام امکانات آفلاین گوشی در دسترس است."
            if is_fa else
            "Unable to reach the AI model server, sir. All offline device controls remain fully operational."
        )
        return {
            "content": fallback_reply,
            "usage": {},
            "model": selected_model,
            "finish_reason": "error",
            "cost_usd": 0.0,
            "ttft": time.monotonic() - t0,
        }

    elapsed = time.monotonic() - t0
    choices = safe_get_list(data, "choices")
    if not choices:
        if saw_quota:
            quota_reply = QUOTA_EXHAUSTED_REPLY_FA if is_fa else QUOTA_EXHAUSTED_REPLY_EN
            return {
                "content": quota_reply,
                "usage": safe_get_dict(data, "usage"),
                "model": data.get("model", selected_model),
                "finish_reason": "quota_exhausted",
                "cost_usd": 0.0,
                "ttft": elapsed,
            }
        return {
            "content": "",
            "usage": safe_get_dict(data, "usage"),
            "model": data.get("model", selected_model),
            "finish_reason": "error",
            "cost_usd": 0.0,
            "ttft": elapsed,
        }

    first_choice = choices[0] if (choices and isinstance(choices[0], dict)) else {}
    usage = safe_get_dict(data, "usage")
    prompt_tokens = usage.get("prompt_tokens") or estimate_prompt_tokens(messages)
    completion_tokens = usage.get("completion_tokens", 0) or 0

    content = safe_extract_message_content(data)
    tool_calls = safe_extract_tool_calls(data)

    result: Dict[str, Any] = {
        "content": content,
        "usage": {
            "prompt_tokens": prompt_tokens,
            "completion_tokens": completion_tokens,
            "total_tokens": prompt_tokens + completion_tokens,
        },
        "model": data.get("model", selected_model),
        "finish_reason": str(first_choice.get("finish_reason") or "stop"),
        "cost_usd": 0.0,
        "ttft": elapsed,
    }

    if tool_calls:
        result["tool_calls"] = tool_calls
    return result


async def stream_full_openai_compat_rest(
    async_client: httpx.AsyncClient,
    base_url: str,
    api_key: Optional[str],
    model: str,
    messages: Sequence[Message],
    temperature: float = 0.7,
    max_tokens: int = 2500,
    extra_headers: Optional[Dict[str, str]] = None,
    **kwargs: Any,
) -> AsyncIterator[StreamChunk]:
    """Async SSE streaming for OpenAI-compatible endpoint with live free-model failover and 404 blacklisting."""
    headers = {"Content-Type": "application/json"}
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"
    if extra_headers:
        headers.update(extra_headers)

    voice_fast = bool(kwargs.pop("voice_fast", False))
    respect_selected_first = bool(kwargs.pop("respect_selected_first", True))
    user_prompt = kwargs.pop("user_prompt", None)
    first_token_timeout_s = max(1.0, float(kwargs.pop("first_token_timeout_s", 8.0)))
    overall_deadline_s = max(2.0, float(kwargs.pop("overall_deadline_s", 18.0)))

    prov, eff_base_url, eff_model = resolve_provider_chat_target(api_key, base_url, model)
    is_openrouter = (prov == "openrouter") and ("openrouter" in eff_base_url.lower())

    raw_tools = kwargs.pop("tools", None)
    payload: Dict[str, Any] = {
        "model": eff_model,
        "messages": messages_to_dicts(messages),
        "temperature": temperature,
        "max_tokens": max_tokens,
        "stream": True,
        **kwargs,
    }
    if raw_tools:
        norm_tools = normalize_openai_tools(raw_tools)
        if norm_tools:
            payload["tools"] = norm_tools
            if "tool_choice" not in payload:
                payload["tool_choice"] = "auto"
    elif "tools" in payload:
        payload["tools"] = normalize_openai_tools(payload["tools"])
        if "tool_choice" not in payload:
            payload["tool_choice"] = "auto"

    url = f"{eff_base_url.rstrip('/')}/chat/completions"
    accumulated_tool_calls: Dict[int, Dict[str, Any]] = {}

    if is_openrouter:
        try:
            await afetch_live_free_models(api_key=api_key)
        except Exception:
            pass

    models_to_try = _select_candidate_models(
        eff_base_url,
        api_key,
        eff_model,
        voice_fast=voice_fast,
        is_async=True,
        respect_selected_first=respect_selected_first,
    )

    t_start = time.monotonic()
    overall_deadline = t_start + overall_deadline_s
    stream_started = False
    saw_quota = False
    inline_stream_error: Optional[str] = None
    inline_stream_error_code: Optional[int] = None
    reasoning_delta_buf: List[str] = []

    async def _try_non_streaming_fallback(
        cand_model: str,
        ns_timeout: float,
    ) -> Optional[List[StreamChunk]]:
        nonlocal saw_quota
        post_fn = getattr(async_client, "post", None)
        if not callable(post_fn):
            return None
        minimal_payload = _build_minimal_clean_payload(cand_model, payload["messages"], max_tokens=max_tokens)
        try:
            try:
                ns_resp = await post_fn(
                    url,
                    json=minimal_payload,
                    headers=headers,
                    timeout=ns_timeout,
                )
            except TypeError:
                ns_resp = await post_fn(url, json=minimal_payload, headers=headers)
            ns_text = _safe_resp_text(ns_resp)
            ns_status = int(getattr(ns_resp, "status_code", 200) or 200)
            if is_quota_status_or_text(ns_status, ns_text):
                saw_quota = True
            if _is_dead_model_error(ns_status, ns_text):
                _log_upstream_failure("stream-nonstream-dead-404", cand_model, ns_status, ns_text)
                mark_model_dead(cand_model, ns_text)
                return None
            if ns_status == 429:
                _log_upstream_failure("stream-nonstream-429", cand_model, ns_status, ns_text)
                cooldown_rate_limited_model(cand_model)
                return None
            if not getattr(ns_resp, "is_success", 200 <= ns_status < 300):
                _log_upstream_failure("stream-nonstream-fallback", cand_model, ns_status, ns_text)
                return None
            ns_data = ns_resp.json()
            if not isinstance(ns_data, dict):
                return None
            if "error" in ns_data and ns_data["error"]:
                body_code, err_body = _extract_error_code_and_message(ns_data)
                _log_upstream_failure("stream-nonstream-body", cand_model, body_code or ns_status, err_body)
                if is_quota_status_or_text(body_code or ns_status, err_body):
                    saw_quota = True
                if _is_dead_model_error(body_code, err_body):
                    mark_model_dead(cand_model, err_body)
                elif body_code == 429:
                    cooldown_rate_limited_model(cand_model)
                return None
            ns_content = safe_extract_message_content(ns_data).strip()
            ns_tools = safe_extract_tool_calls(ns_data)
            if not ns_content and not ns_tools:
                _log_upstream_failure("stream-nonstream-empty", cand_model, ns_status, ns_text)
                return None
            out_chunks: List[StreamChunk] = []
            if ns_content:
                out_chunks.append(StreamChunk(content=ns_content))
            if ns_tools:
                out_chunks.append(
                    StreamChunk(
                        tool_calls=[
                            {
                                "index": idx,
                                "id": tc.get("id", ""),
                                "type": "function",
                                "function": {
                                    "name": tc.get("name", ""),
                                    "arguments": tc.get("arguments", "{}"),
                                },
                            }
                            for idx, tc in enumerate(ns_tools)
                        ]
                    )
                )
            choices = safe_get_list(ns_data, "choices")
            first_ch = choices[0] if choices and isinstance(choices[0], dict) else {}
            out_chunks.append(StreamChunk(finish_reason=str(first_ch.get("finish_reason") or "stop")))
            return out_chunks
        except Exception as ns_exc:
            _log_upstream_failure("stream-nonstream-exc", cand_model, None, str(ns_exc))
            return None

    def _parse_stream_line(line: str) -> Optional[Tuple[List[StreamChunk], Optional[str]]]:
        nonlocal inline_stream_error, inline_stream_error_code, saw_quota
        if not line.startswith("data:"):
            return None
        data_str = line[len("data:") :].strip()
        if not data_str:
            return None
        if data_str == "[DONE]":
            return ([], "DONE")
        try:
            chunk = json.loads(data_str)
        except json.JSONDecodeError:
            return None
        if not isinstance(chunk, dict):
            return None
        if "error" in chunk and chunk["error"]:
            err_code, err_msg = _extract_error_code_and_message(chunk)
            inline_stream_error = err_msg or str(chunk["error"])
            inline_stream_error_code = err_code
            if is_quota_status_or_text(err_code, inline_stream_error):
                saw_quota = True
            return ([], "DONE")
        choices = safe_get_list(chunk, "choices")
        if not choices:
            return None
        choice = choices[0] if isinstance(choices[0], dict) else {}
        delta = safe_get_dict(choice, "delta")
        finish = choice.get("finish_reason")

        chunks_out: List[StreamChunk] = []
        if delta.get("thought") is True:
            content = None
        else:
            content = delta.get("content")
        if isinstance(content, list):
            parts_text = []
            for part in content:
                if not isinstance(part, dict) or part.get("thought") is True:
                    continue
                if str(part.get("type") or "").lower() in ("thinking", "thought", "reasoning"):
                    continue
                ptxt = part.get("text")
                if ptxt:
                    parts_text.append(str(ptxt))
            joined_parts = "".join(parts_text)
            if joined_parts:
                chunks_out.append(StreamChunk(content=joined_parts))
        elif content is not None and str(content):
            chunks_out.append(StreamChunk(content=str(content)))
        # Ignore delta.reasoning_content / delta.reasoning completely — NEVER stream internal reasoning!

        delta_tc = safe_get_list(delta, "tool_calls")
        if delta_tc:
            calls_to_yield = []
            for tc in delta_tc:
                if not isinstance(tc, dict):
                    continue
                idx = tc.get("index", 0)
                fn_dict = safe_get_dict(tc, "function")
                if idx not in accumulated_tool_calls:
                    accumulated_tool_calls[idx] = {
                        "index": idx,
                        "id": str(tc.get("id") or ""),
                        "type": "function",
                        "function": {
                            "name": str(fn_dict.get("name") or ""),
                            "arguments": str(fn_dict.get("arguments") or ""),
                        },
                    }
                else:
                    curr = accumulated_tool_calls[idx]
                    if tc.get("id"):
                        curr["id"] = str(tc["id"])
                    if fn_dict.get("name"):
                        curr["function"]["name"] = str(fn_dict["name"])
                    if fn_dict.get("arguments"):
                        curr["function"]["arguments"] += str(fn_dict["arguments"])
                calls_to_yield.append(accumulated_tool_calls[idx])
            chunks_out.append(StreamChunk(tool_calls=calls_to_yield))

        if finish:
            chunks_out.append(StreamChunk(finish_reason=str(finish)))
        return (chunks_out, None)  # type: ignore[return-value]

    for idx, candidate in enumerate(models_to_try):
        remaining_total = overall_deadline - time.monotonic()
        if remaining_total <= 0.4:
            logger.warning("Stream hit %.1fs overall deadline before trying %s", overall_deadline_s, candidate)
            break
        has_next = idx < (len(models_to_try) - 1)

        cand_payload = dict(payload)
        cand_payload["model"] = candidate
        if is_openrouter and _should_send_openrouter_reasoning(candidate):
            if "reasoning" not in cand_payload:
                cand_payload["reasoning"] = {"effort": "none" if voice_fast else "low", "exclude": True}
        elif prov == "google_ai_studio" and voice_fast:
            cand_payload.pop("reasoning", None)
            if "reasoning_effort" not in cand_payload:
                cand_payload["reasoning_effort"] = "none"
        else:
            cand_payload.pop("reasoning", None)

        inline_stream_error = None
        inline_stream_error_code = None
        should_try_nonstream = False
        reasoning_delta_buf.clear()
        attempt_first_tok = min(first_token_timeout_s, remaining_total)
        ns_fallback_timeout = min(first_token_timeout_s, max(1.0, overall_deadline - time.monotonic()))

        try:
            async with async_client.stream(
                "POST", url, json=cand_payload, headers=headers, timeout=attempt_first_tok
            ) as resp:
                if is_quota_status_or_text(resp.status_code):
                    saw_quota = True

                if not resp.is_success:
                    await resp.aread()
                    err_text = _safe_resp_text(resp)
                    status_code = int(getattr(resp, "status_code", 500) or 500)
                    if is_quota_status_or_text(status_code, err_text):
                        saw_quota = True
                    if looks_like_context_length_error(err_text):
                        _log_upstream_failure("stream", candidate, status_code, err_text)
                        raise EngineContextLengthError(f"Context length overflow: {err_text}")

                    # HTTP 404 or unavailable-model message: NEVER retry non-stream on same dead slug!
                    if _is_dead_model_error(status_code, err_text):
                        _log_upstream_failure("stream-dead-404", candidate, status_code, err_text)
                        mark_model_dead(candidate, err_text)
                        if has_next:
                            continue
                        break

                    # HTTP 429 rate-limited: cool down 2m and rotate immediately
                    if status_code == 429:
                        _log_upstream_failure("stream-rate-limit-429", candidate, status_code, err_text)
                        cooldown_rate_limited_model(candidate)
                        if has_next:
                            continue
                        break

                    # Only retry same candidate non-streaming for 400/422 compatibility rejections
                    if status_code in (400, 422):
                        _log_upstream_failure("stream", candidate, status_code, err_text)
                        rem_ns = min(first_token_timeout_s, max(1.0, overall_deadline - time.monotonic()))
                        ns_chunks = await _try_non_streaming_fallback(candidate, rem_ns)
                        if ns_chunks:
                            for sc in ns_chunks:
                                if sc.content or sc.tool_calls:
                                    stream_started = True
                                yield sc
                            if stream_started:
                                return
                    else:
                        # 401/402/403/5xx: log cleanly and rotate without wasted non-stream retry
                        _log_upstream_failure("stream", candidate, status_code, err_text)

                    if has_next:
                        continue
                    break

                # Enforce strict pre-first-token deadline across OpenRouter keepalive comments
                deadline = min(overall_deadline, time.monotonic() + attempt_first_tok)
                lines_iter = resp.aiter_lines().__aiter__()
                got_first_payload = False
                done_eof = False
                while not got_first_payload:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0.0:
                        raise asyncio.TimeoutError("First-token deadline exceeded")
                    try:
                        line = await asyncio.wait_for(lines_iter.__anext__(), timeout=remaining)
                    except StopAsyncIteration:
                        done_eof = True
                        break
                    parsed = _parse_stream_line(line)
                    if not parsed:
                        continue
                    items, flag = parsed
                    if flag == "DONE":
                        done_eof = True
                        break
                    if items:
                        for sc in items:  # type: ignore[union-attr]
                            if sc.content or sc.tool_calls:
                                got_first_payload = True
                                stream_started = True
                            yield sc

                if got_first_payload and not done_eof:
                    async for line in lines_iter:
                        parsed = _parse_stream_line(line)
                        if not parsed:
                            continue
                        items, flag = parsed
                        if flag == "DONE":
                            break
                        if items:
                            for sc in items:  # type: ignore[union-attr]
                                yield sc

            if stream_started:
                return
            if _is_dead_model_error(inline_stream_error_code, inline_stream_error or ""):
                _log_upstream_failure("stream-inline-dead-404", candidate, inline_stream_error_code or 404, inline_stream_error or "")
                mark_model_dead(candidate, inline_stream_error or "")
            elif inline_stream_error_code == 429 or is_quota_status_or_text(inline_stream_error_code, inline_stream_error or ""):
                _log_upstream_failure("stream-inline-429", candidate, inline_stream_error_code or 429, inline_stream_error or "")
                if inline_stream_error_code == 429:
                    cooldown_rate_limited_model(candidate)
            elif inline_stream_error_code in (401, 402):
                _log_upstream_failure("stream-inline-auth", candidate, inline_stream_error_code, inline_stream_error or "")
            else:
                _log_upstream_failure(
                    "stream-empty",
                    candidate,
                    inline_stream_error_code or 200,
                    inline_stream_error or "SSE stream ended without tokens",
                )
                should_try_nonstream = True
        except (asyncio.TimeoutError, httpx.ConnectError, httpx.TimeoutException, httpx.HTTPError) as exc:
            _log_upstream_failure("stream-exc", candidate, None, str(exc))
            is_timeout = isinstance(exc, (asyncio.TimeoutError, httpx.TimeoutException))
            if not stream_started and not is_timeout and not saw_quota:
                should_try_nonstream = True
                ns_fallback_timeout = min(first_token_timeout_s, max(1.0, overall_deadline - time.monotonic()))

        if not stream_started and should_try_nonstream and not saw_quota and (overall_deadline - time.monotonic()) > 0.5:
            ns_chunks = await _try_non_streaming_fallback(candidate, ns_fallback_timeout)
            if ns_chunks:
                for sc in ns_chunks:
                    if sc.content or sc.tool_calls:
                        stream_started = True
                    yield sc
                if stream_started:
                    return

        if has_next:
            logger.warning("Stream rotating away from model=%s to next candidate...", candidate)

    if not stream_started:
        is_fa = detect_user_prompt_is_persian(messages, user_prompt=user_prompt)
        if saw_quota:
            quota_reply = QUOTA_EXHAUSTED_REPLY_FA if is_fa else QUOTA_EXHAUSTED_REPLY_EN
            yield StreamChunk(content=quota_reply, finish_reason="quota_exhausted")
            return
        fallback_reply = (
            "ارتباط با سرور مدل هوش مصنوعی در حال حاضر مقدور نیست قربان؛ اما تمام امکانات آفلاین گوشی در دسترس است."
            if is_fa else
            "Unable to reach the AI model server, sir. All offline device controls remain fully operational."
        )
        yield StreamChunk(content=fallback_reply, finish_reason="error")
        return


VISION_MODEL_FALLBACK_POOL: List[str] = ["openrouter/free"]


async def _select_live_vision_candidates(
    active_model: Optional[str] = None,
    api_key: Optional[str] = None,
) -> List[str]:
    """Select live free multimodal vision models dynamically + openrouter/free fallback."""
    _prune_expired_caches()
    try:
        await afetch_live_free_models(api_key=api_key)
    except Exception:
        pass

    models_to_try: List[str] = []
    if active_model:
        norm = _normalize_openrouter_slug(active_model)
        m_lower = norm.lower()
        if any(k in m_lower for k in ("vision", "-vl", "gemma-3", "gemma-4", "gemini", "gpt-4o", "omni")):
            if not is_model_dead(norm):
                models_to_try.append(norm)

    for item in _OPENROUTER_LIVE_MODELS_DETAILED:
        mid = str(item.get("id") or "")
        if not mid or mid == "openrouter/free":
            continue
        if item.get("is_vision") and mid not in models_to_try and not is_model_dead(mid):
            models_to_try.append(mid)

    if "openrouter/free" not in models_to_try:
        models_to_try.append("openrouter/free")
    return models_to_try


async def analyze_vision_multimodal(
    image_base64: str,
    prompt: str = "Describe what you see in detail and answer any visible questions.",
    api_key: Optional[str] = None,
    active_model: Optional[str] = None,
    gemini_key: Optional[str] = None,
) -> str:
    """Analyze an image using live discovered multimodal models with auto-fallback."""
    clean_b64 = image_base64.strip()
    if clean_b64.startswith("data:image"):
        clean_b64 = clean_b64.split(",", 1)[-1].strip()

    models_to_try = await _select_live_vision_candidates(active_model=active_model, api_key=api_key)

    headers = {
        "Content-Type": "application/json",
        "HTTP-Referer": "https://github.com/sajjadyarmahdi14-dev/open-jarvis",
        "X-Title": "Open Jarvis Vision",
    }
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"

    async with httpx.AsyncClient(timeout=45.0) as client:
        for candidate in models_to_try:
            actual_model = _normalize_openrouter_slug(candidate)
            if "gemini" in candidate.lower() and gemini_key:
                try:
                    url = f"{GEMINI_API_BASE}/{actual_model}:generateContent?key={gemini_key}"
                    payload = {
                        "contents": [
                            {
                                "parts": [
                                    {"text": prompt},
                                    {
                                        "inline_data": {
                                            "mime_type": "image/jpeg",
                                            "data": clean_b64,
                                        }
                                    }
                                ]
                            }
                        ]
                    }
                    resp = await client.post(url, json=payload, headers={"Content-Type": "application/json"})
                    if resp.status_code == 200:
                        data = resp.json()
                        cands = data.get("candidates", [])
                        if cands:
                            parts = cands[0].get("content", {}).get("parts", [])
                            text = "".join(p.get("text", "") for p in parts).strip()
                            if text:
                                return text
                except Exception as ex:
                    logger.warning("Gemini vision candidate %s failed: %s", candidate, ex)

            payload = {
                "model": actual_model,
                "messages": [
                    {
                        "role": "user",
                        "content": [
                            {"type": "text", "text": prompt},
                            {
                                "type": "image_url",
                                "image_url": {
                                    "url": f"data:image/jpeg;base64,{clean_b64}"
                                }
                            }
                        ]
                    }
                ],
                "max_tokens": 1500,
                "temperature": 0.3,
            }
            try:
                resp = await client.post(
                    f"{OPENROUTER_API_BASE}/chat/completions",
                    json=payload,
                    headers=headers,
                )
                if resp.status_code == 200:
                    data = resp.json()
                    content = safe_extract_message_content(data).strip()
                    if content:
                        return content
                else:
                    if _is_dead_model_error(resp.status_code, resp.text):
                        mark_model_dead(actual_model, resp.text)
                    elif resp.status_code == 429:
                        cooldown_rate_limited_model(actual_model)
                    logger.warning("Vision model %s failed with HTTP %d: %s", actual_model, resp.status_code, resp.text[:200])
            except Exception as ex:
                logger.warning("Vision request exception for %s: %s", actual_model, ex)

    return "I was unable to analyze the image through the visual models, sir."


async def analyze_vision_live_multimodal(
    current_frame_base64: str,
    recent_frames_base64: Optional[List[str]] = None,
    prompt: str = "Analyze what is on the screen and answer clearly.",
    ui_text_context: Optional[str] = None,
    foreground_app: Optional[str] = None,
    conversation_history: Optional[List[Dict[str, str]]] = None,
    api_key: Optional[str] = None,
    active_model: Optional[str] = None,
    gemini_key: Optional[str] = None,
) -> str:
    """Analyze a live screen frame with rolling context, UI text hierarchy, and multi-turn visual history."""
    clean_current_b64 = current_frame_base64.strip()
    if clean_current_b64.startswith("data:image"):
        clean_current_b64 = clean_current_b64.split(",", 1)[-1].strip()

    models_to_try = await _select_live_vision_candidates(active_model=active_model, api_key=api_key)

    headers = {
        "Content-Type": "application/json",
        "HTTP-Referer": "https://github.com/sajjadyarmahdi14-dev/open-jarvis",
        "X-Title": "Open Jarvis Live Screen Vision",
    }
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"

    is_persian = any("\u0600" <= c <= "\u06FF" for c in prompt)

    system_instruction = (
        "You are J.A.R.V.I.S., a real-time AI assistant running natively inside the user's Android smartphone with live screen vision AND direct Accessibility UI automation tools (operate_device_ui, type_text, tap, launch_app, send_messenger, telegram_send).\n"
        f"Active Foreground App: {foreground_app or 'Unknown'}\n"
        f"Extracted Screen UI Text & Hierarchy:\n{ui_text_context or 'None extracted'}\n\n"
        "Instructions:\n"
        "1. Answer with high accuracy combining the live screen image and extracted UI text.\n"
        "2. DEVICE AUTOMATION RULE: You CAN tap buttons, type into input boxes, open apps, and send messages via Android Accessibility! NEVER claim 'I cannot type', 'I cannot send messages directly on your phone', or read manual step-by-step instructions when the user asks you to perform a UI/messaging action.\n"
        "3. When asked to perform an action on the screen/phone, emit an action marker alongside a concise confirmation (e.g. [ACTION:type_text|text=Hello|auto_send=true], [ACTION:tap|target=Send], [ACTION:send_messenger|app=telegram|contact=Name|message=Text], or [ACTION:operate_device_ui|goal=Describe exact goal]).\n"
        "4. Identify places, objects, code, quizzes, or messages clearly when asked for information.\n"
        "5. Speak concisely in 1 to 3 sentences (no numbered lists or markdown bullets) addressing the user as sir/قربان."
    )

    messages: List[Dict[str, Any]] = [
        {"role": "system", "content": system_instruction}
    ]

    if conversation_history:
        for turn in conversation_history[-4:]:
            role = turn.get("role", "user")
            content = turn.get("content", "")
            if content:
                messages.append({"role": role, "content": content})

    user_content: List[Dict[str, Any]] = [
        {"type": "text", "text": prompt}
    ]

    if recent_frames_base64:
        for prev_b64 in recent_frames_base64[-1:]:
            c_prev = prev_b64.strip()
            if c_prev.startswith("data:image"):
                c_prev = c_prev.split(",", 1)[-1].strip()
            if c_prev and c_prev != clean_current_b64:
                user_content.append({
                    "type": "image_url",
                    "image_url": {"url": f"data:image/jpeg;base64,{c_prev}"}
                })

    user_content.append({
        "type": "image_url",
        "image_url": {"url": f"data:image/jpeg;base64,{clean_current_b64}"}
    })

    messages.append({"role": "user", "content": user_content})

    async with httpx.AsyncClient(timeout=45.0) as client:
        for candidate in models_to_try:
            actual_model = _normalize_openrouter_slug(candidate)

            if "gemini" in candidate.lower() and gemini_key:
                try:
                    url = f"{GEMINI_API_BASE}/{actual_model}:generateContent?key={gemini_key}"
                    parts: List[Dict[str, Any]] = [
                        {"text": f"{system_instruction}\n\nQuestion: {prompt}"},
                        {
                            "inline_data": {
                                "mime_type": "image/jpeg",
                                "data": clean_current_b64,
                            }
                        }
                    ]
                    resp = await client.post(url, json={"contents": [{"parts": parts}]}, headers={"Content-Type": "application/json"})
                    if resp.status_code == 200:
                        data = resp.json()
                        cands = data.get("candidates", [])
                        if cands:
                            content_parts = cands[0].get("content", {}).get("parts", [])
                            text = "".join(p.get("text", "") for p in content_parts).strip()
                            if text:
                                return text
                except Exception as ex:
                    logger.debug("Gemini live vision candidate %s failed: %s", candidate, ex)

            payload = {
                "model": actual_model,
                "messages": messages,
                "max_tokens": 1500,
                "temperature": 0.25,
            }
            try:
                resp = await client.post(
                    f"{OPENROUTER_API_BASE}/chat/completions",
                    json=payload,
                    headers=headers,
                )
                if resp.status_code == 200:
                    data = resp.json()
                    content = safe_extract_message_content(data).strip()
                    if content:
                        return content
                else:
                    if _is_dead_model_error(resp.status_code, resp.text):
                        mark_model_dead(actual_model, resp.text)
                    elif resp.status_code == 429:
                        cooldown_rate_limited_model(actual_model)
                    logger.warning("Live vision model %s returned HTTP %d: %s", actual_model, resp.status_code, resp.text[:200])
            except Exception as ex:
                logger.warning("Live vision candidate %s exception: %s", actual_model, ex)

    if is_persian:
        return "قربان، متأسفانه در حال حاضر تحلیل محتوای صفحه با مدل‌های بینایی مقدور نبود."
    return "I was unable to analyze the screen content at this moment, sir."


__all__ = [
    "FREE_MODEL_FALLBACK_POOL",
    "LOCAL_FREE_FALLBACK_POOL",
    "QUOTA_EXHAUSTED_REPLY_EN",
    "QUOTA_EXHAUSTED_REPLY_FA",
    "VISION_MODEL_FALLBACK_POOL",
    "afetch_live_free_models",
    "analyze_vision_live_multimodal",
    "analyze_vision_multimodal",
    "build_gemini_contents",
    "build_gemini_payload",
    "clear_model_penalties",
    "convert_tools_to_gemini",
    "cooldown_rate_limited_model",
    "dead_models_cache",
    "detect_provider",
    "detect_user_prompt_is_persian",
    "discover_provider_models",
    "fetch_detailed_free_models",
    "fetch_live_free_models",
    "generate_gemini_rest",
    "generate_openai_compat_rest",
    "get_blacklisted_dead_models",
    "get_openrouter_free_models",
    "get_rate_limited_models",
    "is_model_cooled_down",
    "is_model_dead",
    "is_quota_status_or_text",
    "mark_model_dead",
    "normalize_model_for_provider",
    "normalize_openai_tools",
    "provider_display_label",
    "rate_limit_cooldown_cache",
    "resolve_openrouter_model_name",
    "resolve_provider_chat_target",
    "safe_extract_message_content",
    "safe_extract_tool_calls",
    "safe_get_dict",
    "safe_get_list",
    "stream_full_gemini_rest",
    "stream_full_openai_compat_rest",
]
