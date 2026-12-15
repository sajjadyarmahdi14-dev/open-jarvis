"""Tests for v2.6.5-android: TTS Sentence Coalescing, Vision/Chat Action Prompts, Wake Locks & Barge-In Contracts."""

from __future__ import annotations

import json
import re
import time
from pathlib import Path
from unittest.mock import patch

import httpx
import pytest
from fastapi.testclient import TestClient

from openjarvis.core.env_config import save_persistent_config
from openjarvis.engine._stubs import StreamChunk
from openjarvis.engine.cloud import CloudEngine
from openjarvis.web import server


REPO_ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def isolated_v265_env(tmp_path, monkeypatch):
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
    from openjarvis.engine import cloud_rest

    old_cached_agent = server._cached_agent
    old_cached_tools = server._cached_tools
    old_apps = list(server._device_apps)
    old_hist = list(server._conversation_history)
    old_mem_instance = MemoryStore._instance
    old_live_models = list(cloud_rest._OPENROUTER_LIVE_FREE_MODELS)
    old_live_ts = cloud_rest._OPENROUTER_LIVE_MODELS_TS
    old_live_fetched = cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED

    cloud_rest._OPENROUTER_LIVE_FREE_MODELS = ["google/gemma-3-27b-it:free"]
    cloud_rest._OPENROUTER_LIVE_MODELS_TS = time.monotonic() + 9999
    cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED = True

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
    cloud_rest._OPENROUTER_LIVE_FREE_MODELS = old_live_models
    cloud_rest._OPENROUTER_LIVE_MODELS_TS = old_live_ts
    cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED = old_live_fetched
    server._cached_agent = old_cached_agent
    server._cached_tools = old_cached_tools
    server._device_apps = old_apps
    server._conversation_history.clear()
    server._conversation_history.extend(old_hist)


def test_coalesce_tts_chunks_prevents_tiny_numbered_fragments():
    """Fragments like 'One.', '1.', 'Step 1:' MUST be merged/stripped and NEVER emitted as tiny standalone TTS sentences."""
    # Direct helper check
    chunks = server._split_and_coalesce_tts_sentences(
        "One. Open your Settings menu right now. 2. Tap on Battery Optimization and allow Jarvis. Step 3: Enjoy uninterrupted listening."
    )
    assert len(chunks) >= 1
    for c in chunks:
        assert not re.match(r"^(?:one|two|three|\d+|step\s*\d+)[.:)]*$", c.strip(), re.I), f"Tiny stub leaked: {c}"
        assert len(c) >= 35 or len(chunks) == 1, f"Tiny fragment emitted separately: {c}"

    # Short complete reply stays 1 single unit without fragmentation
    short_chunks = server._split_and_coalesce_tts_sentences("One. Check Wi-Fi. Done.")
    assert len(short_chunks) == 1
    assert "Check Wi-Fi" in short_chunks[0]


def test_chat_stream_never_emits_standalone_one_or_numbered_tts_sentences(isolated_v265_env):
    """Streaming /api/chat/stream must coalesce 'One.' / '1.' into the following clause before emitting sentence events."""
    save_persistent_config(
        openrouter_api_key="sk-or-v1-test-coalesce-key-1234567890",
        active_model="recursive/flint-v1.0:free",
    )
    agent = server._get_or_create_agent()
    engine = agent.engine

    async def fake_stream_full(*args, **kwargs):
        yield StreamChunk(content="One. ")
        yield StreamChunk(content="Open Telegram and locate the chat. ")
        yield StreamChunk(content="2. ")
        yield StreamChunk(content="Tap the input box so you can type your message quickly.")
        yield StreamChunk(content=" Thank you.", finish_reason="stop")

    client = TestClient(server.app)
    with patch.object(engine, "stream_full", side_effect=fake_stream_full):
        res = client.post(
            "/api/chat/stream",
            json={"message": "How do I check my messages?", "mode": "voice", "is_voice": True},
        )
    assert res.status_code == 200
    events = [json.loads(ln) for ln in res.text.splitlines() if ln.strip()]
    sentences = [e["text"] for e in events if e.get("type") == "sentence"]
    assert len(sentences) >= 1
    assert all(s.strip().lower() not in {"one.", "1.", "2.", "two."} for s in sentences)
    assert "Open Telegram and locate the chat." in " ".join(sentences)


