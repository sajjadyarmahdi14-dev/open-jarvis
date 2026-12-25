# OpenJarvis v8.7.0 — Play-Song Intent & Like Guard Fix

- **Branch:** `fix/v8.7.0-play-intent-and-like-guard`
- **Base commit:** `61376076` (v8.6.0 Green)
- **Head commit:** `21f9d4ff`
- **Version:** `versionCode = 85`, `versionName = "8.7.0"`

## Root Causes Fixed
1. **`"play <song>"` misrouted to `AppLauncher`:** Added `UnifiedAgentBrain.parsePlaySongQuery(...)` and a 0-token fast-path in `JarvisVoiceService.kt` firing `MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH` (preferring `JarvisUserMemory.getPreferredApp("music")` if set, falling back to any music player) so `"jarvis play dreams"` and `"jarvis play the song dreams"` NEVER launch `Threads` or suggest `Goodreads`.
2. **`"like"` tapped nav tabs (`Explore`):** Added `isSafeLikeCandidate(...)` (explicit `Like`/`Heart`/`پسندیدن` while excluding `Explore`/`Search`/`Home`/`Profile`/`Reels`/etc.), `findSafeLikeNode()`, `doubleTapAtCoordinates(...)`, and a 0-token `"like"` fast-path falling back to center double-tap `(sw/2, sh*0.45)`.
3. **False `"Screen didn't change — stopping."`:** Cached `lastWindowPackage`, `lastWindowId`, `lastWindowChangedAtMs` on `TYPE_WINDOW_STATE_CHANGED` in `JarvisAccessibilityService.kt` and switched `currentLoopScreenSig` to `buildRichScreenSignature(pkg, windowId, nodeCount, compactTree)`.

## Apply Patch
```bash
git checkout 61376076
git apply OpenJarvis-v8.7.0-PlayIntentAndLikeFix.patch
```
