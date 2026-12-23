# OpenJarvis v7.1.0 — Smart Screen Verify & Stop (Commit 827feb6b)

- Branch: `feat/v7.1.0-smart-screen-verify-and-stop`
- Base commit: `10f66763` (v7.0.0, versionCode 75)
- New HEAD: `827feb6b` (v7.1.0, versionCode 76)
- Patch: `OpenJarvis-v7.1.0-SmartVerifyAndStop.patch` (`10f66763..827feb6b`, verified with `git apply --reverse --check`)

## Changes
1. **Already-Typed & Duplicate-Action Verification (`UnifiedAgentBrain.kt`):**
   - Added pure-JVM `isTextAlreadyPresentInField(...)`, `goalWantsSubmitOrEnter(...)`, and `getFocusedOrSearchFieldText(...)`. If requested text is already in the field, skips re-typing and presses Enter/Send (or completes if no submit is requested).
   - Added `lastExecutedActionKey` + `lastScreenSignature` duplicate-action guard to stop spinning on identical actions on unchanged screens.
   - Lowered `MAX_CONSECUTIVE_STALLS` from `5` to `3`.
   - Updated compact prompt with screen-first verification rule (`already in the field` / `done:true`).
2. **Neutral Camera Prompt (`UnifiedAgentBrain.kt`):**
   - Removed `"Inside Camera, 'video'/'videos'/'swipe to video'=switch Video mode (tap/swipe), NEVER open Gallery."` from the global prompt so plain `"open camera"` stays neutral.
   - Kept `shouldBlockGalleryLaunchFromCamera(...)` silently in Kotlin code only.
3. **Longer Stop Sentences & Tight Abort Checks (`BargeInController.kt`, `UnifiedAgentBrain.kt`):**
   - Expanded `STOP_INTERRUPT_PATTERNS` with `stop doing that`, `already done`, `you have already done that`, `you already did that`, `cancel that`, `that's enough`, `دیگه تمومه`, and `انجام شد`.
   - Added `abortRequested.get()` checks right before and right after every LLM call, action execution, and progress callback in `runAutonomousGoalLoop(...)`.
   - Hard-stop check in `JarvisVoiceService.handleStandaloneCommand` already executes before the TTS echo gate.
4. **Tests & Version:**
   - Bumped `versionCode = 76`, `versionName = "7.1.0"`.
   - Updated `V661NullActionFixTest.kt` (`MAX_CONSECUTIVE_STALLS == 3`) and `V670ContextAndTokenSaverTest.kt` (neutral prompt check).
   - Added pure-JVM `V710SmartVerifyAndStopTest.kt`.

## Apply on clean `10f66763`
```bash
git apply OpenJarvis-v7.1.0-SmartVerifyAndStop.patch
```
