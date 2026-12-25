# OpenJarvis v8.5.0 — 245/245 Green

- **Branch:** `fix/v8.5.0-send-button-and-wake-sensitivity`
- **Base commit:** `9c4c6b8a` (v8.4.0)
- **Head commit:** `1eb928c1`
- **Version:** `versionCode = 83`, `versionName = "8.5.0"`
- **Fix:** Aligned `V700EchoShieldAndStopTest.kt:59` (`POST_TTS_ECHO_COOLDOWN_MS`) from `650L` to `300L` to match v8.5.0 fast echo-shield cooldown.

## Apply Cumulative Patch
```bash
git checkout 9c4c6b8a
git apply OpenJarvis-v8.5.0-245Green.patch
```
