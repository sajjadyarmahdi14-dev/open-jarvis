# OpenJarvis v8.6.0 — Deep Audit & On-Device Diagnostics

- **Branch:** `feat/v8.6.0-deep-audit-and-diagnostics`
- **Base commit:** `1eb928c1` (v8.5.0 245Green)
- **Head commit:** `7506bd3d`
- **Version:** `versionCode = 84`, `versionName = "8.6.0"`

## Deep Call-Graph Blockers Uncovered & Fixed
1. **AudioSource Priority (`ProVoiceEngine.kt`):** Previously tried `MIC` before `VOICE_RECOGNITION` in `STANDBY`/`ACTIVE_CONVERSATION`. Now tries `VOICE_RECOGNITION` first (falling back to `MIC`) so Xiaomi HyperOS doesn't aggressively squash/zero screen-off audio.
2. **Silent Wake-Word STT Failures (`ProVoiceEngine.kt`):** Every wake-word utterance is sent to `transcribeAudio(serverUrl, wavBytes)`. When STT fails/times out/returns empty, diagnostics were previously suppressed. Now logs exact `[MIC]`, `[WAKE]`, and `[TIME]` lines.
3. **Silent Echo-Shield Drops (`JarvisVoiceService.kt`):** Echo-shield/speaking/cooldown drops now emit `[WAKE] dropped reason=...` instead of vanishing silently.
4. **Multi-Window Send Fallback (`JarvisAccessibilityService.kt` + `UnifiedAgentBrain.kt`):** Added `getAllAppRoots()` fallback in `findSubmitNodeBounds` and `findSameRowSendIconBounds`, plus complete `[SEND]` tracing (`cmd`, `input`, `textLen`, `node`, `icon`, `gesture`, `ime`, `verified`).
5. **On-Device Diagnostic Ring Buffer (`JarvisDiagnostics.kt` + `JarvisHubSheet.kt`):** Thread-safe 200-entry timestamped ring buffer with automatic secret redaction (`AIza...`, `sk-...`, `gsk_...`, `Bearer ...`) and a single **"Copy Diagnostics"** button inside `JarvisHubSheet.kt`.

## Apply Patch
```bash
git checkout 1eb928c1
git apply OpenJarvis-v8.6.0-DeepAuditAndDiag.patch
```
