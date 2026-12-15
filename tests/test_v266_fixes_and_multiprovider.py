"""Tests for v2.6.6-android: Default IP 31.57.63.41, Multi-Provider Live Discovery/Verification & Routing."""

from __future__ import annotations

import json
import os
from pathlib import Path
from unittest.mock import patch

import httpx
import pytest
from fastapi.testclient import TestClient

from openjarvis.core.env_config import save_persistent_config
from openjarvis.core.types import Message, Role
from openjarvis.engine import cloud_rest
from openjarvis.engine.cloud import CloudEngine
from openjarvis.web import server


REPO_ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def isolated_v266_env(tmp_path, monkeypatch):
    openjarvis_dir = tmp_path / ".openjarvis"
    openjarvis_dir.mkdir(parents=True, exist_ok=True)
    monkeypatch.setattr("openjarvis.core.env_config.OPENJARVIS_DIR", openjarvis_dir)
    monkeypatch.setattr("openjarvis.core.env_config.CONFIG_JSON_PATH", openjarvis_dir / "config.json")
    monkeypatch.setattr("openjarvis.core.env_config.get_candidate_env_paths", lambda: [openjarvis_dir / ".env"])
    monkeypatch.setattr("openjarvis.core.env_config._get_env_write_targets", lambda: [openjarvis_dir / ".env"])

    from openjarvis.memory_store import MemoryStore

    old_cached_agent = server._cached_agent
    old_cached_tools = server._cached_tools
    old_apps = list(server._device_apps)
    old_hist = list(server._conversation_history)
    old_mem_instance = MemoryStore._instance
    old_live_models = list(cloud_rest._OPENROUTER_LIVE_FREE_MODELS)
    old_live_ts = cloud_rest._OPENROUTER_LIVE_MODELS_TS
    old_live_fetched = cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED

    cloud_rest.clear_model_penalties()
    MemoryStore._instance = MemoryStore(db_path=tmp_path / "jarvis_memory.db")
    server._cached_agent = None
    server._cached_tools = None

    env_keys = (
        "OPENROUTER_API_KEY",
        "OPENAI_API_KEY",
        "OPENAI_BASE_URL",
        "GEMINI_API_KEY",
        "GOOGLE_API_KEY",
        "DEFAULT_MODEL",
        "OPENROUTER_MODEL",
        "GEMINI_MODEL",
        "ACTIVE_PROVIDER",
    )
    saved_env = {k: os.environ.get(k) for k in env_keys}
    for k in env_keys:
        os.environ.pop(k, None)

    try:
        yield openjarvis_dir
    finally:
        for k in env_keys:
            if saved_env[k] is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = saved_env[k]
        cloud_rest.clear_model_penalties()
        MemoryStore._instance = old_mem_instance
        cloud_rest._OPENROUTER_LIVE_FREE_MODELS = old_live_models
        cloud_rest._OPENROUTER_LIVE_MODELS_TS = old_live_ts
        cloud_rest._OPENROUTER_LIVE_MODELS_FETCHED = old_live_fetched
        server._cached_agent = old_cached_agent
        server._cached_tools = old_cached_tools
        server._device_apps = old_apps
        server._conversation_history.clear()
        server._conversation_history.extend(old_hist)


def test_detect_provider_strict_key_prefixes():
    assert cloud_rest.detect_provider("AIzaSyTestKey123456") == "google_ai_studio"
    assert cloud_rest.detect_provider("sk-or-v1-test123456") == "openrouter"
    assert cloud_rest.detect_provider("gsk_testgroqkey123456") == "groq"
    assert cloud_rest.detect_provider("xai-testkey123456") == "xai"
    assert cloud_rest.detect_provider("sk-proj-testkey123") == "openai"


