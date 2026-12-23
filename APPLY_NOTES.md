# OpenJarvis v6.8.0 — Fix "No reply from AI" & Universal Zero-Token Actions

- **Branch**: `feat/v6.8.0-fix-noreply-and-zero-token-actions`
- **Base commit**: `6f73c759` (`v6.7.1`, 193/193 Green)
- **Head commit**: `56baf3c4` (`versionCode = 72`, `versionName = "6.8.0"`)
- **Do NOT push automatically** — apply locally or via `git apply`.

## Apply
```bash
git checkout 6f73c759
git checkout -b feat/v6.8.0-fix-noreply-and-zero-token-actions
git apply OpenJarvis-v6.8.0-FixNoReplyAndFastActions.patch
```

## Included Fixes
1. **Kills "No reply from AI"**:
   - Raised `UnifiedAgentBrain.AGENT_MAX_OUTPUT_TOKENS` from `150` to `384`.
   - `DirectLlmClient.executeVisionRequest` now passes `config.maxTokens.coerceAtLeast(320)` instead of hardcoding `300`.
   - Added `thinkingConfig: { thinkingBudget: 0 }` for Gemini 2.5 / thinking models and `reasoning: { max_tokens: 0, exclude: true }` for OpenRouter / reasoning models.
   - Added blank-response diagnostics (`finishReason`/`finish_reason` + raw body snippet) and safe fallback extraction for `reasoning_content` JSON & `thought: true` parts when primary content is empty.
2. **Universal zero-token in-app action fast-path (`0.1s`, `0` tokens, no screenshot)**:
   - `UnifiedAgentBrain.parseFastInAppAction` + `executeFastInAppAction` (EN + FA): `scroll down/up/left/right`, `swipe down/up/left/right`, `go back`/`back`, `go home`/`home`, `type <text>` / `type <text> and enter`, `press enter`/`search`/`submit`, `like`/`like the video` (node click with Reels/TikTok/Shorts center double-tap fallback).
   - Complex multi-step commands still route cleanly to `UnifiedAgentBrain`.
3. **Any-screen instant app launch**:
   - Added `AppLauncher.ensureIndexWarmedAsync(context)` (warms `PackageManager` launchable-apps index in background).
   - Added `AppLauncher.isLaunchSuccessJson(json)` fixing the `.isNotBlank()` bug where `{"success": false, ...}` returned truthy.
4. **Tests**:
   - Updated `V670ContextAndTokenSaverTest.kt:90` (`150` -> `384`).
   - Added `V680NoReplyAndFastActionsTest.kt`.
