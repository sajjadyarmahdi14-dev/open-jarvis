"""Tests for v2.6.2-android surgical fixes:
1. NativeReActAgent exposes .engine/.model so /api/chat/stream never raises AttributeError.
2. cloud_rest never blindly attaches 'reasoning' to arbitrary free models (e.g. recursive/flint-v1.0:free).
3. Automatic HTTP 400/404/422 minimal clean payload retry + SSE non-streaming fallback on selected model.
4. Both POST /api/chat/stream and POST /api/chat succeed against a mock OpenRouter server that rejects 'reasoning' or 'tools' with HTTP 400.
5. Android -> VPS model & API key sync via body & X-OpenJarvis-* headers.
6. Honest error logging (HTTP status, model name, upstream error snippet) and Android static verification.
"""

from __future__ import annotations

import json
import logging
import os
from pathlib import Path
from unittest.mock import patch

import httpx
import pytest
from fastapi.testclient import TestClient

from openjarvis.core.env_config import save_persistent_config
from openjarvis.core.types import Message, Role
from openjarvis.engine.cloud import CloudEngine
from openjarvis.engine.cloud_rest import (
    _should_send_openrouter_reasoning,
    generate_openai_compat_rest,
)
from openjarvis.web import server


REPO_ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def isolated_env_and_agent(tmp_path, monkeypatch):
    """Isolate config.json, .env, registries, and cached agent during credential/routing tests."""
    openjarvis_dir = tmp_path / ".openjarvis"
    openjarvis_dir.mkdir(parents=True, exist_ok=True)
    monkeypatch.setattr("openjarvis.core.env_config.OPENJARVIS_DIR", openjarvis_dir)
    monkeypatch.setattr("openjarvis.core.env_config.CONFIG_JSON_PATH", openjarvis_dir / "config.json")
    monkeypatch.setattr(
        "openjarvis.core.env_config.get_candidate_env_paths",
        lambda: [openjarvis_dir / ".env"],
    )
    monkeypatch.setattr(
        "openjarvis.core.env_config._get_env_write_targets",
        lambda: [openjarvis_dir / ".env"],
    )

    old_cached_agent = server._cached_agent
    old_cached_tools = server._cached_tools
    server._cached_agent = None
    server._cached_tools = None

    for key in ("OPENROUTER_API_KEY", "OPENAI_API_KEY", "OPENAI_BASE_URL", "GEMINI_API_KEY", "DEFAULT_MODEL", "OPENROUTER_MODEL"):
        monkeypatch.delenv(key, raising=False)

    yield openjarvis_dir

    server._cached_agent = old_cached_agent
    server._cached_tools = old_cached_tools


def test_should_send_openrouter_reasoning_selective():
    assert _should_send_openrouter_reasoning("recursive/flint-v1.0:free") is False
    assert _should_send_openrouter_reasoning("google/gemma-3-27b-it:free") is False
    assert _should_send_openrouter_reasoning("meta-llama/llama-3.3-70b-instruct:free") is False
    assert _should_send_openrouter_reasoning("qwen/qwen-2.5-72b-instruct:free") is False
    assert _should_send_openrouter_reasoning("mistralai/mistral-small-3.1-24b-instruct:free") is False

    assert _should_send_openrouter_reasoning("deepseek/deepseek-r1:free") is True
    assert _should_send_openrouter_reasoning("qwen/qwq-32b:free") is True
    assert _should_send_openrouter_reasoning("openai/o1") is True
    assert _should_send_openrouter_reasoning("openai/o3-mini") is True
    assert _should_send_openrouter_reasoning("nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free") is True


def test_native_react_agent_exposes_engine_and_model_properties(isolated_env_and_agent):
    save_persistent_config(
        openrouter_api_key="sk-or-v1-test-native-react-key-1234567890",
        active_model="recursive/flint-v1.0:free",
    )
    agent = server._get_or_create_agent()
    assert hasattr(agent, "engine")
    assert hasattr(agent, "model")
    assert agent.engine is not None
    assert agent.model == "recursive/flint-v1.0:free"


