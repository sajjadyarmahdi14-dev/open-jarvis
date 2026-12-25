# OpenJarvis v8.4.0 — Smart Wait, Popup Dismiss & Camera Verify

- **Branch:** `feat/v8.4.0-smart-wait-popup-and-camera-verify`
- **Base commit:** `8d89b53f` (v8.3.0)
- **Head commit:** `9c4c6b8a`
- **Version:** `versionCode = 82`, `versionName = "8.4.0"`

## Summary of Fixes
1. **Zero-Token App Load / Splash Wait (`waitForAppContentReady`):** Polls foreground `TYPE_APPLICATION` window locally every `250ms` up to `2500ms` until `>= 3` meaningful labeled/interactive items appear (stopping early on `abortRequested`), preventing wasted LLM calls & `429` errors on black splash screens and grey skeletons.
2. **Universal Popup/Upsell Dismiss + Smarter Duplicate Guard:** Detects EN/FA dismiss controls (`close`, `dismiss`, `not now`, `no thanks`, `skip`, `maybe later`, `بستن`, `رد کردن`, `بعداً`, `نه ممنون`), taps with `StrokeDescription(..., willContinue = false)` (`90ms`), waits `400ms`, and automatically tries `GLOBAL_ACTION_BACK` once if still visible. Duplicate guard now allows 1 `GLOBAL_ACTION_BACK` fallback before returning `"Already tried that — stopping."`.
3. **Real Camera Shutter Verification (`takePhotoAndVerify`):** Records `MediaStore.Images.Media` `_ID` & `DATE_ADDED` before tapping shutter, waits `1050ms`, retries once on shutter center if unconfirmed, and reports `"Couldn't confirm photo was saved"` instead of faking success.
4. **429 Quota Protection:** Skips redundant LLM calls when the compressed screen snapshot is byte-identical to the previous failed step while preserving `DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"`.

## Apply Patch
```bash
git checkout 8d89b53f
git apply OpenJarvis-v8.4.0-SmartWaitPopupCamera.patch
```
