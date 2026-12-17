"""Tests for v2.6.9-android: Live Tehran Clock, Anti-Chain-of-Thought Leakage & Sanitization."""

from __future__ import annotations

import asyncio
import json
from unittest.mock import patch

import httpx
import pytest
from fastapi.testclient import TestClient

from openjarvis.core.env_config import save_persistent_config
from openjarvis.core.types import Message, Role
from openjarvis.engine._stubs import StreamChunk
from openjarvis.engine.cloud_rest import (
    build_gemini_payload,
    generate_gemini_rest,
    safe_extract_message_content,
    sanitize_model_output,
    stream_full_gemini_rest,
    stream_full_openai_compat_rest,
)
from openjarvis.web import server


@pytest.fixture
def isolated_v269_env(tmp_path, monkeypatch):
    """Isolate config, .env, memory DB, and cached agent state during tests."""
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

    from openjarvis.engine import cloud_rest
    from openjarvis.memory_store import MemoryStore

    old_dead = dict(cloud_rest.dead_models_cache)
    old_cooldown = dict(cloud_rest.rate_limit_cooldown_cache)
    old_live = list(cloud_rest._OPENROUTER_LIVE_FREE_MODELS)
    old_cached_agent = server._cached_agent
    old_cached_tools = server._cached_tools
    old_apps = list(server._device_apps)
    old_hist = list(server._conversation_history)
    old_mem_instance = MemoryStore._instance
    cloud_rest.dead_models_cache.clear()
    cloud_rest.rate_limit_cooldown_cache.clear()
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

    cloud_rest.dead_models_cache.clear()
    cloud_rest.dead_models_cache.update(old_dead)
    cloud_rest.rate_limit_cooldown_cache.clear()
    cloud_rest.rate_limit_cooldown_cache.update(old_cooldown)
    cloud_rest._OPENROUTER_LIVE_FREE_MODELS = old_live
    MemoryStore._instance = old_mem_instance
    server._cached_agent = old_cached_agent
    server._cached_tools = old_cached_tools
    server._device_apps = old_apps
    server._conversation_history.clear()
    server._conversation_history.extend(old_hist)


def test_system_prompt_and_fast_path_inject_live_tehran_clock(isolated_v269_env):
    """Verify /api/chat and /api/chat/stream inject live Tehran time/date and resolve clock queries cleanly."""
    captured_payloads = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        captured_payloads.append(body)
        if body.get("stream") is True:
            sse = (
                'data: {"choices":[{"delta":{"content":"All systems nominal, sir."},"finish_reason":"stop"}]}\n\n'
                "data: [DONE]\n\n"
            )
            return httpx.Response(200, content=sse.encode("utf-8"))
        return httpx.Response(200, json={"model": body["model"], "choices": [{"message": {"content": "Yes, sir."}}]})

    sync_client = httpx.Client(transport=httpx.MockTransport(handler))
    async_client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    save_persistent_config(
        openrouter_api_key="sk-or-v1-test-clock-1234567890",
        active_model="google/gemma-3-27b-it:free",
    )
    agent = server._get_or_create_agent()
    engine = agent.engine
    client = TestClient(server.app)

    # 1. Both /api/chat and /api/chat/stream inject live Asia/Tehran date & time into LLM system prompt
    with patch.object(engine, "_rest_client", sync_client), patch.object(
        engine, "_get_async_rest_client", return_value=async_client
    ):
        r_chat = client.post(
            "/api/chat",
            headers={
                "X-Client-Time": "Wednesday, 2026-12-16 09:22:00 IRST",
                "X-Client-Timezone": "Asia/Tehran",
            },
            json={"message": "Briefly check system readiness.", "mode": "text", "is_voice": False},
        )
        assert r_chat.status_code == 200

        r_stream = client.post(
            "/api/chat/stream",
            headers={"X-Client-Timezone": "Asia/Tehran"},
            json={"message": "Check status report please.", "mode": "voice", "is_voice": True},
        )
        assert r_stream.status_code == 200

    assert len(captured_payloads) == 2
    for payload in captured_payloads:
        sys_msg = payload["messages"][0]["content"]
        assert "Asia/Tehran" in sys_msg
        assert "CLOCK: Live time" in sys_msg
        assert "real-time clock access" in sys_msg.lower()
    assert "Wednesday, 2026-12-16 09:22:00 IRST" in captured_payloads[0]["messages"][0]["content"]

    # 2. Fast-path resolves natural time/date queries immediately using Tehran time (0 LLM calls!)
    captured_payloads.clear()
    for q in ("what time", "what time it is", "without looking at my screen tell me what time it", "time in tehran"):
        res = client.post("/api/chat", json={"message": q, "mode": "voice", "is_voice": True})
        assert res.status_code == 200
        data = res.json()
        assert data.get("fast_path") is True
        assert "Tehran time" in data["response"]

    res_fa = client.post("/api/chat", json={"message": "ساعت چنده", "mode": "voice", "is_voice": True})
    assert res_fa.status_code == 200
    assert res_fa.json().get("fast_path") is True
    assert "به وقت تهران" in res_fa.json()["response"]
    assert captured_payloads == []

    # 3. Direct stream query also resolves via Tehran fast-path without invoking LLM
    with client.stream("POST", "/api/chat/stream", json={"message": "what time it is", "is_voice": True}) as sres:
        events = [json.loads(line) for line in sres.iter_lines() if line.strip()]
    sent_texts = [e["text"] for e in events if e.get("type") == "sentence"]
    assert any("Tehran time" in t for t in sent_texts)


