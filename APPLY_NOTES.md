# OpenJarvis v5.3.0 — Fully Wired (`versionCode = 61`)

Choose whichever patch matches your base commit:

### Option A — Apply EVERYTHING from v3.1.0 (`3754f20c`) → v5.3.0 in ONE command:
```bash
git checkout -b feat/v5.3.0-fully-wired 3754f20c
git apply --binary OpenJarvis-v3.1.0-to-v5.3.0-Complete.patch
cd android-app && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

### Option B — Apply ONLY v5.3.0 on top of v5.2.1 (`3fda944b`):
```bash
git apply --binary OpenJarvis-v5.3.0-Fully-Wired.patch
cd android-app && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Includes ALL changes across: v4.0.0, v5.0.0 (Phases 1–3), v5.1.0 (Iron Man Edition), v5.1.1 (`Paint.Cap.ROUND` fix), v5.2.0 (Swarm & Multi-Key Racing), v5.2.1 (`GhostCursorOverlay` `wm` fix), and v5.3.0 (Visible `v5.3.0` badge, `OpenJarvis v5.3 Hub`, full live wiring with zero dead classes).
