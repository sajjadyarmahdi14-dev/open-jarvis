# OpenJarvis v6.2.0-Fix — Dual-Mode Routing & Always-On Pixel Vision

- Branch: `feat/v6.2.0-dual-mode-vision`
- Commit: `40c3ef9f` (includes `typeTextWithClipboardFallback(node, text, submit)` compile fix)
- Base: `b12e9fb3`
- App Version: `versionCode = 64`, `versionName = "6.2.0"`

## Apply on top of `b12e9fb3`
```bash
git checkout b12e9fb3
git checkout -b feat/v6.2.0-dual-mode-vision
git apply --binary OpenJarvis-v6.2.0-Fix.patch
```

## Fix Included
- `UnifiedAgentBrain.kt`: resolves focused input node (`root.findFocus(FOCUS_INPUT) ?: findEditableNode(root)`) and calls `acc.typeTextWithClipboardFallback(node = focusedNode, text = decision.text, submit = false)` with clean fallback to `acc.typeText(decision.text, autoSend = false)`.
- Audited every other `acc.*` and `DirectLlmClient.*` call in `UnifiedAgentBrain.kt` — zero other signature mismatches.
