# OpenJarvis v8.0.0 — Device-Aware Agent (Commit f6ad37e0)

- Branch: `feat/v8.0.0-device-awareness-memory-verify`
- Base commit: `827feb6b` (v7.1.0, versionCode 76)
- New HEAD: `f6ad37e0` (v8.0.0, versionCode 77)
- Patch: `OpenJarvis-v8.0.0-DeviceAwareAgent.patch` (`827feb6b..f6ad37e0`, verified with `git apply --reverse --check`)

## 4 Architectural Pillars
1. **`DeviceAwarenessIndex.kt`**: Zero-token async local scanner & cache for all launchable apps with category inference (`music`, `video`, `browser`, `messaging`, `camera`, `gallery`, `notes`, `social`, `files`, `settings`, `other`). Smart resolution checks `JarvisUserMemory` first, then exact label match, never hardcoding YouTube Music. Surfaces compact `DEV:` snippet only when relevant.
2. **`JarvisUserMemory.kt`**: Persistent SharedPreferences JSON store for preferred apps by category & people/relationship aliases. Zero-token EN/FA teaching handler in `JarvisVoiceService.handleStandaloneCommand`, automatic goal alias resolution, and clean read/clear card in `JarvisHubSheet.kt`.
3. **Real Post-Action Verification Cascade (`JarvisAccessibilityService.kt`, `UnifiedAgentBrain.kt`)**: 4-step `submitAndVerify(...)` cascade (A: `ACTION_IME_ENTER`, B: text/`contentDescription`/`viewIdResourceName` node click walking up to 4 clickable parents, C: bottom-right compose/keyboard tap fallback, D: `verifySubmitSucceeded(...)`). Never claims `"Sent!"` or `"Done!"` while text is still unsent in the compose box.
4. **Honest Multi-Step Prompt & Invariants**: Updated compact system prompt (`150` est. tokens) requiring field clear or screen change before `done:true` on `send/reply/search/post`. Preserves all v7.x wins (removed StickerPilotOverlay, BargeInController echo shield + long stop phrases, DirectLlmClient RPM pacing & 429 cooldown, `MAX_STEPS = 0`, `MAX_CONSECUTIVE_STALLS = 3`).

## Apply on clean `827feb6b`
```bash
git apply OpenJarvis-v8.0.0-DeviceAwareAgent.patch
```
