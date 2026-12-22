# OpenJarvis v6.4.0 — Visible Sticker Pilot & Fixed Connection Test

- Branch: `feat/v6.4.0-sticker-pilot`
- Commit: `06ffdf46`
- Base: `929c6fbe` (`v6.3.0`)
- App Version: `versionCode = 66`, `versionName = "6.4.0"`

## Apply on top of `929c6fbe`
```bash
git checkout 929c6fbe
git checkout -b feat/v6.4.0-sticker-pilot
git apply --binary OpenJarvis-v6.4.0-StickerPilot.patch
```

## What Changed in v6.4.0
1. **Fixed `⚡ Test AI Connection` Result Display (`MainActivity.kt`, `DirectLlmClient.kt`)**: Added persistent result card directly underneath the button showing `OK 200`, `COOLDOWN 429`, `ERROR 401/403/404`, or `OFFLINE`, plus exact provider, model, latency ms, short reply/raw error, and `Fallback ready: <provider> · <model>` when another healthy key exists in `ApiKeyPool`.
2. **Visible Expressive Floating Sticker Buddy (`StickerPilotOverlay.kt`, `JarvisHubSheet.kt`, `JarvisVoiceService.kt`)**: Pure-Canvas mascot (`Paint.Cap.ROUND` only, `IMPORTANT_FOR_ACCESSIBILITY_NO`) with expressive animated eyes/mouth/antenna, curved Bezier arc gliding, impact ripple, compact live speech bubble, drag-to-move, tap-to-act callback, and `Sticker Pilot: Visible` toggle (default ON).
3. **Narration & Submit Flow (`UnifiedAgentBrain.kt`)**: Wired `LOOKING`/`THINKING`/`TAPPING`/`TYPING`/`SCROLLING`/`DONE`/`429 -> Switching key` updates into `StickerPilotOverlay`, and added `submit`/`enter` support on `type` actions.
4. **Tests (`V640StickerPilotTest.kt`)**: Pure-JVM tests for bubble formatting, Bezier arc curve, connection test summary formatting + fallback label, and `type` + `press_enter` parsing.
