# OpenJarvis v8.2.0 — True Screen Tap & Send (Commit 6d7d1248)

- Branch: `feat/v8.2.0-true-screen-tap-and-send`
- Base commit: `ef2d8869` (v8.1.0, versionCode 78)
- New HEAD: `6d7d1248` (v8.2.0, versionCode 79)
- Patch: `OpenJarvis-v8.2.0-TrueScreenTapAndSend.patch` (`ef2d8869..6d7d1248`, verified with `git apply --reverse --check`)

## Fixes From 3 Real-Device Videos
1. **Instagram stories (`1000062248.mp4`)**: Added `captureCompactScreenElements` emitting full-screen interactive nodes with exact `@x,y` centers (text, contentDescription, hintText, viewId), pure-JVM `resolveOrdinalElement(...)` (EN/FA ordinals from left/right), clamped `40ms` `dispatchGesture` tap fallback in `tapAtCoordinates`.
2. **Telegram reply & Send (`1000062247.mp4`)**: Added `findActiveInputNode()` / `getActiveInputBounds()` (works with keyboard open OR closed), same-row clickable icon scan `findSameRowSendIcon(...)`, pure-JVM `computeSendButtonPoint(...)` aligned directly to `inputRect.centerY()` with RTL left-edge retry, expanded `SUBMIT_VIEW_ID_KEYWORDS`, and 0-token standalone `"send it"` / `"بفرست"` fast-path.
3. **Telegram chat list (`1000062246.mp4`)**: Added pure-JVM `fuzzyMatchVisibleItem(...)` (Levenshtein + token + phonetic skeleton) for noisy STT matching before falling back to Search.
4. **Zero lingering `Working...` pill**: Removed premature `Working...` flash before online loop starts; 0-token and silent completions clear directly to `IDLE` with 0ms linger.

## Apply on clean `ef2d8869`
```bash
git apply OpenJarvis-v8.2.0-TrueScreenTapAndSend.patch
```
