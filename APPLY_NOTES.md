# OpenJarvis v5.1.0 — Iron Man Edition (`versionCode = 59`)

Choose whichever patch matches your base branch:
- On top of **v5.0.0 (`ba30e291`)**:
  `git apply --binary OpenJarvis-v5.1.0-IronMan-Edition.patch`
- On top of **v4.0.0 (`c3872f08`)** (all of v5.0.0 + v5.1.0 combined):
  `git apply --binary OpenJarvis-v5.0-to-v5.1-Complete.patch`

Build & verify:
```bash
cd android-app && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```
