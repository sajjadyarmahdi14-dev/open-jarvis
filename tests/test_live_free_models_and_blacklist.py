"""Tests for live OpenRouter free-model discovery, 404 blacklisting, and fallback language detection."""

from __future__ import annotations

import asyncio
import json
import time
from unittest.mock import patch

import httpx
import pytest
from fastapi.testclient import TestClient

from openjarvis.core.env_config import save_persistent_config
from openjarvis.core.types import Message, Role
from openjarvis.engine import cloud_rest
from openjarvis.engine.cloud_rest import (
    clear_model_penalties,
    dead_models_cache,
    detect_user_prompt_is_persian,
    fetch_live_free_models,
    generate_openai_compat_rest,
    rate_limit_cooldown_cache,
    resolve_openrouter_model_name,
    stream_full_openai_compat_rest,
)
from openjarvis.web import server


@pytest.fixture
def isolated_discovery_state(tmp_path, monkeypatch):
    """Isolate catalog caches, dead/cooldown caches, and server persistent config."""
    openjarvis_dir = tmp_path / ".openjarvis"
    openjarvis_dir.mkdir(parents=True, exist_ok=True)
    monkeypatch.setattr("openjarvis.core.env_config.OPENJARVIS_DIR", openjarvis_dir)
    monkeypatch.setattr("openjarvis.core.env_config.CONFIG_JSON_PATH", openjarvis_dir / "config.json")
    monkeypatch.setattr("openjarvis.core.env_config.get_candidate_env_paths", lambda: [openjarvis_dir / ".env"])
    monkeypatch.setattr("openjarvis.core.env_config._get_env_write_targets", lambda: [openjarvis_dir / ".env"])

    old_detailed = list(cloud_rest._OPENROUTER_LIVE_MODELS_DETAILED)
    old_free = list(cloud_rest._OPENROUTER_LIVE_FREE_MODELS)
    old_all = list(cloud_rest._OPENROUTER_FULL_CATALOG_IDS)
    old_ts = cloud_rest._OPENROUTER_LIVE_MODELS_TS
    old_fail_ts = cloud_rest._OPENROUTER_LIVE_MODELS_FAIL_TS
    old_fetched = cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED
    old_cached_agent = server._cached_agent
    old_cached_tools = server._cached_tools

    clear_model_penalties()
    cloud_rest._OPENROUTER_LIVE_MODELS_DETAILED = []
    cloud_rest._OPENROUTER_LIVE_FREE_MODELS = []
    cloud_rest._OPENROUTER_FULL_CATALOG_IDS = []
    cloud_rest._OPENROUTER_LIVE_MODELS_TS = 0.0
    cloud_rest._OPENROUTER_LIVE_MODELS_FAIL_TS = 0.0
    cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED = False
    server._cached_agent = None
    server._cached_tools = None

    for k in ("OPENROUTER_API_KEY", "OPENAI_API_KEY", "DEFAULT_MODEL", "OPENROUTER_MODEL"):
        monkeypatch.delenv(k, raising=False)

    yield openjarvis_dir

    clear_model_penalties()
    cloud_rest._OPENROUTER_LIVE_MODELS_DETAILED = old_detailed
    cloud_rest._OPENROUTER_LIVE_FREE_MODELS = old_free
    cloud_rest._OPENROUTER_FULL_CATALOG_IDS = old_all
    cloud_rest._OPENROUTER_LIVE_MODELS_TS = old_ts
    cloud_rest._OPENROUTER_LIVE_MODELS_FAIL_TS = old_fail_ts
    cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED = old_fetched
    server._cached_agent = old_cached_agent
    server._cached_tools = old_cached_tools


