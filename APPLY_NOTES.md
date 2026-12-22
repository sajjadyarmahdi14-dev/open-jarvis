# OpenJarvis v6.5.0 — Real Voice Routing, Tag Sanitization & Patient Mic

Branch: `feat/v6.5.0-real-voice-routing-fix`
Base commit: `06ffdf46` (OpenJarvis v6.4.0, versionCode 66)
Version: `6.5.0` (`versionCode = 67`)

## Apply on top of v6.4.0 (`06ffdf46`)
```bash
git apply --check OpenJarvis-v6.5.0-RealFix.patch
git apply OpenJarvis-v6.5.0-RealFix.patch
```

## Included Files (8)
- `android-app/app/build.gradle.kts`
- `android-app/app/src/main/java/com/sajjad/jarvis/DynamicIslandOverlay.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/NativeSpeechRecognizerManager.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/UnifiedAgentBrain.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V500Phase1Test.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V600RedesignTest.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V650RealRoutingAndMicTest.kt`
