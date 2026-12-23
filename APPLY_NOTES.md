# OpenJarvis v6.9.1 — Fix Step-2 Timeout & Tap Blocking

- **Branch**: `feat/v6.9.1-fix-step2-timeout-and-tap`
- **Base commit**: `545d428d` (`v6.9.0`)
- **Head commit**: `b5778e3f` (`versionCode = 74`, `versionName = "6.9.1"`)
- **Do NOT push automatically** — apply locally or via `git apply`.

## Apply
```bash
git checkout 545d428d
git checkout -b feat/v6.9.1-fix-step2-timeout-and-tap
git apply OpenJarvis-v6.9.1-Step2TimeoutAndTapFix.patch
```

## Included Fixes
1. **Explicit timeout & cooldown errors**: Added `TEXT_STEP_TIMEOUT_MS = 14_000L` and `VISION_STEP_TIMEOUT_MS = 25_000L` (keeping `PER_STEP_TIMEOUT_MS = 18_000L` for existing tests). Timeouts (`408`, `SocketTimeoutException`, `InterruptedIOException`) report `"Timed out"` and exhausted cooling-down models report `"Rate limit (429)"` instead of `"No reply from AI"`.
2. **Skips slow vision screenshot on rich context menus**: Added `isRichContextMenuVisible(screenText)` detecting Reply/Copy/Pin/Translate/Delete/etc. so Step 2 finishes fast in pure text-only mode.
3. **Zero-token universal Reply guard**: When the goal asks to reply (`reply`/`پاسخ`/`ریپلای`) and a rich context menu is already open, immediately taps `Reply` in 0 tokens.
4. **StickerPilotOverlay never swallows automated taps**: Added `computeOffsetAnchor(...)` placing the mascot beside `(targetX, targetY)`, temporary `FLAG_NOT_TOUCHABLE` pass-through during taps (`setTemporarilyPassThrough`), and clickable ancestor walking (up to 4 parents) inside `findAndTapLabelNode(...)`.
5. **New tests**: `V691Step2TimeoutAndTapTest.kt`.