MOCK_OPENROUTER_MODELS_PAYLOAD = {
    "data": [
        {
            "id": "openai/gpt-4o",
            "name": "GPT-4o",
            "context_length": 128000,
            "pricing": {"prompt": "0.000005", "completion": "0.000015"},
            "architecture": {"modality": "text+image->text", "output_modalities": ["text"]},
        },
        {
            "id": "nvidia/nemotron-3-ultra-550b-a55b:free",
            "name": "Nemotron Ultra",
            "context_length": 1000000,
            "pricing": {"prompt": "0", "completion": "0"},
            "architecture": {"modality": "text->text", "output_modalities": ["text"]},
        },
        {
            "id": "liquid/lfm-3-1.7b:free",
            "name": "Liquid 1.7B",
            "context_length": 262144,
            "pricing": {"prompt": "0", "completion": "0"},
            "architecture": {"modality": "text->text", "output_modalities": ["text"]},
        },
        {
            "id": "openai/text-embedding-3-small:free",
            "name": "Free Embedder",
            "context_length": 8192,
            "pricing": {"prompt": "0", "completion": "0"},
            "architecture": {"modality": "text->embeddings", "output_modalities": ["embeddings"]},
        },
        {
            "id": "google/lyria-3-pro-preview",
            "name": "Google Lyria Music",
            "context_length": 1048576,
            "pricing": {"prompt": "0", "completion": "0"},
            "architecture": {"modality": "text+image->text+audio", "output_modalities": ["text", "audio"]},
        },
        {
            "id": "google/gemma-4-26b-a4b-it:free",
            "name": "Google Gemma 4 26B",
            "context_length": 262144,
            "pricing": {"prompt": "0", "completion": "0"},
            "architecture": {"modality": "text+image->text", "input_modalities": ["text", "image"], "output_modalities": ["text"]},
        },
        {
            "id": "recursive/flint-v1.0:free",
            "name": "Recursive Flint",
            "context_length": 262144,
            "pricing": {"prompt": "0", "completion": "0"},
            "architecture": {"modality": "text->text", "input_modalities": ["text"], "output_modalities": ["text"]},
        },
        {
            "id": "meta-llama/llama-guard-3-8b:free",
            "name": "Llama Guard Moderation",
            "context_length": 8192,
            "pricing": {"prompt": "0", "completion": "0"},
            "architecture": {"modality": "text->text", "output_modalities": ["text"]},
        },
        {
            "id": "vendor/zero-priced-chat",
            "name": "Zero Priced General Chat Instruct",
            "context_length": 131072,
            "pricing": {"prompt": "0", "completion": "0"},
            "architecture": {"modality": "text->text", "output_modalities": ["text"]},
        },
    ]
}


def test_live_free_model_discovery_filters_ranks_caches_and_falls_back(isolated_discovery_state):
    """Discovery filters pricing==0, excludes non-chat models, ranks fast instruct first, and includes openrouter/free."""
    fetch_count = 0

    class FakeHttpClient:
        def __init__(self, *args, **kwargs):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def get(self, url, headers=None):
            nonlocal fetch_count
            fetch_count += 1
            return httpx.Response(200, request=httpx.Request("GET", url), json=MOCK_OPENROUTER_MODELS_PAYLOAD)

    with patch("openjarvis.engine.cloud_rest.httpx.Client", FakeHttpClient):
        models = fetch_live_free_models(force_refresh=True)
        # Second call within 30-min TTL hits memory cache
        cached = fetch_live_free_models(force_refresh=False)

    assert fetch_count == 1
    assert models == cached

    # Included genuinely free chat models
    assert "google/gemma-4-26b-a4b-it:free" in models
    assert "recursive/flint-v1.0:free" in models
    assert "vendor/zero-priced-chat" in models
    assert "openrouter/free" in models

    # Paid, embedding, moderation, and audio-music models MUST be excluded
    assert "openai/gpt-4o" not in models
    assert "openai/text-embedding-3-small:free" not in models
    assert "meta-llama/llama-guard-3-8b:free" not in models
    assert "google/lyria-3-pro-preview" not in models

    # Fast general instruct models rank before tiny (<4B) and heavy (550B reasoning), with openrouter/free near top
    assert models.index("openrouter/free") <= 2
    assert models.index("google/gemma-4-26b-a4b-it:free") < models.index("nvidia/nemotron-3-ultra-550b-a55b:free")
    assert models.index("google/gemma-4-26b-a4b-it:free") < models.index("liquid/lfm-3-1.7b:free")

    # Partial short alias resolution prefers :free variant cleanly
    assert resolve_openrouter_model_name("flint") == ["recursive/flint-v1.0:free"]

    # Temporary catalog failure falls back cleanly to ["openrouter/free"] only
    class FailingHttpClient(FakeHttpClient):
        def get(self, url, headers=None):
            raise httpx.ConnectError("offline")

    with patch("openjarvis.engine.cloud_rest.httpx.Client", FailingHttpClient):
        offline_models = fetch_live_free_models(force_refresh=True)
    assert offline_models == ["openrouter/free"]


