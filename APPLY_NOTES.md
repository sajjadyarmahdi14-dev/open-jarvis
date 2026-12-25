# OpenJarvis v8.3.0 — End-to-End Tap Pipeline Fix

- **Branch:** `fix/v8.3.0-end-to-end-tap-pipeline`
- **Base commit:** `9aae6bdc` (v8.2.1 Green)
- **Head commit:** `8d89b53f`
- **Version:** `versionCode = 81`, `versionName = "8.3.0"`

## Root Causes Fixed
1. `tap_xy`, `click_xy`, `tap_at`, `select`, `press`, `tap_text`, `open_item`, `touch` were missing from `VALID_ACTIONS` / `normalizeActionName(...)` in `UnifiedAgentBrain.kt`, silently mapping to `"none"`.
2. `executeDecision` `"tap"` branch returned `false` whenever `decision.x <= 0 && decision.y <= 0`, dropping label-only taps.
3. `resolveOrdinalElement(...)` and `fuzzyMatchVisibleItem(...)` had zero live callers (dead code).
4. `tapAtCoordinates(...)` used a `40ms` stroke (dropped on Xiaomi/MIUI/HyperOS/Samsung), lacked a `CAPABILITY_CAN_PERFORM_GESTURES` check, and never waited for `GestureResultCallback`.
5. `captureCompactScreenElements(...)` and `findActiveInputNode()` relied on bare `rootInActiveWindow` instead of preferring foreground `TYPE_APPLICATION` windows.
6. `findAndTapLabelNode(...)` only ran `ACTION_CLICK` when it returned `true` (trap on Instagram/Telegram/Compose containers), never fell back to ordinal/fuzzy matching, and `findNodeByLabel` missed `hintText` and `viewIdResourceName`.

## Apply Patch
```bash
git checkout 9aae6bdc
git apply OpenJarvis-v8.3.0-TapPipelineFix.patch
```