def test_chain_of_thought_thought_tags_and_monologue_stripped_everywhere(isolated_v269_env):
    """Verify <thought>, <think>, reasoning_content, Gemini thought parts, and untagged monologue are stripped."""
    # Direct sanitizer tests
    assert sanitize_model_output("<thought>Checking internal plan</thought>\nIt is sunny today, sir.") == "It is sunny today, sir."
    assert sanitize_model_output("<think>Unclosed draft only") == ""
    assert (
        sanitize_model_output(
            "The user is asking 'what time it is'. As J.A.R.V.I.S., I should provide Tehran time directly. "
            "It is 9:22 AM Tehran time, sir."
        )
        == "It is 9:22 AM Tehran time, sir."
    )

    # Gemini thought=True parts ignored in both REST and streaming
    def gemini_handler(request: httpx.Request) -> httpx.Response:
        if "streamGenerateContent" in str(request.url):
            sse = (
                'data: {"candidates":[{"content":{"parts":[{"text":"Internal reasoning","thought":true},{"text":"Final answer, sir."}]}}]}\n\n'
            )
            return httpx.Response(200, content=sse.encode("utf-8"))
        return httpx.Response(
            200,
            json={
                "candidates": [
                    {
                        "content": {
                            "parts": [
                                {"text": "Secret thought step", "thought": True},
                                {"text": "Clean REST reply, sir."},
                            ]
                        }
                    }
                ]
            },
        )

    with httpx.Client(transport=httpx.MockTransport(gemini_handler)) as gc:
        g_res = generate_gemini_rest(
            gc, "AIzaTestKey123", "gemini-2.5-flash", [Message(role=Role.USER, content="Hi")], voice_fast=True
        )
        assert g_res["content"] == "Clean REST reply, sir."

    async def _run_gemini_stream():
        async with httpx.AsyncClient(transport=httpx.MockTransport(gemini_handler)) as ac:
            out = []
            async for ch in stream_full_gemini_rest(
                ac, "AIzaTestKey123", "gemini-2.5-flash", [Message(role=Role.USER, content="Hi")], voice_fast=True
            ):
                if ch.content:
                    out.append(ch.content)
            return out

    assert asyncio.run(_run_gemini_stream()) == ["Final answer, sir."]
    g_payload = build_gemini_payload("sys", [{"role": "user", "parts": [{"text": "hi"}]}], 0.7, 220, thinking_budget=0)
    assert g_payload["generationConfig"]["thinkingConfig"]["thinkingBudget"] == 0

    # End-to-end /api/chat and /api/chat/stream strip split <thought> and meta-monologue completely
    captured_google_bodies = []

    def chat_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        captured_google_bodies.append(body)
        if body.get("stream") is True:
            sse = (
                'data: {"choices":[{"delta":{"content":"<tho"},"finish_reason":null}]}\n\n'
                'data: {"choices":[{"delta":{"content":"ught>Let me analyze this step by step.</thought>"},"finish_reason":null}]}\n\n'
                'data: {"choices":[{"delta":{"content":"The user is asking a test question. "},"finish_reason":null}]}\n\n'
                'data: {"choices":[{"delta":{"content":"As J.A.R.V.I.S., I should respond concisely. "},"finish_reason":null}]}\n\n'
                'data: {"choices":[{"delta":{"content":"Systems are green, sir."},"finish_reason":"stop"}]}\n\n'
                "data: [DONE]\n\n"
            )
            return httpx.Response(200, content=sse.encode("utf-8"))
        return httpx.Response(
            200,
            json={
                "model": body["model"],
                "choices": [
                    {
                        "message": {
                            "content": "<thought>Hidden</thought>\nThe user is asking 'hello'.\nAt your service, sir.",
                            "reasoning_content": "Internal secret chain of thought",
                        }
                    }
                ],
            },
        )

    save_persistent_config(
        openrouter_api_key="AIzaFakeGoogleStudioKey1234567890",
        active_model="gemini-2.5-flash",
    )
    agent = server._get_or_create_agent()
    engine = agent.engine
    client = TestClient(server.app)

    with patch.object(engine, "_rest_client", httpx.Client(transport=httpx.MockTransport(chat_handler))), patch.object(
        engine, "_get_async_rest_client", return_value=httpx.AsyncClient(transport=httpx.MockTransport(chat_handler))
    ):
        r_nonstream = client.post("/api/chat", json={"message": "Summarize orbital mechanics briefly.", "mode": "voice", "is_voice": True})
        assert r_nonstream.status_code == 200
        assert r_nonstream.json()["response"] == "At your service, sir."

        sres = client.post("/api/chat/stream", json={"message": "status check", "mode": "voice", "is_voice": True})
        assert sres.status_code == 200
        stream_events = [json.loads(line) for line in sres.text.splitlines() if line.strip()]

    emitted_tokens = "".join(e["text"] for e in stream_events if e.get("type") == "token")
    emitted_sentences = " ".join(e["text"] for e in stream_events if e.get("type") == "sentence")
    assert "thought" not in emitted_tokens.lower()
    assert "user is asking" not in emitted_tokens.lower()
    assert "Systems are green, sir." in emitted_tokens
    assert emitted_sentences == "Systems are green, sir."
    assert captured_google_bodies[0].get("reasoning_effort") == "none"