def test_http_404_blacklists_immediately_without_nonstream_retry_and_rotates(isolated_discovery_state):
    """HTTP 404 'unavailable for free' MUST NOT run non-streaming retry on dead slug, blacklists it, and succeeds on next live model."""
    # Pre-warm live catalog
    with patch(
        "openjarvis.engine.cloud_rest.httpx.Client",
        side_effect=lambda *a, **kw: type(
            "C",
            (),
            {
                "__enter__": lambda s: s,
                "__exit__": lambda s, *e: False,
                "get": lambda s, u, headers=None: httpx.Response(
                    200, request=httpx.Request("GET", u), json=MOCK_OPENROUTER_MODELS_PAYLOAD
                ),
            },
        )(),
    ):
        fetch_live_free_models(force_refresh=True)

    stream_calls = []

    def stream_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        m = body.get("model", "")
        is_stream = body.get("stream")
        stream_calls.append((m, is_stream))
        if m == "qwen/qwen-2.5-72b-instruct:free":
            return httpx.Response(
                404,
                json={"error": {"message": "This model is unavailable for free", "code": 404}},
            )
        if is_stream:
            sse = 'data: {"choices":[{"delta":{"content":"Recovered on live model, sir."},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n'
            return httpx.Response(200, content=sse.encode("utf-8"), headers={"content-type": "text/event-stream"})
        return httpx.Response(200, json={"choices": [{"message": {"content": "Recovered sync, sir."}}]})

    async def _run_turns():
        async with httpx.AsyncClient(transport=httpx.MockTransport(stream_handler)) as ac:
            turn1 = []
            async for ch in stream_full_openai_compat_rest(
                async_client=ac,
                base_url="https://openrouter.ai/api/v1",
                api_key="test-key",
                model="qwen/qwen-2.5-72b-instruct:free",
                messages=[Message(role=Role.USER, content="what is going on")],
                respect_selected_first=True,
            ):
                if ch.content:
                    turn1.append(ch.content)

            # Second turn with same dead slug MUST skip it in 0ms without hitting OpenRouter for it!
            turn2 = []
            async for ch in stream_full_openai_compat_rest(
                async_client=ac,
                base_url="https://openrouter.ai/api/v1",
                api_key="test-key",
                model="qwen/qwen-2.5-72b-instruct:free",
                messages=[Message(role=Role.USER, content="status check")],
                respect_selected_first=True,
            ):
                if ch.content:
                    turn2.append(ch.content)
            return "".join(turn1), "".join(turn2)

    reply1, reply2 = asyncio.run(_run_turns())
    assert "Recovered on live model, sir." in reply1
    assert "Recovered on live model, sir." in reply2
    dead_calls = [c for c in stream_calls if c[0] == "qwen/qwen-2.5-72b-instruct:free"]
    # Exactly ONE call total on the dead slug across BOTH turns (NO non-stream fallback, and skipped on turn 2!)
    assert dead_calls == [("qwen/qwen-2.5-72b-instruct:free", True)]
    assert "qwen/qwen-2.5-72b-instruct:free" in dead_models_cache


def test_http_429_cools_down_for_2min_and_rotates_to_live_model(isolated_discovery_state):
    """HTTP 429 on one free model places it in 2-min cooldown and immediately succeeds on next live model."""
    cloud_rest._OPENROUTER_LIVE_FREE_MODELS = [
        "google/gemma-4-26b-a4b-it:free",
        "openrouter/free",
        "recursive/flint-v1.0:free",
    ]
    cloud_rest._OPENROUTER_LIVE_MODELS_TS = time.monotonic() + 9999
    cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED = True

    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        m = body["model"]
        seen.append(m)
        if m == "google/gemma-4-26b-a4b-it:free":
            return httpx.Response(429, json={"error": {"message": "Rate limit reached", "code": 429}})
        return httpx.Response(200, json={"model": m, "choices": [{"message": {"content": "Backup succeeded, sir."}}]})

    with httpx.Client(transport=httpx.MockTransport(handler)) as c:
        res1 = generate_openai_compat_rest(
            client=c,
            base_url="https://openrouter.ai/api/v1",
            api_key="test-key",
            model="google/gemma-4-26b-a4b-it:free",
            messages=[Message(role=Role.USER, content="Hello")],
        )
        res2 = generate_openai_compat_rest(
            client=c,
            base_url="https://openrouter.ai/api/v1",
            api_key="test-key",
            model="google/gemma-4-26b-a4b-it:free",
            messages=[Message(role=Role.USER, content="Hello again")],
        )

    assert res1["content"] == "Backup succeeded, sir."
    assert res2["content"] == "Backup succeeded, sir."
    assert "google/gemma-4-26b-a4b-it:free" in rate_limit_cooldown_cache
    # Second request skipped the cooled-down model immediately
    assert seen == ["google/gemma-4-26b-a4b-it:free", "openrouter/free", "openrouter/free"]