def test_models_discovery_with_google_ai_studio_key_never_returns_openrouter_models(isolated_v266_env):
    """GET /api/models/free and POST /api/models/discover with AIza... query Google, probe candidates, zero :free leak."""
    seen_urls = []

    class MockGoogleDiscoveryClient:
        def __init__(self, *args, **kwargs):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def get(self, url, headers=None):
            seen_urls.append(("GET", str(url)))
            assert "generativelanguage.googleapis.com/v1beta/models" in str(url)
            assert "key=AIzaSyTestGoogleKey987654" in str(url)
            return httpx.Response(
                200,
                request=httpx.Request("GET", url),
                json={
                    "models": [
                        {
                            "name": "models/gemini-2.5-flash",
                            "displayName": "Gemini 2.5 Flash",
                            "supportedGenerationMethods": ["generateContent", "countTokens"],
                            "inputTokenLimit": 1048576,
                        },
                        {
                            "name": "models/text-embedding-004",
                            "displayName": "Text Embedding",
                            "supportedGenerationMethods": ["embedContent"],
                        },
                        {
                            "name": "models/gemini-2.0-flash",
                            "displayName": "Gemini 2.0 Flash",
                            "supportedGenerationMethods": ["generateContent"],
                            "inputTokenLimit": 1048576,
                        },
                        {
                            "name": "models/gemini-broken-preview",
                            "displayName": "Broken Preview",
                            "supportedGenerationMethods": ["generateContent"],
                            "inputTokenLimit": 32768,
                        },
                    ]
                },
            )

        def post(self, url, headers=None, json=None, timeout=None):
            seen_urls.append(("POST", str(url), (json or {}).get("model")))
            assert "generativelanguage.googleapis.com/v1beta/openai/chat/completions" in str(url)
            m = (json or {}).get("model")
            if m == "gemini-broken-preview":
                return httpx.Response(404, request=httpx.Request("POST", url), json={"error": {"message": "Not found"}})
            return httpx.Response(200, request=httpx.Request("POST", url), json={"choices": [{"message": {"content": "hi"}}]})

    client = TestClient(server.app)
    with patch("openjarvis.engine.cloud_rest.httpx.Client", MockGoogleDiscoveryClient):
        post_res = client.post(
            "/api/models/discover",
            headers={"X-OpenJarvis-Api-Key": "AIzaSyTestGoogleKey987654"},
            json={"api_key": "AIzaSyTestGoogleKey987654", "refresh": True},
        )
        get_res = client.get(
            "/api/models/free",
            headers={"X-OpenJarvis-Api-Key": "AIzaSyTestGoogleKey987654"},
        )

    for res in (post_res, get_res):
        assert res.status_code == 200
        d = res.json()
        assert d["status"] == "success"
        assert d["provider"] == "google_ai_studio"
        assert d["provider_label"] == "Google AI Studio"
        assert d["verified"] is True
        ids = [m["id"] for m in d["models"]]
        assert "gemini-2.5-flash" in ids
        assert "gemini-2.0-flash" in ids
        assert "text-embedding-004" not in ids
        assert "gemini-broken-preview" not in ids
        assert all(not mid.endswith(":free") for mid in ids), f"Leaked OpenRouter :free models: {ids}"
        assert any(m["id"] == "gemini-2.5-flash" and m["verified"] is True for m in d["models"])


def test_invalid_google_key_returns_clear_error_without_openrouter_fallback(isolated_v266_env):
    class MockBadGoogleClient:
        def __init__(self, *args, **kwargs):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def get(self, url, headers=None):
            return httpx.Response(
                400,
                request=httpx.Request("GET", url),
                json={"error": {"message": "API key not valid. Please pass a valid API key."}},
            )

    client = TestClient(server.app)
    with patch("openjarvis.engine.cloud_rest.httpx.Client", MockBadGoogleClient):
        res = client.post("/api/models/discover", json={"api_key": "AIzaSyInvalidKeyHere123"})

    assert res.status_code == 200
    d = res.json()
    assert d["status"] == "error"
    assert d["provider"] == "google_ai_studio"
    assert d["models"] == []
    assert "API key not valid" in (d.get("error") or "")


