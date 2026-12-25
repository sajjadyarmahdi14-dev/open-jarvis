# OpenJarvis v8.5.0 — Send Button & Wake-Word Sensitivity Fix

- **Branch:** `fix/v8.5.0-send-button-and-wake-sensitivity`
- **Base commit:** `9c4c6b8a` (v8.4.0)
- **Head commit:** `9f54f2e2`
- **Version:** `versionCode = 83`, `versionName = "8.5.0"`

## Root Causes Fixed
1. **Send Button (`findAndClickSubmitNode` / `computeSendButtonPoint` / `submitAndVerify`):**
   - `findAndClickSubmitNode` used bare `rootInActiveWindow` instead of `getForegroundAppRoot()` and returned `true` immediately after `ACTION_CLICK` without falling back to a real coordinate gesture.
   - `computeSendButtonPoint` now clamps LTR taps strictly inside `[0.85 * sw, 0.96 * sw]` (default `0.915 * sw`) and RTL inside `[0.04 * sw, 0.15 * sw]` (default `0.085 * sw`) at `inputRect.centerY()`.
   - `submitAndVerify` now runs: labeled Send node (`ACTION_CLICK` → gesture) → same-row Send icon (`ACTION_CLICK` → gesture) → right-edge gesture → `ACTION_IME_ENTER` → RTL left-edge gesture.
   - Expanded `isStandaloneSendCommand` with `"send now"`, `"send message"`, `"ارسالش کن"`, and added `resetDuplicateGuardState()` on every fresh command so `"send it"` is never blocked by `"Already tried that — stopping."`.
2. **Wake-Word Deafness (`ProVoiceEngine.kt`, `JarvisVoiceService.kt`, `BargeInController.kt`):**
   - Lowered `ambientNoiseFloor` (`180.0` → `120.0`) and RMS multiplier (`1.8` → `1.45`) in `JarvisVoiceService.kt`.
   - Lowered `computeVadOnsetThreshold` to `maxOf(floor * 1.18 + 38.0, 78.0)` (quiet) and `maxOf(floor * 1.35 + 80.0, 185.0)` (music).
   - Trimmed `POST_SPEECH_COOLDOWN_MS` (`160L` → `100L`) and `POST_TTS_ECHO_COOLDOWN_MS` (`650L` → `300L`).
   - Added `"jarviss"`, `"jarv"`, `"jarvs"`, `"harvis"`, `"جاروئیس"` to fuzzy wake matching and leading wake prefixes.
3. **Screen-Off / Locked Execution (Verified Intact):**
   - `AndroidManifest.xml` declares `foregroundServiceType="microphone|mediaPlayback|mediaProjection"`, `JarvisVoiceService` starts with `FOREGROUND_SERVICE_TYPE_MICROPHONE` and bounded 10m `PARTIAL_WAKE_LOCK`, `ProVoiceEngine` verifies `AudioRecord` 500ms after `SCREEN_OFF` with `ZeroPcmWatchdog` recovery, and `ActionDispatcher` keeps non-screen commands running cleanly without waking the screen.

## Apply Patch
```bash
git checkout 9c4c6b8a
git apply OpenJarvis-v8.5.0-SendAndWakeFix.patch
```
