# OpenJarvis v8.0.0 — 218/218 Green (Commit 9d357063)

- Branch: `feat/v8.0.0-device-awareness-memory-verify`
- Base commit: `827feb6b` (v7.1.0, versionCode 76)
- New HEAD: `9d357063` (v8.0.0, versionCode 77)
- Patch: `OpenJarvis-v8.0.0-218Green.patch` (`827feb6b..9d357063`, verified with `git apply --reverse --check`)

## Fix over `f6ad37e0` (217/218 → 218/218)
- `V710SmartVerifyAndStopTest.kt:50`: updated `prompt.contains("already in the field")` → `prompt.contains("already in field")` to match the tightened v8.0.0 system prompt while keeping all neutral Camera bias assertions intact.

## Apply on clean `827feb6b`
```bash
git apply OpenJarvis-v8.0.0-218Green.patch
```
