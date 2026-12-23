# OpenJarvis v6.6.0 (JsonAndOverlayFix v2)

Branch: `feat/v6.6.0-json-parser-and-overlay-cleanup`
Commit: `1358afa9`
Base commit: `df254f1c` (OpenJarvis v6.5.0 173/173 Green, versionCode 67)
Version: `6.6.0` (`versionCode = 68`)

## Fix in v2
- Fixed unescaped quote literals in `UnifiedAgentBrain.kt` lines `79` and `100` (`.replace("\"", """)`).

## Apply on top of v6.5.0 (`df254f1c`)
```bash
git apply --check OpenJarvis-v6.6.0-JsonAndOverlayFix-v2.patch
git apply OpenJarvis-v6.6.0-JsonAndOverlayFix-v2.patch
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