def test_google_and_groq_route_to_provider_openai_compat_endpoints(isolated_v266_env):
    """AIza... routes /api/chat, /api/chat/stream & /api/test-connection to Google OpenAI-compat; gsk_ routes to Groq."""
    seen_chat_requests = []

    def sync_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        seen_chat_requests.append((str(request.url), body.get("model"), request.headers.get("authorization")))
        return httpx.Response(
            200,
            json={"model": body.get("model"), "choices": [{"message": {"content": "Pong from provider, sir."}}]},
        )

    async def async_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        seen_chat_requests.append((str(request.url), body.get("model"), request.headers.get("authorization")))
        sse = 'data: {"choices":[{"delta":{"content":"Streaming Gemini response, sir."},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n'
        return httpx.Response(200, content=sse.encode("utf-8"), headers={"content-type": "text/event-stream"})

    # Direct cloud_rest check strips accidental ':free' for AIza and routes to Google OpenAI-compat
    with httpx.Client(transport=httpx.MockTransport(sync_handler)) as c:
        res_g = cloud_rest.generate_openai_compat_rest(
            client=c,
            base_url="https://openrouter.ai/api/v1",
            api_key="AIzaSyRouteCheck123456",
            model="gemini-2.5-flash:free",
            messages=[Message(role=Role.USER, content="hi")],
        )
    assert res_g["content"] == "Pong from provider, sir."
    assert seen_chat_requests[-1][0] == "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
    assert seen_chat_requests[-1][1] == "gemini-2.5-flash"

    # End-to-end /api/test-connection and /api/chat/stream with AIza... key
    client = TestClient(server.app)
    real_httpx_client = httpx.Client

    class MockSyncTestClient:
        def __init__(self, *args, **kwargs):
            pass

        def __enter__(self):
            return real_httpx_client(transport=httpx.MockTransport(sync_handler))

        def __exit__(self, *args):
            return False

    with patch("httpx.Client", MockSyncTestClient), patch("openjarvis.engine.cloud_rest.httpx.Client", MockSyncTestClient):
        tc_res = client.post(
            "/api/test-connection",
            json={
                "api_key": "AIzaSyLiveChatKey123456",
                "model": "gemini-2.5-flash:free",
                "save": True,
            },
        )
    assert tc_res.status_code == 200
    assert tc_res.json()["status"] == "success"
    assert tc_res.json()["provider"] == "google_ai_studio"
    assert seen_chat_requests[-1][0] == "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
    assert seen_chat_requests[-1][1] == "gemini-2.5-flash"

    # /api/chat and /api/chat/stream after saving AIza... key
    agent = server._get_or_create_agent()
    engine = agent.engine
    assert isinstance(engine, CloudEngine)
    with patch.object(engine, "_rest_client", httpx.Client(transport=httpx.MockTransport(sync_handler))):
        chat_res = client.post("/api/chat", json={"message": "Explain quantum tunneling briefly", "mode": "voice", "is_voice": True})
    assert chat_res.status_code == 200
    assert seen_chat_requests[-1][0] == "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"

    with patch.object(engine, "_get_async_rest_client", return_value=httpx.AsyncClient(transport=httpx.MockTransport(async_handler))):
        stream_res = client.post("/api/chat/stream", json={"message": "Explain photosynthesis", "mode": "voice", "is_voice": True})
    assert stream_res.status_code == 200
    assert "Streaming Gemini response, sir." in stream_res.text
    assert seen_chat_requests[-1][0] == "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"

    # Groq routing verification
    with patch("httpx.Client", MockSyncTestClient), patch("openjarvis.engine.cloud_rest.httpx.Client", MockSyncTestClient):
        groq_res = client.post(
            "/api/test-connection",
            json={
                "api_key": "gsk_TestGroqSecretKey123",
                "model": "llama-3.3-70b-versatile",
                "save": False,
            },
        )
    assert groq_res.status_code == 200
    assert groq_res.json()["provider"] == "groq"
    assert seen_chat_requests[-1][0] == "https://api.groq.com/openai/v1/chat/completions"
    assert seen_chat_requests[-1][1] == "llama-3.3-70b-versatile"


def test_v266_static_ip_and_overlay_contracts():
    """No deprecated 104.252.175.159 references remain, new default 31.57.63.41 is wired, and HUD close X is removed."""
    import re as _re
    gradle_text = (REPO_ROOT / "android-app" / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    m_vc = _re.search(r"versionCode\s*=\s*(\d+)", gradle_text)
    assert m_vc is not None and int(m_vc.group(1)) >= 38
    assert 'versionName = "2.6.' in gradle_text

    server_cfg_text = (REPO_ROOT / "android-app" / "app" / "src" / "main" / "java" / "com" / "sajjad" / "jarvis" / "ServerConfig.kt").read_text(encoding="utf-8")
    assert "http://31.57.63.41:8765" in server_cfg_text

    overlay_text = (REPO_ROOT / "android-app" / "app" / "src" / "main" / "java" / "com" / "sajjad" / "jarvis" / "JarvisOverlayManager.kt").read_text(encoding="utf-8")
    assert "Dismiss HUD" not in overlay_text
    assert 'text = "✕"' not in overlay_text
    assert "detachWindowImmediateInternal()" in overlay_text
    assert "masterOverlayEnabled" in overlay_text

    for kt_file in (REPO_ROOT / "android-app" / "app" / "src" / "main").rglob("*.kt"):
        if kt_file.name == "ServerConfig.kt":
            continue
        assert "104.252.175.159" not in kt_file.read_text(encoding="utf-8"), f"Old IP still in {kt_file}"
