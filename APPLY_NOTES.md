# OpenJarvis v6.5.0 — 173/173 Green

Branch: `feat/v6.5.0-real-voice-routing-fix`
Commit: `df254f1c`
Base commit: `06ffdf46` (OpenJarvis v6.4.0, versionCode 66)
Version: `6.5.0` (`versionCode = 67`)

## Test Fixes
- `UltimateV400Test.kt:104-108`: updated `resolveSilenceLengthMs` expectations `3000L` -> `3500L` and `MIN_SPEECH_LENGTH_MS` `1500L` -> `2000L`.
- `V600RedesignTest.kt:96,98`: updated `PERSIAN_COMPLETE_SILENCE_MS` `3000L` -> `3500L` and `MIN_SPEECH_LENGTH_MS` `1500L` -> `2000L`.

## Apply on top of v6.4.0 (`06ffdf46`)
```bash
git apply --check OpenJarvis-v6.5.0-173Green.patch
git apply OpenJarvis-v6.5.0-173Green.patch
```

## Included Files (9)
- `android-app/app/build.gradle.kts`
- `android-app/app/src/main/java/com/sajjad/jarvis/DynamicIslandOverlay.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/NativeSpeechRecognizerManager.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/UnifiedAgentBrain.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/UltimateV400Test.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V500Phase1Test.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V600RedesignTest.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V650RealRoutingAndMicTest.kt`
