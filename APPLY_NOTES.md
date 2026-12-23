# OpenJarvis v6.6.1 — Fix `✓ null` Bug & No 12-Step Cap

Branch: `feat/v6.6.1-fix-null-action-bug`
Commit: `87a6ab2b`
Base commit: `1358afa9` (OpenJarvis v6.6.0 v2, versionCode 68)
Version: `6.6.1` (`versionCode = 69`)

## Changes
- Removed the artificial `12`-step cap (`MAX_STEPS = 0` = uncapped `while` loop; stops on `done == true`, user cancel/barge-in, network loss, or `MAX_CONSECUTIVE_STALLS = 5` consecutive identical failures).
- Includes all v6.6.1 null-action / `launchApp` alias / human-status / StickerPilot fixes.
- Aligned `V610TrueAgentTest.kt`, `V620DualModeVisionTest.kt`, and added test coverage in `V661NullActionFixTest.kt`.

## Apply on top of v6.6.0 (`1358afa9`)
```bash
git apply --check OpenJarvis-v6.6.1-FixNullAction-NoStepCap.patch
git apply OpenJarvis-v6.6.1-FixNullAction-NoStepCap.patch
```

## Included Files (7)
- `android-app/app/build.gradle.kts`
- `android-app/app/src/main/java/com/sajjad/jarvis/DynamicIslandOverlay.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/UnifiedAgentBrain.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V610TrueAgentTest.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V620DualModeVisionTest.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V661NullActionFixTest.kt`