def test_chat_and_stream_succeed_against_mock_openrouter_rejecting_reasoning_with_400(
    isolated_env_and_agent,
    caplog,
):
    """Both POST /api/chat and POST /api/chat/stream MUST return a real reply when mock OpenRouter rejects reasoning/tools/stream with HTTP 400."""
    seen_requests = []

    def mock_openrouter_handler(request: httpx.Request) -> httpx.Response:
        payload = json.loads(request.content.decode("utf-8"))
        seen_requests.append(payload)
        model = payload.get("model", "")

        # Verify reasoning is NEVER blindly attached to arbitrary free model recursive/flint-v1.0:free
        if model == "recursive/flint-v1.0:free" and "reasoning" in payload:
            return httpx.Response(
                400,
                json={"error": {"message": "reasoning parameter is not supported", "code": 400}},
            )

        # Simulate upstream rejecting optional tools/response_format or stream=True with HTTP 400
        if "tools" in payload or "tool_choice" in payload or "response_format" in payload or payload.get("stream") is True:
            return httpx.Response(
                400,
                json={"error": {"message": "Unsupported optional parameter (tools/stream)", "code": 400}},
            )

        # Clean minimal non-streaming payload succeeds on the SAME selected model!
        assert model == "recursive/flint-v1.0:free"
        assert payload.get("stream") is False
        assert "reasoning" not in payload
        assert "tools" not in payload
        assert "response_format" not in payload
        return httpx.Response(
            200,
            json={
                "id": "chatcmpl-flint-1",
                "model": "recursive/flint-v1.0:free",
                "choices": [
                    {
                        "index": 0,
                        "message": {"role": "assistant", "content": "Systems are fully operational, sir."},
                        "finish_reason": "stop",
                    }
                ],
                "usage": {"prompt_tokens": 12, "completion_tokens": 6, "total_tokens": 18},
            },
        )

    transport = httpx.MockTransport(mock_openrouter_handler)
    sync_client = httpx.Client(transport=transport)
    async_client = httpx.AsyncClient(transport=transport)

    save_persistent_config(
        openrouter_api_key="sk-or-v1-test-flint-key-1234567890",
        active_model="recursive/flint-v1.0:free",
    )

    caplog.set_level(logging.WARNING)
    client = TestClient(server.app)

    agent = server._get_or_create_agent()
    engine = agent.engine
    assert isinstance(engine, CloudEngine)

    with patch.object(engine, "_rest_client", sync_client), patch.object(
        engine, "_get_async_rest_client", return_value=async_client
    ):
        # 1. POST /api/chat (sends tools via NativeReActAgent -> hits 400 -> retries minimal clean payload on SAME model)
        chat_resp = client.post(
            "/api/chat",
            json={
                "message": "Talk to me about physics.",
                "model": "recursive/flint-v1.0:free",
                "api_key": "sk-or-v1-test-flint-key-1234567890",
            },
        )
        assert chat_resp.status_code == 200
        chat_data = chat_resp.json()
        assert "Systems are fully operational, sir." in chat_data.get("response", "")
        assert "Unable to reach" not in chat_data.get("response", "")

        # 2. POST /api/chat/stream (stream=True returns 400 -> seamlessly falls back to minimal stream=False on SAME model)
        stream_resp = client.post(
            "/api/chat/stream",
            json={
                "message": "Talk to me, Jarvis.",
                "model": "recursive/flint-v1.0:free",
                "api_key": "sk-or-v1-test-flint-key-1234567890",
            },
        )
        assert stream_resp.status_code == 200
        lines = [json.loads(line) for line in stream_resp.text.splitlines() if line.strip()]
        sentences = [item.get("text", "") for item in lines if item.get("type") == "sentence"]
        full_stream_reply = " ".join(sentences)
        assert "Systems are fully operational, sir." in full_stream_reply
        assert "Unable to reach" not in full_stream_reply
        assert any(item.get("type") == "done" for item in lines)

    # Confirm honest error logging recorded exact HTTP 400, model name, and error snippet
    assert any(
        "recursive/flint-v1.0:free" in rec.getMessage() and "400" in rec.getMessage()
        for rec in caplog.records
    )
    # Confirm reasoning was NEVER sent to recursive/flint-v1.0:free
    assert all("reasoning" not in req for req in seen_requests if req.get("model") == "recursive/flint-v1.0:free")


