# OpenJarvis v6.1.0 (with v6.1.1 green-CI test fixes)

- Branch: `feat/v6.1.0-true-agent-loop`
- Commit: `b12e9fb3` (on top of `83f4f423`)
- App Version: `versionCode = 63`, `versionName = "6.1.0"`

## Apply v6.1.1 testfix on top of `83f4f423`
```bash
git apply --binary OpenJarvis-v6.1.1-testfix.patch
```

## Apply complete bundle on top of `v3.1.0` (`3754f20c`)
```bash
git checkout 3754f20c
git checkout -b feat/v6.1.0-true-agent-loop
git apply --binary OpenJarvis-v3.1.0-to-v6.1.0-Complete.patch
```