def test_english_prompt_receives_english_fallback_despite_persian_memory_or_history(isolated_discovery_state):
    """English prompt 'what is going on' must NEVER receive Persian fallback even with Persian memory/history."""
    cloud_rest._OPENROUTER_LIVE_FREE_MODELS = ["openrouter/free"]
    cloud_rest._OPENROUTER_LIVE_MODELS_TS = time.monotonic() + 9999
    cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED = True

    msgs_with_persian_context = [
        Message(role=Role.SYSTEM, content="You are J.A.R.V.I.S."),
        Message(role=Role.USER, content="سلام خوبی؟"),
        Message(role=Role.ASSISTANT, content="سلام قربان، در خدمتم."),
        Message(
            role=Role.USER,
            content="[LONG-TERM MEMORY]:\n- [user_info] اسم کاربر سجاد است\n\n[RELEVANT APPS]: دیجی‌کالا=com.digikala\n\nwhat is going on",
        ),
    ]
    assert detect_user_prompt_is_persian(msgs_with_persian_context) is False
    assert detect_user_prompt_is_persian(msgs_with_persian_context, user_prompt="what is going on") is False
    assert detect_user_prompt_is_persian([Message(role=Role.USER, content="سلام چه خبر؟")]) is True

    # Simulate all models failing with HTTP 503 for "what is going on"
    def always_503(request: httpx.Request) -> httpx.Response:
        return httpx.Response(503, json={"error": {"message": "Upstream unavailable"}})

    with httpx.Client(transport=httpx.MockTransport(always_503)) as c:
        res_en = generate_openai_compat_rest(
            client=c,
            base_url="https://openrouter.ai/api/v1",
            api_key="test-key",
            model="openrouter/free",
            messages=msgs_with_persian_context,
        )
    assert res_en["finish_reason"] == "error"
    assert "Unable to reach" in res_en["content"]
    assert not any("\u0600" <= ch <= "\u06ff" for ch in res_en["content"])

    async def _run_stream_err():
        async with httpx.AsyncClient(transport=httpx.MockTransport(always_503)) as ac:
            out = []
            async for ch in stream_full_openai_compat_rest(
                async_client=ac,
                base_url="https://openrouter.ai/api/v1",
                api_key="test-key",
                model="openrouter/free",
                messages=msgs_with_persian_context,
            ):
                if ch.content:
                    out.append(ch.content)
            return "".join(out)

    stream_en_err = asyncio.run(_run_stream_err())
    assert "Unable to reach" in stream_en_err
    assert not any("\u0600" <= ch <= "\u06ff" for ch in stream_en_err)


def test_models_free_endpoint_and_config_sync_with_blacklisted_reporting(isolated_discovery_state):
    """GET /api/models/free reports live models, active_model, and dead blacklisted models; POST /api/config clears dead penalty."""
    cloud_rest.mark_model_dead("qwen/qwen-2.5-72b-instruct:free", "unavailable for free")
    save_persistent_config(
        openrouter_api_key="sk-or-v1-test-endpoint-1234567890",
        active_model="recursive/flint-v1.0:free",
    )

    class MockCatalogClient:
        def __init__(self, *args, **kwargs):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def get(self, url, headers=None):
            return httpx.Response(200, request=httpx.Request("GET", url), json=MOCK_OPENROUTER_MODELS_PAYLOAD)

    client = TestClient(server.app)
    with patch("openjarvis.engine.cloud_rest.httpx.Client", MockCatalogClient):
        resp = client.get("/api/models/free?refresh=true")
    assert resp.status_code == 200
    data = resp.json()
    assert data["status"] == "success"
    assert data["active_model"] == "recursive/flint-v1.0:free"
    assert "qwen/qwen-2.5-72b-instruct:free" in data["blacklisted_models"]
    assert any(m["id"] == "openrouter/free" for m in data["models"])
    assert any(m["id"] == "google/gemma-4-26b-a4b-it:free" for m in data["models"])

    # Saving Settings with openrouter_model updates BOTH openrouter_model & active_model cleanly
    cfg_post = client.post("/api/config", json={"openrouter_model": "google/gemma-4-31b-it:free"})
    assert cfg_post.status_code == 200
    cfg_get = client.get("/api/config").json()
    assert cfg_get["active_model"] == "google/gemma-4-31b-it:free"
    assert cfg_get["openrouter_model"] == "google/gemma-4-31b-it:free"
