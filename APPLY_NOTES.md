# OpenJarvis v8.7.0 — Green

- **Branch:** `fix/v8.7.0-play-intent-and-like-guard`
- **Base commit:** `61376076` (v8.6.0 Green)
- **Head commit:** `c5fe54c8`
- **Version:** `versionCode = 85`, `versionName = "8.7.0"`
- **Fix:** Converted `parsePlaySongQuery` regexes in `UnifiedAgentBrain.kt` (lines 145–166) to raw triple-quoted strings (`"""..."""`) and put `(?i)` at start, eliminating all illegal `\s` escapes (0 errors across all modified/new `.kt` files).

## Apply Cumulative Patch
```bash
git checkout 61376076
git apply OpenJarvis-v8.7.0-Green.patch
```
