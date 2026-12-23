# OpenJarvis v7.0.0 (Final) — StickerPilot Removed, Bare Wake Interrupt, Echo Shield & Hard Stop

- **Branch**: `feat/v7.0.0-echo-shield-stop-and-speed`
- **Base commit**: `b5778e3f` (`v6.9.1`)
- **Head commit**: `a2b6f427` (`versionCode = 75`, `versionName = "7.0.0"`)
- **Do NOT push automatically** — apply locally or via `git apply`.

## Apply
```bash
git checkout b5778e3f
git checkout -b feat/v7.0.0-echo-shield-stop-and-speed
git apply OpenJarvis-v7.0.0-EchoShieldAndStop.patch
```

## Included Changes
1. **Completely removed `StickerPilotOverlay` from UI/screen**: stripped all calls from `JarvisVoiceService.kt` and `UnifiedAgentBrain.kt`, removed the toggle from `JarvisHubSheet.kt`, and hardcoded `StickerPilotOverlay.setState`/`glideTo`/`show`/`ensureAttached` as no-ops (preserving pure-JVM math helpers only so all historical unit tests remain 100% green).
2. **Bare wake word `"Jarvis"` / `"هی جارویس"` interrupts & re-listens immediately**: aborts any active `Job` + cancels in-flight HTTP + stops TTS + transitions `DynamicIslandOverlay` directly to `LISTENING` + triggers `nativeSpeechRecognizer?.triggerTapToTalk()`.
3. **Self-echo shield**: `BargeInController.isLikelySelfEcho(...)`, `650ms` post-TTS cooldown, short 1-time `"Opened <app>."` confirmation.
4. **Instant hard stop**: `BargeInController.isHardStopCommand(...)` + `executeHardStop(...)` + `UnifiedAgentBrain.abortRequested`.
5. **Auto-tap Send + zero-token `OpenComments` + `1400L`/`1200L`/`900L` silence thresholds** (all 100% universal & app-agnostic).
