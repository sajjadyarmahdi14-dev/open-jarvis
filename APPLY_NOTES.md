# OpenJarvis v6.2.0 — Dual-Mode Routing & Always-On Pixel Vision

- Branch: `feat/v6.2.0-dual-mode-vision`
- Commit: `9b841dea`
- Base: `v6.1.1-testfix` (`b12e9fb3`)
- App Version: `versionCode = 64`, `versionName = "6.2.0"`

## Apply on top of `b12e9fb3`
```bash
git checkout b12e9fb3
git checkout -b feat/v6.2.0-dual-mode-vision
git apply --binary OpenJarvis-v6.2.0-DualMode-Vision.patch
```

## What Changed in v6.2.0
1. **Strict Dual-Mode Routing (`NetworkMonitor.kt`, `JarvisVoiceService.kt`, `MainActivity.kt`)**:
   - Checks `NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_VALIDATED` + healthy configured API key (`ApiKeyPool.hasHealthyKey()` or direct BYOK key).
   - **ONLINE (`ONLINE · LIVE SCREEN`)**: Completely bypasses `LocalCommandRouter` — every utterance goes straight to `UnifiedAgentBrain.runAutonomousGoalLoop(...)` with zero regex hijack.
   - **OFFLINE (`OFFLINE · LOCAL`)**: Uses `LocalCommandRouter` only as an offline fallback (including graceful single-command fallback on mid-flight network drop).
2. **Always-On Screen Awareness & Pixel Vision (`UnifiedAgentBrain.kt`, `JarvisAccessibilityService.kt`, `DirectLlmClient.kt`)**:
   - Automatically attaches API 30+ `AccessibilityService.takeScreenshot()` JPEG (resized, zero MediaProjection prompt) whenever `< 8` nodes, visual apps (camera/gallery/instagram/youtube/editors/games), or visual goals appear — no need to say "look at my screen".
   - Calls `DirectLlmClient.completeVisionJson(..., allowTextOnlyFallback = true)` with automatic text-only retry if a model rejects images.
   - Raised `MAX_STEPS = 12` and added universal actions: `tap_label`, `long_press`, `double_tap`, `swipe`, `scroll`, `drag`, `type` (clipboard paste fallback), `recents`, `wait`, `done`.
3. **Model Filtering (`DirectLlmClient.kt`)**:
   - Strictly excludes non-chat models (`lyria`, `tts`, `embed`, `embedding`, `whisper`, `veo`, `imagen`, `image-`, `-image`, `video`, `audio`, `music`, `realtime`, `transcribe`, `moderation`, `aqa`).
   - Ranks fast chat/vision models (`gemma-4`, `gemini-2.5-flash`, `gemini-2.0-flash`, `gemini-1.5-flash`, `gemini`) first.
4. **Tests & Invariants (`V620DualModeVisionTest.kt`, `AndroidManifest.xml`)**:
   - Removed legacy `package="com.sajjad.jarvis"` from `AndroidManifest.xml` (Gradle `namespace` already set).
   - Added pure-JVM tests for dual-mode routing, network-drop fallback, model filtering/ranking, auto Pixel Vision triggers, universal actions, `MAX_STEPS = 12`, and `ApiKeyPool.hasHealthyKey()`.
