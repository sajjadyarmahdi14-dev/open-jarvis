# OpenJarvis v6.9.0 — Rate-Limit Protection, Zero-Token Compound Chaining & Faster Voice

- **Branch**: `feat/v6.9.0-rate-limit-and-speed`
- **Base commit**: `56baf3c4` (`v6.8.0`)
- **Head commit**: `545d428d` (`versionCode = 73`, `versionName = "6.9.0"`)
- **Do NOT push automatically** — apply locally or via `git apply`.

## Apply
```bash
git checkout 56baf3c4
git checkout -b feat/v6.9.0-rate-limit-and-speed
git apply OpenJarvis-v6.9.0-RateLimitAndSpeed.patch
```

## Included Fixes
1. **Stops 429 rate-limit storms**: `MIN_LLM_CALL_GAP_MS = 1500L` pacing between consecutive cloud LLM calls, HTTP `Retry-After` parsing (`parseRetryAfterMs`), and per-`(key, model)` cooldown (`15s` default) so sibling healthy models on the same key stay usable.
2. **Kills `"No reply from AI"`**: automatic clean retry WITHOUT optional `thinkingConfig`/`reasoning` flags on `400`/`422` or blank output; `parseOpenAiResponse` now extracts from string `content`, array-of-parts `content`, `reasoning_content`, and `reasoning`.
3. **Zero-token universal compound chaining**: `parseZeroTokenCompoundSteps` + `executeZeroTokenCompoundSteps` runs `"open Telegram and swipe to Personal"`, `"open Chrome and type hello and enter"`, `"open Instagram and scroll down"`, etc. locally in `<1s` and 0 tokens, handing only remaining AI clauses to `UnifiedAgentBrain`.
4. **Snappier voice response**: tightened silence thresholds to `2000L` / `2000L` / `1800L` / `1200L` (updated `UltimateV400Test.kt`, `V600RedesignTest.kt`, and `V650RealRoutingAndMicTest.kt`).
5. **New tests**: `V690RateLimitAndSpeedTest.kt`.