def test_stt_barge_in_fast_path_wake_priority_and_timeout(isolated_v269_env):
    """Verify /api/stt?barge_in=1 uses fast timeout and prioritizes Jarvis wake variants."""
    import io
    import struct
    import wave

    assert server._select_bilingual_transcript("جارویش", "hello", "auto") == "جارویش"
    assert server._select_bilingual_transcript("یا رویس بس کن", "yeah reese", "auto") == "یا رویس بس کن"
    assert server._select_bilingual_transcript("سلام", "jarves stop", "auto") == "jarves stop"

    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(16000)
        wf.writeframes(struct.pack("<1600h", *([500] * 1600)))
    wav_bytes = buf.getvalue()

    seen_timeouts = []

    async def fake_transcribe_async(data: bytes, requested_lang: str = "auto", timeout_s: float = 4.5) -> str:
        seen_timeouts.append(timeout_s)
        return "جارویس"

    client = TestClient(server.app)
    with patch.object(server, "_do_transcribe_async", side_effect=fake_transcribe_async):
        r_barge = client.post(
            "/api/stt?barge_in=1",
            content=wav_bytes,
            headers={"Content-Type": "audio/wav", "X-Barge-In": "true"},
        )
        r_norm = client.post(
            "/api/stt",
            content=wav_bytes,
            headers={"Content-Type": "audio/wav"},
        )

    assert r_barge.status_code == 200
    assert r_barge.json()["transcript"] == "جارویس"
    assert r_norm.status_code == 200
    assert seen_timeouts == [1.8, 4.5]


def test_v269_android_barge_in_architecture_contracts():
    """Verify v2.6.9-android dedicated live voice & manual barge-in contracts."""
    from pathlib import Path

    repo = Path(__file__).resolve().parents[1]
    pve = (repo / "android-app/app/src/main/java/com/sajjad/jarvis/ProVoiceEngine.kt").read_text(encoding="utf-8")
    svc = (repo / "android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt").read_text(encoding="utf-8")
    main = (repo / "android-app/app/src/main/java/com/sajjad/jarvis/MainActivity.kt").read_text(encoding="utf-8")
    hud = (repo / "android-app/app/src/main/java/com/sajjad/jarvis/JarvisOverlayManager.kt").read_text(encoding="utf-8")
    gradle = (repo / "android-app/app/build.gradle.kts").read_text(encoding="utf-8")

    assert 'versionName = "2.6.9"' in gradle
    assert "LockFreePcmRingBuffer" in pve
    assert "BARGE_IN_SLIDE_INTERVAL_MS = 350L" in pve
    assert "BARGE_IN_SNAPSHOT_MS = BARGE_IN_PRE_SPIKE_MS + BARGE_IN_POST_SPIKE_MS" in pve
    assert "BARGE_IN_TAIL_FLUSH_MS = 120L" in pve
    assert "BARGE_IN_STT_TIMEOUT_MS = 2000L" in pve
    assert "AudioSource.VOICE_COMMUNICATION" in pve
    assert "AcousticEchoCanceler" in pve
    assert "shouldUseSpeakingEchoCanceler" in pve
    assert "extractWavDataSize" in pve
    assert "fun isJarvisWakeWord" in pve
    assert "bargeInSttClient" in pve

    assert "fun executeAtomicBargeIn" in svc
    assert "VibrationEffect.createOneShot(35L" in svc
    assert "bargeInSttClient" in svc
    assert "service.executeAtomicBargeIn()" in main
    assert "service.executeAtomicBargeIn()" in hud