def test_action_capable_chat_and_vision_prompts_and_vision_actions(isolated_v265_env):
    """Both chat/stream & vision/live prompts must explicitly enable Android actions & forbid 'cannot type' refusals."""
    captured_chat_prompts = []
    captured_vision_payloads = []

    def chat_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        captured_chat_prompts.append(body["messages"][0]["content"])
        return httpx.Response(
            200,
            json={"model": body["model"], "choices": [{"message": {"content": "Typing that now, sir. [ACTION:type_text|text=On my way|auto_send=true]"}}]},
        )

    async def vision_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        captured_vision_payloads.append(body)
        return httpx.Response(
            200,
            json={
                "choices": [
                    {
                        "message": {
                            "content": "Sending your reply now, sir. [ACTION:type_text|text=Hello boss|auto_send=true]"
                        }
                    }
                ]
            },
        )

    save_persistent_config(
        openrouter_api_key="sk-or-v1-test-vision-action-123456789",
        active_model="google/gemma-3-27b-it:free",
    )
    agent = server._get_or_create_agent()
    engine = agent.engine
    assert isinstance(engine, CloudEngine)

    client = TestClient(server.app)
    with patch.object(engine, "_rest_client", httpx.Client(transport=httpx.MockTransport(chat_handler))):
        chat_res = client.post(
            "/api/chat",
            json={"message": "Type hello for me", "mode": "voice", "is_voice": True},
        )
    assert chat_res.status_code == 200
    assert any(a.get("type") == "type_text" and a.get("text") == "On my way" for a in chat_res.json().get("client_actions", []))
    assert "[ACTION:" not in chat_res.json()["response"]

    chat_sys = captured_chat_prompts[0]
    assert len(chat_sys) < 1400
    assert "NEVER say 'I cannot type'" in chat_sys
    assert "send_messenger" in chat_sys and "operate_device_ui" in chat_sys and "type_text" in chat_sys

    # Test /api/vision/live system instruction & action extraction
    fake_async_client = httpx.AsyncClient(transport=httpx.MockTransport(vision_handler))
    with patch("openjarvis.engine.cloud_rest._select_live_vision_candidates", return_value=["google/gemma-3-27b-it:free"]), \
         patch("openjarvis.engine.cloud_rest.httpx.AsyncClient", return_value=fake_async_client):
        vis_res = client.post(
            "/api/vision/live",
            json={
                "session_id": "vis_test_1",
                "current_frame_base64": "dGVzdA==",
                "prompt": "Type Hello boss and hit send on screen",
                "foreground_app": "org.telegram.messenger",
                "ui_text_context": "EditText: Message | Button: Send",
            },
        )
    assert vis_res.status_code == 200
    v_data = vis_res.json()
    assert "[ACTION:" not in v_data["response"]
    assert any(a.get("type") == "type_text" and a.get("text") == "Hello boss" for a in v_data.get("client_actions", []))

    assert len(captured_vision_payloads) == 1
    vision_sys = captured_vision_payloads[0]["messages"][0]["content"]
    assert "operate_device_ui" in vision_sys
    assert "type_text" in vision_sys
    assert "NEVER claim 'I cannot type'" in vision_sys


def test_android_v265_static_contracts():
    """Verify v2.6.5 Gradle bump, wake locks, zero-PCM recovery, parallel TTS prefetch, and live Jarvis barge-in."""
    gradle_kts = (REPO_ROOT / "android-app/app/build.gradle.kts").read_text(encoding="utf-8")
    assert "versionCode = 37" in gradle_kts
    assert 'versionName = "2.6.5"' in gradle_kts

    manifest_xml = (REPO_ROOT / "android-app/app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    assert "android.permission.WAKE_LOCK" in manifest_xml
    assert "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" in manifest_xml

    pve_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/ProVoiceEngine.kt").read_text(encoding="utf-8")
    assert "STANDBY_SILENCE_CUTOFF_MS = 420L" in pve_kt
    assert "ACTIVE_CONV_SILENCE_CUTOFF_MS = 650L" in pve_kt
    assert "ZeroPcmWatchdog" in pve_kt
    assert "SpeakingBargeInMonitor" in pve_kt
    assert "parseBargeInWakeTranscript" in pve_kt
    assert "containsSelfEchoWakeLiteral" in pve_kt

    svc_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt").read_text(encoding="utf-8")
    assert "OpenJarvis::VoiceEngineWakeLock" in svc_kt
    assert "OpenJarvis::VoiceEngineWifiLock" in svc_kt
    assert "ACTION_SCREEN_OFF" in svc_kt
    assert "SpeechPrefetchPipeline" in svc_kt
    assert "handleLiveWakeBargeIn" in svc_kt

    main_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/MainActivity.kt").read_text(encoding="utf-8")
    assert "Fix Screen-Off Listening (Disable Battery Optimization)" in main_kt
    assert "Allow Voice Barge-In ('Jarvis' Interrupts Speech)" in main_kt
