# OpenJarvis v6.6.0 — Tolerant JSON Parser, Speech Firewall, Fast Vision & Single Pin

Branch: `feat/v6.6.0-json-parser-and-overlay-cleanup`
Commit: `d65f64d5`
Base commit: `df254f1c` (OpenJarvis v6.5.0 173/173 Green, versionCode 67)
Version: `6.6.0` (`versionCode = 68`)

## Apply on top of v6.5.0 (`df254f1c`)
```bash
git apply --check OpenJarvis-v6.6.0-JsonAndOverlayFix.patch
git apply OpenJarvis-v6.6.0-JsonAndOverlayFix.patch
```

## Included Files (8)
- `android-app/app/build.gradle.kts`
- `android-app/app/src/main/java/com/sajjad/jarvis/DirectLlmClient.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/DynamicIslandOverlay.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/JarvisOverlayManager.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/UnifiedAgentBrain.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/VisionEngine.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V660JsonParserAndOverlayTest.kt`