def test_direct_generate_retries_same_model_when_reasoning_rejected_with_400(caplog):
    """Even if a reasoning model rejects reasoning=effort with 400, generate_openai_compat_rest retries SAME model cleanly."""
    calls = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        calls.append(body)
        if "reasoning" in body:
            return httpx.Response(
                400,
                json={"error": {"message": "Unknown field: reasoning", "code": 400}},
            )
        return httpx.Response(
            200,
            json={
                "model": body["model"],
                "choices": [{"message": {"content": "Clean retry succeeded!"}}],
            },
        )

    client = httpx.Client(transport=httpx.MockTransport(handler))
    caplog.set_level(logging.WARNING)
    res = generate_openai_compat_rest(
        client=client,
        base_url="https://openrouter.ai/api/v1",
        api_key="test-key",
        model="deepseek/deepseek-r1:free",
        messages=[Message(role=Role.USER, content="Hello")],
        tools=[{"type": "function", "function": {"name": "noop", "parameters": {"type": "object", "properties": {}}}}],
    )
    assert res["content"] == "Clean retry succeeded!"
    assert res["model"] == "deepseek/deepseek-r1:free"
    assert len(calls) == 2
    assert "reasoning" in calls[0]
    assert "reasoning" not in calls[1]
    assert "tools" not in calls[1]
    assert calls[1]["stream"] is False
    assert any("deepseek/deepseek-r1:free" in r.getMessage() and "400" in r.getMessage() for r in caplog.records)


def test_android_headers_and_body_sync_override_stale_vps_config(isolated_env_and_agent):
    save_persistent_config(
        openrouter_api_key="sk-or-v1-stale-key-000000000000000",
        active_model="google/gemma-3-27b-it:free",
    )
    _ = server._get_or_create_agent()
    assert server._cached_agent is not None

    req = httpx.Request("POST", "http://localhost:8765/api/chat")
    from starlette.requests import Request as StarletteRequest

    fake_scope = {
        "type": "http",
        "headers": [
            (b"x-openjarvis-model", b"recursive/flint-v1.0:free"),
            (b"x-openjarvis-api-key", b"sk-or-v1-fresh-key-999999999999999"),
        ],
    }
    star_req = StarletteRequest(fake_scope)
    model_out, key_out = server._sync_request_ai_overrides(None, None, star_req)

    assert model_out == "recursive/flint-v1.0:free"
    assert key_out == "sk-or-v1-fresh-key-999999999999999"
    assert os.environ["DEFAULT_MODEL"] == "recursive/flint-v1.0:free"
    assert os.environ["OPENROUTER_API_KEY"] == "sk-or-v1-fresh-key-999999999999999"
    assert server._cached_agent is None

    # Masked keys must NEVER overwrite a valid stored key
    masked_scope = {
        "type": "http",
        "headers": [(b"x-openjarvis-api-key", b"sk-or-...9999")],
    }
    _, masked_key_out = server._sync_request_ai_overrides(None, None, StarletteRequest(masked_scope))
    assert masked_key_out is None
    assert os.environ["OPENROUTER_API_KEY"] == "sk-or-v1-fresh-key-999999999999999"


def test_android_v262_static_contracts():
    gradle_kts = (REPO_ROOT / "android-app/app/build.gradle.kts").read_text(encoding="utf-8")
    assert "versionCode = 34" in gradle_kts
    assert 'versionName = "2.6.2"' in gradle_kts

    overlay_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/JarvisOverlayManager.kt").read_text(encoding="utf-8")
    assert "PREF_OVERLAY_ENABLED" in overlay_kt
    assert "PREF_OVERLAY_PINNED" in overlay_kt
    assert "2500L" in overlay_kt
    assert "OverlayVisibilityStateMachine" in overlay_kt
    assert "updateMicLevel" in overlay_kt

    main_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/MainActivity.kt").read_text(encoding="utf-8")
    assert "Show Floating HUD Overlay" in main_kt
    assert "Pin Floating HUD Permanently" in main_kt
    assert "X-OpenJarvis-Model" in main_kt
    assert "X-OpenJarvis-Api-Key" in main_kt
    assert "notifyOverlaySettingsChanged" in main_kt

    svc_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt").read_text(encoding="utf-8")
    assert "X-OpenJarvis-Model" in svc_kt
    assert "X-OpenJarvis-Api-Key" in svc_kt
    assert "ACTION_OVERLAY_SETTINGS_CHANGED" in svc_kt
