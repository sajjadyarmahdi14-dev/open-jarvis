# OpenJarvis v5.0.0 Ultimate Complete (`versionCode = 58`)

Apply cleanly on top of `feat/v4.0.0-always-on-ultimate` (`c3872f08`):

```bash
git checkout -b feat/v5.0.0-ultimate-complete c3872f08
git apply --binary OpenJarvis-v5.0.0-Ultimate-Complete.patch
cd android-app && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Included Phases:
- **Phase 1 (`6ef02233`):** `DynamicIslandOverlay.kt`, `SpotlightAnswerOverlay.kt`, `JarvisSfxEngine.kt`, `V500Phase1Test.kt`
- **Phase 2 (`9ff5e85e`):** `ChainedMacroEngine.kt`, live HUD/SFX wiring in `JarvisVoiceService.kt` & `LocalCommandRouter.kt`, `V500Phase2Test.kt`
- **Phase 3 (final):** `JarvisPersona.kt`, `DirectLlmClient.kt` persona integration, `PermissionSetupSheet.kt` Voice & Live Controls card, `V500UltimateTest.kt`, `build.gradle.kts` (`versionCode = 58`, `versionName = "5.0.0"`)
