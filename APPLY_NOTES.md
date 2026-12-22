# OpenJarvis v6.3.0 — Pool Auto-Switch, AQ. Keys, Per-Key Test & Live Vision Proof

- Branch: `feat/v6.3.0-pool-vision-diagnostics`
- Commit: `929c6fbe`
- Base: `0fadd8a7` (`v6.2.0-157Green`)
- App Version: `versionCode = 65`, `versionName = "6.3.0"`

## Apply on top of `0fadd8a7`
```bash
git checkout 0fadd8a7
git checkout -b feat/v6.3.0-pool-vision-diagnostics
git apply --binary OpenJarvis-v6.3.0-PoolVision.patch
```

## What Changed in v6.3.0
1. **Per-Key Live Test Button (`JarvisHubSheet.kt`, `DirectLlmClient.kt`, `ApiKeyPool.kt`)**: Added compact `Test` button on every saved key card calling `DirectLlmClient.probeKeyConnection(...)` and showing exact HTTP code, model tested, latency ms, and truncated error message.
2. **True Multi-Provider Auto-Switch + Native `AQ.` Google Key Support (`DirectLlmClient.kt`, `ApiKeyPool.kt`, `UnifiedAgentBrain.kt`)**:
   - Added `PROVIDER_GROQ` (`https://api.groq.com/openai/v1/chat/completions`), provider alias normalization (`google`/`google_ai`/`go`, `or`, `gr`, `cu`), and `isGoogleApiKey(...)` accepting both `AIza` and new `AQ.` Auth keys.
   - Switched native Gemini requests to send `x-goog-api-key: <key>` HTTP header (no `?key=` query param).
   - `UnifiedAgentBrain.runAutonomousGoalLoop(...)` now rotates through ALL healthy keys across ALL providers (`429` cools down & switches immediately, `404` tries next ranked chat model, `401`/`403` marks `ERROR <code>` & switches, network drop triggers `onNetworkDrop`).
3. **Live Screen-Vision Proof (`UnifiedAgentBrain.kt`, `MainActivity.kt`, `JarvisHubSheet.kt`)**: Added live metadata (`lastPackage`, `lastNodeCount`, `lastShotTimestampMs`, `lastShotBytes`, `lastShotError`) and visible `EYE ON · <nodes> nodes · IMG <KB>KB` / `EYE TEXT · <nodes> nodes` / `EYE OFF · Tap to enable` status badge.
4. **Tests (`V630PoolVisionDiagnosticsTest.kt`, `V520SwarmMultiKeyTest.kt`)**: Full pure-JVM coverage for `AQ.` keys, Groq routing, `429`/`401`/`404` switching, error classification, and Eye status badge formatting.
