# OpenJarvis v8.2.1 — Green (Commit 9aae6bdc)

- Branch: `fix/v8.2.1-gemini-key-diag-and-compat`
- **Base commit for `git apply`:** `6d7d1248` (v8.2.0, versionCode 79)
- New HEAD: `9aae6bdc` (v8.2.1, versionCode 80)
- Patch: `OpenJarvis-v8.2.1-Green.patch` (`6d7d1248..9aae6bdc`, verified with `git apply --reverse --check`)

## Fixes in `9aae6bdc` (over `20b29cd0`)
1. **`JarvisAccessibilityService.kt:1780–1785`:** Parenthesized the `?:` + `if/else` chain so `?: return false` applies to the whole expression, making `target: AccessibilityNodeInfo` strictly non-null before `target.getBoundsInScreen(rect)`.
2. **`JarvisAccessibilityService.kt:1892–1893`:** Captured `n.viewIdResourceName` in immutable local `val vid` with safe calls (`vid?.substringAfterLast("/")?.take(18).orEmpty()`) to eliminate any platform-getter smart-cast risk.

## Apply on clean `6d7d1248`
```bash
git apply OpenJarvis-v8.2.1-Green.patch
```
