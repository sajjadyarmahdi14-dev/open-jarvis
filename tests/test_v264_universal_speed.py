"""Tests for v2.6.4-android Universal Model Compatibility & Speed Engine."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path
from unittest.mock import patch

import httpx
import pytest
from fastapi.testclient import TestClient

from openjarvis.core.env_config import save_persistent_config
from openjarvis.core.types import Message, Role
from openjarvis.engine._stubs import StreamChunk
from openjarvis.engine.cloud import CloudEngine
from openjarvis.engine.cloud_rest import (
    safe_extract_message_content,
    stream_full_openai_compat_rest,
)
from openjarvis.web import server


REPO_ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def isolated_v264_env(tmp_path, monkeypatch):
    """Isolate config.json, .env, DB paths, and server globals during tests."""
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

    from openjarvis.memory_store import MemoryStore

    old_cached_agent = server._cached_agent
    old_cached_tools = server._cached_tools
    old_apps = list(server._device_apps)
    old_hist = list(server._conversation_history)
    old_mem_instance = MemoryStore._instance
    MemoryStore._instance = MemoryStore(db_path=tmp_path / "jarvis_memory.db")
    server._cached_agent = None
    server._cached_tools = None

    for key in (
        "OPENROUTER_API_KEY",
        "OPENAI_API_KEY",
        "OPENAI_BASE_URL",
        "GEMINI_API_KEY",
        "DEFAULT_MODEL",
        "OPENROUTER_MODEL",
    ):
        monkeypatch.delenv(key, raising=False)

    yield openjarvis_dir

    MemoryStore._instance = old_mem_instance
    server._cached_agent = old_cached_agent
    server._cached_tools = old_cached_tools
    server._device_apps = old_apps
    server._conversation_history.clear()
    server._conversation_history.extend(old_hist)


def test_clean_universal_payload_parity_with_test_connection(isolated_v264_env):
    """Both /api/chat and /api/chat/stream must send clean Test-Connection-parity payloads (NO tools/reasoning on flint)."""
    seen_payloads = []

    def strict_free_model_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        seen_payloads.append(body)

        # Reject any bloated/unsupported fields just like strict free OpenRouter models do
        for forbidden in ("tools", "tool_choice", "response_format", "reasoning"):
            if forbidden in body:
                return httpx.Response(
                    400,
                    json={"error": {"message": f"Unsupported field: {forbidden}", "code": 400}},
                )

        if body.get("stream") is True:
            sse_body = (
                'data: {"choices":[{"delta":{"content":"First token "},"finish_reason":null}]}\n\n'
                'data: {"choices":[{"delta":{"content":"is fast, sir."},"finish_reason":"stop"}]}\n\n'
                "data: [DONE]\n\n"
            )
            return httpx.Response(
                200,
                content=sse_body.encode("utf-8"),
                headers={"content-type": "text/event-stream"},
            )

        return httpx.Response(
            200,
            json={
                "model": body["model"],
                "choices": [{"message": {"role": "assistant", "content": "Quantum physics studies subatomic reality, sir."}}],
            },
        )

    transport = httpx.MockTransport(strict_free_model_handler)
    sync_client = httpx.Client(transport=transport)
    async_client = httpx.AsyncClient(transport=transport)

    save_persistent_config(
        openrouter_api_key="sk-or-v1-test-flint-parity-1234567890",
        active_model="recursive/flint-v1.0:free",
    )
    agent = server._get_or_create_agent()
    engine = agent.engine
    assert isinstance(engine, CloudEngine)

    client = TestClient(server.app)
    with patch.object(engine, "_rest_client", sync_client), patch.object(
        engine, "_get_async_rest_client", return_value=async_client
    ):
        # 1. Typed chat on /api/chat (first attempt succeeds with max_tokens=450)
        chat_res = client.post(
            "/api/chat",
            json={
                "message": "Explain quantum physics briefly.",
                "model": "recursive/flint-v1.0:free",
                "mode": "text",
                "is_voice": False,
            },
        )
        assert chat_res.status_code == 200
        assert "Quantum physics" in chat_res.json()["response"]

        # 2. Voice turn on /api/chat/stream (first attempt succeeds with max_tokens=220)
        stream_res = client.post(
            "/api/chat/stream",
            json={
                "message": "Say hello cleanly.",
                "model": "recursive/flint-v1.0:free",
                "mode": "voice",
                "is_voice": True,
            },
        )
        assert stream_res.status_code == 200
        events = [json.loads(ln) for ln in stream_res.text.splitlines() if ln.strip()]
        assert any(e.get("type") == "token" for e in events)
        sentences = [e["text"] for e in events if e.get("type") == "sentence"]
        assert "First token is fast, sir." in " ".join(sentences)

    assert len(seen_payloads) == 2
    assert seen_payloads[0]["model"] == "recursive/flint-v1.0:free"
    assert seen_payloads[0]["max_tokens"] == 450
    assert seen_payloads[1]["model"] == "recursive/flint-v1.0:free"
    assert seen_payloads[1]["max_tokens"] == 220


def test_reasoning_content_ignored_never_leaks_internal_thoughts():
    """Verify v2.6.9: reasoning/reasoning_content deltas are NEVER leaked to chat or TTS (only real content)."""
    assert safe_extract_message_content({"choices": [{"message": {"content": None}}]}) == ""
    assert (
        safe_extract_message_content(
            {
                "choices": [
                    {
                        "message": {
                            "content": None,
                            "reasoning_content": "<think>Step 1...\nThe capital of France is Paris, sir.</think>",
                        }
                    }
                ]
            }
        )
        == ""
    )

    # Stream emits reasoning_content deltas only before real content -> internal reasoning MUST be suppressed!
    async def _run_reasoning_stream():
        def handler(request: httpx.Request) -> httpx.Response:
            sse = (
                'data: {"choices":[{"delta":{"content":null,"reasoning":"Thinking carefully...\\n"},"finish_reason":null}]}\n\n'
                'data: {"choices":[{"delta":{"reasoning_content":"The user is asking a question. As J.A.R.V.I.S., I should answer."},"finish_reason":null}]}\n\n'
                'data: {"choices":[{"delta":{"content":"Here is the concise answer, sir."},"finish_reason":"stop"}]}\n\n'
                "data: [DONE]\n\n"
            )
            return httpx.Response(200, content=sse.encode("utf-8"))

        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as ac:
            chunks = []
            async for ch in stream_full_openai_compat_rest(
                async_client=ac,
                base_url="https://openrouter.ai/api/v1",
                api_key="test-key",
                model="nvidia/nemotron-3-ultra-550b",
                messages=[Message(role=Role.USER, content="Hi")],
                max_tokens=220,
                respect_selected_first=True,
                first_token_timeout_s=2.0,
                overall_deadline_s=5.0,
            ):
                if ch.content:
                    chunks.append(ch.content)
            return chunks

    recovered = asyncio.run(_run_reasoning_stream())
    assert recovered == ["Here is the concise answer, sir."]


def test_slim_prompt_bounded_history_and_max_tokens_caps(isolated_v264_env):
    """Verify <=300 token system prompt, no 150-app dump, 6x500 bounded history, and 220/450/900 caps."""
    captured_requests = []

    def inspect_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        captured_requests.append(body)
        return httpx.Response(
            200,
            json={"model": body["model"], "choices": [{"message": {"content": "OK, sir."}}]},
        )

    transport = httpx.MockTransport(inspect_handler)
    sync_client = httpx.Client(transport=transport)

    save_persistent_config(
        openrouter_api_key="sk-or-v1-test-budget-key-1234567890",
        active_model="recursive/flint-v1.0:free",
    )
    agent = server._get_or_create_agent()
    engine = agent.engine

    # Populate 150 unrelated apps + 12 bloated history turns
    server._device_apps = [
        {"name": f"BloatApp{i}", "label": f"BloatApp{i}", "pkg": f"com.bloat.app{i}", "variants": []}
        for i in range(150)
    ]
    server._device_apps[42] = {
        "name": "Spotify",
        "label": "Spotify",
        "pkg": "com.spotify.music",
        "variants": ["spotify"],
    }
    server._conversation_history.clear()
    for i in range(12):
        server._conversation_history.append({"role": "user" if i % 2 == 0 else "assistant", "content": f"Turn-{i} " + ("X" * 700)})

    client = TestClient(server.app)
    with patch.object(engine, "_rest_client", sync_client):
        # Normal typed chat: max_tokens=450, zero bloat apps dumped, history <= 6 msgs & <= 500 chars each
        res1 = client.post("/api/chat", json={"message": "Tell me one physics fact.", "mode": "text", "is_voice": False})
        assert res1.status_code == 200

        # Explicit detailed typed chat: max_tokens=900
        res2 = client.post(
            "/api/chat",
            json={"message": "Explain quantum tunneling in detail step by step.", "mode": "text", "is_voice": False},
        )
        assert res2.status_code == 200

        # Voice turn: max_tokens=220
        res3 = client.post("/api/chat", json={"message": "Tell me another fact.", "mode": "voice", "is_voice": True})
        assert res3.status_code == 200

    assert len(captured_requests) == 3
    req1, req2, req3 = captured_requests
    assert req1["max_tokens"] == 450
    assert req2["max_tokens"] == 900
    assert req3["max_tokens"] == 220

    msgs1 = req1["messages"]
    assert msgs1[0]["role"] == "system"
    assert len(msgs1[0]["content"]) < 1400
    assert "com.bloat.app0" not in json.dumps(msgs1)

    # 1 system + <=6 bounded history + 1 user = <= 8 messages
    assert len(msgs1) <= 8
    hist_only = msgs1[1:-1]
    assert len(hist_only) <= 6
    assert all(len(m["content"]) <= 500 for m in hist_only)

    # App-launch prompt only injects compact relevant apps (<=10), never all 150
    rel = server._select_relevant_device_apps("Can you check if Spotify is installed on my phone?", limit=10)
    assert any(a["pkg"] == "com.spotify.music" for a in rel)
    assert len(rel) <= 10


def test_web_search_gating_and_strict_3s_timeout(isolated_v264_env):
    """Web search triggers only for genuine live queries and skips cleanly when web_search times out."""
    assert server._should_trigger_web_search("I bought a new phone yesterday") is False
    assert server._should_trigger_web_search("What's new in philosophy") is False
    assert server._should_trigger_web_search("Search for James Webb discoveries 2026") is True
    assert server._should_trigger_web_search("اخبار امروز چیه") is True
    assert server._should_trigger_web_search("live weather forecast Tokyo") is True

    seen_timeouts = []

    async def fake_wait_for(coro, timeout=None):
        seen_timeouts.append(timeout)
        if asyncio.iscoroutine(coro):
            coro.close()
        raise asyncio.TimeoutError()

    async def fake_web_search(q, max_results=3):
        return [{"title": "x", "snippet": "y", "url": "https://example.com"}]

    with patch("openjarvis.web_intel.web_search", fake_web_search), patch(
        "openjarvis.web.server.asyncio.wait_for", fake_wait_for
    ):
        ctx = asyncio.run(server._maybe_fetch_web_intel("latest news today"))
    assert ctx == ""
    assert seen_timeouts == [3.0]


def test_register_device_apps_handles_control_characters(isolated_v264_env):
    """POST /api/device/apps must gracefully parse and sanitize literal newlines/control chars in labels."""
    client = TestClient(server.app)
    raw_bad_json = (
        '[{"name":"Broken\nApp\x07Title","label":"Broken\nApp\x07Title",'
        '"pkg":"com.example.broken","variants":["broken\tapp"]}]'
    ).encode("utf-8")

    resp = client.post(
        "/api/device/apps",
        content=raw_bad_json,
        headers={"Content-Type": "application/json"},
    )
    assert resp.status_code == 200
    data = resp.json()
    assert data["status"] == "ok"
    assert data["count"] >= 1
    stored = next(a for a in server._device_apps if a.get("package") == "com.example.broken")
    assert "\n" not in stored["label"]
    assert "\x07" not in stored["label"]


def test_stream_inline_actions_and_android_v264_static_contracts(isolated_v264_env):
    """Verify inline [ACTION:...] extraction across split stream tokens and Android v2.6.4 wiring."""
    save_persistent_config(
        openrouter_api_key="sk-or-v1-test-stream-act-1234567890",
        active_model="recursive/flint-v1.0:free",
    )
    agent = server._get_or_create_agent()
    engine = agent.engine

    async def fake_stream_full(*args, **kwargs):
        yield StreamChunk(content="Opening ")
        yield StreamChunk(content="[ACTION:launch_app|")
        yield StreamChunk(content="target=Spotify] ")
        yield StreamChunk(content="right away, sir.", finish_reason="stop")

    client = TestClient(server.app)
    with patch.object(engine, "stream_full", side_effect=fake_stream_full):
        res = client.post(
            "/api/chat/stream",
            json={"message": "Can you open Spotify when ready?", "mode": "text", "is_voice": False},
        )
    assert res.status_code == 200
    events = [json.loads(ln) for ln in res.text.splitlines() if ln.strip()]
    tokens = "".join(e["text"] for e in events if e.get("type") == "token")
    assert "[ACTION:" not in tokens
    assert "Opening" in tokens
    assert "right away, sir." in tokens
    actions_ev = next(e for e in events if e.get("type") == "actions")
    assert any(a.get("type") == "launch_app" and a.get("target") == "Spotify" for a in actions_ev["client_actions"])

    # Static checks across Android sources
    gradle_kts = (REPO_ROOT / "android-app/app/build.gradle.kts").read_text(encoding="utf-8")
    assert "versionCode = " in gradle_kts
    assert "versionName = " in gradle_kts

    main_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/MainActivity.kt").read_text(encoding="utf-8")
    assert "/api/chat/stream" in main_kt
    assert "handleStreamingAssistantToken" in main_kt
    assert '"is_voice"' in main_kt

    svc_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt").read_text(encoding="utf-8")
    assert "25_000L" in svc_kt
    assert "callTimeout(30, TimeUnit.SECONDS)" in svc_kt

    launcher_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/AppLauncher.kt").read_text(encoding="utf-8")
    assert "org.json.JSONArray" in launcher_kt
    assert "org.json.JSONObject" in launcher_kt
