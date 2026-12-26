# OpenJarvis v8.8.0 — Context Play, Smart Ask & Stay Awake

- **Branch:** `feat/v8.8.0-context-play-smart-ask-and-stay-awake`
- **Base commit:** `c5fe54c8` (v8.7.0 Green)
- **Head commit:** `42018c8f`
- **Version:** `versionCode = 86`, `versionName = "8.8.0"`

## Root Causes Fixed
1. **Compose-Box Overwrite Guard & Expanded Send Commands:** `shouldProtectExistingComposeText(...)` blocks overwriting existing draft text (like `"سلام"`) unless an explicit typing verb (`type`, `write`, `replace`, `edit`, `say`, `reply`, `بنویس`, `تایپ`, `جایگزین`, `ریپلای`, `ویرایش`) is present. Expanded `isStandaloneSendCommand(...)` with `"پیام رو بفرست"`, `"پیامو بفرست"`, `"این پیام رو بفرست"`, `"پیام را ارسال کن"`, `"ارسال پیام"`, `"send the message"`, `"send this message"`, `"send my message"`.
2. **Context-Aware `"Play"` + Smart Question:** Added `isDemonstrativeOrCurrentAppPlay(...)` (keeps `"این فیلم رو پلی کن"` / `"play this movie"` inside MX Player/VLC/local media players), rejected demonstrative terms in `parsePlaySongQuery(...)`, and added `buildSongNotFoundQuestion(...)` to ask politely instead of dumping the user into a random search page.
3. **2-Minute Active Conversation Window:** Extended `ProVoiceEngine.ACTIVE_CONV_WINDOW_MS`, `ACTIVE_CONV_NO_SPEECH_TIMEOUT_MS`, and `JarvisVoiceService` `awakeUntilTimestamp` from `8s`/`30s` to `120_000L` (2 minutes), resetting on every fresh command. Aligned `V267OverlayDiscoveryAndTtsFallbackTest.kt:210` to `120_000L`.

## Apply Patch
```bash
git checkout c5fe54c8
git apply OpenJarvis-v8.8.0-ContextPlayAndAwake.patch
```
