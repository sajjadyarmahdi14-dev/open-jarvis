# OpenJarvis v6.1.0 — True Agentic Loop & Anti-Hijack

- Branch: `feat/v6.1.0-true-agent-loop`
- Commit: `83f4f423`
- Base: `v3.1.0` (`3754f20c`) / incremental base `v6.0.0` (`7befd652`)
- App Version: `versionCode = 63`, `versionName = "6.1.0"`

## Apply on top of v3.1.0 (`3754f20c`)
```bash
git checkout 3754f20c
git checkout -b feat/v6.1.0-true-agent-loop
git apply --binary OpenJarvis-v3.1.0-to-v6.1.0-Complete.patch
```

## Apply incrementally on top of v6.0.0 (`7befd652`)
```bash
git checkout 7befd652
git checkout -b feat/v6.1.0-true-agent-loop
git apply --binary OpenJarvis-v6.1.0-True-Agent-Loop.patch
```

## What Changed in v6.1.0
1. **Anti-Hijack Guard (`LocalCommandRouter.kt`)**: Added `isCompoundOrGoalCommand(...)` detecting EN/FA conjunctions, multi-step screen verbs, and camera modifiers (`video`, `selfie`, `front`, `back`, `swipe`, `mode`) so compound goals like `"open camera and swipe to video"` are NEVER swallowed by open-only shortcuts.
2. **Real Multi-Step Autonomous Loop (`UnifiedAgentBrain.kt`, `JarvisVoiceService.kt`)**: Added `runAutonomousGoalLoop(...)` (`MAX_STEPS = 6`), `swipe` + `done` + `x2`/`y2`/`direction` JSON parsing, direct node label tap fallback for `"Video"` / `"ویدیو"`, `ApiKeyPool` fastest-healthy-key selection, live `GhostCursorOverlay` feedback, and parallel progress speech/Dynamic Island updates.
3. **Reliable Barge-In (`BargeInController.kt`, `JarvisVoiceService.kt`)**: Added `isExplicitStopPhrase(...)` for instant TTS stop + live mic handoff on `"jarvis"`, `"hey jarvis"`, `"جارویس"`, `"stop"`, `"بایست"`, `"صبر کن"`, `"وایسا"`.
4. **Tests (`V610TrueAgentTest.kt`)**: Pure-JVM JUnit coverage for anti-hijack routing, atomic command passthrough, `swipe`/`done` parsing, barge-in stop phrases, and step prompt generation.
