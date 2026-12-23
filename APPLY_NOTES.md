# OpenJarvis v6.7.1 — 193/193 Green

Branch: `feat/v6.7.1-fast-open-and-real-error`
Commit: `6f73c759`
Base commit: `e4ae5ef8` (OpenJarvis v6.7.0, versionCode 70)
Version: `6.7.1` (`versionCode = 71`)

## Fix in 193Green
- `UnifiedAgentBrain.normalizeAppAlias(...)` now capitalizes the first letter of non-alias app names so `"open camera"` / `"open camera then swipe to video"` return `"Camera"` (fixes `V671FastOpenAndRealErrorTest.kt:19` and `:42`, plus polishes `"Opening Camera..."` / `"Opened Camera"` UI labels).

## Apply on top of v6.7.0 (`e4ae5ef8`)
```bash
git apply --check OpenJarvis-v6.7.1-193Green.patch
git apply OpenJarvis-v6.7.1-193Green.patch
```

## Included Files (4)
- `android-app/app/build.gradle.kts`
- `android-app/app/src/main/java/com/sajjad/jarvis/JarvisVoiceService.kt`
- `android-app/app/src/main/java/com/sajjad/jarvis/UnifiedAgentBrain.kt`
- `android-app/app/src/test/java/com/sajjad/jarvis/V671FastOpenAndRealErrorTest.kt`
