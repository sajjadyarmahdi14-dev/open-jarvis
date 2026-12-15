"""Tests for v2.6.7-android: Google AI Studio priority over OPENROUTER_API_KEY, Overlay detach & Android TTS fallback."""

from __future__ import annotations

import os
from pathlib import Path
from unittest.mock import patch

import httpx
import pytest
from fastapi.testclient import TestClient

from openjarvis.engine import cloud_rest
from openjarvis.web import server


REPO_ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def isolated_v267_env(tmp_path, monkeypatch):
    openjarvis_dir = tmp_path / ".openjarvis"
    openjarvis_dir.mkdir(parents=True, exist_ok=True)
    monkeypatch.setattr("openjarvis.core.env_config.OPENJARVIS_DIR", openjarvis_dir)
    monkeypatch.setattr("openjarvis.core.env_config.CONFIG_JSON_PATH", openjarvis_dir / "config.json")
    monkeypatch.setattr("openjarvis.core.env_config.get_candidate_env_paths", lambda: [openjarvis_dir / ".env"])
    monkeypatch.setattr("openjarvis.core.env_config._get_env_write_targets", lambda: [openjarvis_dir / ".env"])

    from openjarvis.memory_store import MemoryStore

    old_cached_agent = server._cached_agent
    old_cached_tools = server._cached_tools
    old_mem_instance = MemoryStore._instance

    cloud_rest.clear_model_penalties()
    MemoryStore._instance = MemoryStore(db_path=tmp_path / "jarvis_memory.db")
    server._cached_agent = None
    server._cached_tools = None

    env_keys = (
        "OPENROUTER_API_KEY",
        "OPENAI_API_KEY",
        "GEMINI_API_KEY",
        "ACTIVE_PROVIDER",
        "DEFAULT_MODEL",
    )
    saved_env = {k: os.environ.get(k) for k in env_keys}
    os.environ["OPENROUTER_API_KEY"] = "sk-or-v1-env-should-be-overridden-999"
    os.environ["ACTIVE_PROVIDER"] = "openrouter"
    os.environ.pop("GEMINI_API_KEY", None)
    os.environ.pop("OPENAI_API_KEY", None)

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
        server._cached_agent = old_cached_agent
        server._cached_tools = old_cached_tools


def test_discovery_header_aiza_overrides_openrouter_env_and_never_returns_openrouter_models(isolated_v267_env):
    """Even with OPENROUTER_API_KEY & ACTIVE_PROVIDER=openrouter in .env, X-OpenJarvis-Api-Key: AIza... strictly uses Google."""
    requested_urls = []

    class FakeResp:
        def __init__(self, code: int, payload: dict):
            self.status_code = code
            self._payload = payload
            self.text = str(payload)

        def json(self):
            return self._payload

    class FakeClient:
        def __init__(self, *args, **kwargs):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def get(self, url, headers=None):
            requested_urls.append(str(url))
            assert "generativelanguage.googleapis.com" in str(url), f"Unexpected OpenRouter leak URL: {url}"
            return FakeResp(
                200,
                {
                    "models": [
                        {
                            "name": "models/gemini-2.5-flash",
                            "displayName": "Gemini 2.5 Flash",
                            "supportedGenerationMethods": ["generateContent"],
                            "inputTokenLimit": 1048576,
                        },
                        {
                            "name": "models/gemini-2.5-flash-lite",
                            "displayName": "Gemini 2.5 Flash-Lite",
                            "supportedGenerationMethods": ["generateContent"],
                            "inputTokenLimit": 1048576,
                        },
                    ]
                },
            )

        def post(self, url, json=None, headers=None):
            requested_urls.append(str(url))
            assert "generativelanguage.googleapis.com" in str(url)
            return FakeResp(200, {"choices": [{"message": {"content": "ok"}}]})

    client = TestClient(server.app)
    with patch.object(httpx, "Client", FakeClient):
        for method, path, kwargs in [
            ("POST", "/api/models/discover", {"json": {"refresh": True, "verify": True}}),
            ("GET", "/api/models/free", {}),
        ]:
            resp = client.request(
                method,
                path,
                headers={"X-OpenJarvis-Api-Key": "AIzaSyTestOverrideKey12345"},
                **kwargs,
            )
            assert resp.status_code == 200
            data = resp.json()
            assert data["provider"] == "google_ai_studio"
            assert data["provider_label"] == "Google AI Studio"
            ids = [m["id"] for m in data["models"]]
            assert "gemini-2.5-flash" in ids
            assert not any(mid.endswith(":free") or "openrouter" in mid for mid in ids)

    assert len(requested_urls) >= 2
    assert not any("openrouter.ai" in u for u in requested_urls)


def test_discovery_explicit_google_provider_with_openrouter_env_never_leaks_openrouter(isolated_v267_env):
    """If provider=google_ai_studio header/param is given with no request key, NEVER pick OPENROUTER_API_KEY."""
    client = TestClient(server.app)
    resp = client.post(
        "/api/models/discover",
        headers={"X-OpenJarvis-Provider": "google_ai_studio"},
        json={"api_key": "", "provider": "google_ai_studio", "verify": False},
    )
    assert resp.status_code == 200
    data = resp.json()
    assert data["provider"] == "google_ai_studio"
    assert data["models"] == []


def test_android_v267_contracts_background_overlay_and_fallback():
    overlay_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/JarvisOverlayManager.kt").read_text(
        encoding="utf-8"
    )
    assert 'const val PREFS_NAME = "jarvis_settings"' in overlay_kt
    assert 'const val PREF_OVERLAY_ENABLED = "overlay_enabled"' in overlay_kt
    assert "const val ACTION_OVERLAY_CONFIG_CHANGED" in overlay_kt
    assert "fun attach()" in overlay_kt
    assert "fun show()" in overlay_kt
    assert "fun onBackgrounded()" in overlay_kt
    assert "fun detachImmediate()" in overlay_kt
    assert "windowManager?.removeViewImmediate(view)" in overlay_kt
    assert "overlayView = null" in overlay_kt

    main_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/MainActivity.kt").read_text(
        encoding="utf-8"
    )
    assert "override fun onStop()" in main_kt
    assert ".onBackgrounded()" in main_kt

    engine_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/ProVoiceEngine.kt").read_text(
        encoding="utf-8"
    )
    assert "ACTIVE_CONV_WINDOW_MS = 8000L" in engine_kt

    service_kt = (REPO_ROOT / "android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt").read_text(
        encoding="utf-8"
    )
    assert "TTS fallback: VPS /api/tts" in service_kt
    assert "en-GB-RyanNeural" in service_kt
    assert '"Yes, sir?"' in service_kt
    assert '"بله قربان؟"' in service_kt

    gradle_kts = (REPO_ROOT / "android-app/app/build.gradle.kts").read_text(encoding="utf-8")
    assert "versionCode = 39" in gradle_kts
    assert 'versionName = "2.6.7"' in gradle_kts
