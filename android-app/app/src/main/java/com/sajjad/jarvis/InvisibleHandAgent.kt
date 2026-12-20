package com.sajjad.jarvis

import android.content.Context
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Autonomous "Invisible Hand" Screen Agent (v3.0.0-android).
 *
 * Observe -> Plan -> Act -> Verify loop (max 8 steps, instantly cancelable via Barge-In).
 * Works 100% standalone using DirectLlmClient (zero VPS required).
 */
object InvisibleHandAgent {

    const val DEFAULT_MAX_STEPS = 8

    @Volatile private var cancelRequested = false

    fun requestCancel() {
        cancelRequested = true
        DirectLlmClient.cancelActiveCall()
    }

    sealed class PlannedAction {
        data class OpenApp(val app: String) : PlannedAction()
        data class TapId(val id: Int) : PlannedAction()
        data class TapXy(val xNorm: Float, val yNorm: Float) : PlannedAction()
        data class LongPressId(val id: Int) : PlannedAction()
        data class LongPressXy(val xNorm: Float, val yNorm: Float) : PlannedAction()
        data class TypeText(val id: Int?, val text: String, val submit: Boolean) : PlannedAction()
        data class Scroll(val direction: String) : PlannedAction()
        data class Swipe(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val ms: Long) : PlannedAction()
        object Back : PlannedAction()
        object Home : PlannedAction()
        object Recents : PlannedAction()
        data class Wait(val ms: Long) : PlannedAction()
        data class Confirm(val message: String) : PlannedAction()
        data class Done(val reply: String) : PlannedAction()
        data class Invalid(val raw: String) : PlannedAction()

        fun actionKey(): String = when (this) {
            is OpenApp -> "open_app:${app.lowercase(Locale.ROOT)}"
            is TapId -> "tap_id:$id"
            is TapXy -> "tap_xy:${(xNorm * 100).roundToInt()},${(yNorm * 100).roundToInt()}"
            is LongPressId -> "long_press_id:$id"
            is LongPressXy -> "long_press_xy:${(xNorm * 100).roundToInt()},${(yNorm * 100).roundToInt()}"
            is TypeText -> "type:$id:${text.take(24)}:$submit"
            is Scroll -> "scroll:$direction"
            is Swipe -> "swipe:${(x1 * 100).roundToInt()},${(y1 * 100).roundToInt()}"
            Back -> "back"
            Home -> "home"
            Recents -> "recents"
            is Wait -> "wait:$ms"
            is Confirm -> "confirm"
            is Done -> "done"
            is Invalid -> "invalid"
        }
    }

    data class AgentOutcome(
        val completed: Boolean,
        val stepsTaken: Int,
        val reply: String,
        val needsConfirmation: Boolean = false,
        val stoppedByLoopGuard: Boolean = false,
        val cancelled: Boolean = false
    )

    /**
     * Pure-JVM helper mapping normalized [0.0..1.0] coordinates to exact screen pixels.
     */
    fun mapNormToPixels(xNorm: Float, yNorm: Float, screenWidth: Int, screenHeight: Int): Pair<Float, Float> {
        val clampedX = xNorm.coerceIn(0f, 1f)
        val clampedY = yNorm.coerceIn(0f, 1f)
        return (clampedX * screenWidth.coerceAtLeast(1)) to (clampedY * screenHeight.coerceAtLeast(1))
    }

    /**
     * Pure-JVM loop guard detecting repeated identical (actionKey, screenHash) pairs.
     */
    class LoopGuard(private val maxHistory: Int = 3) {
        private val history = ArrayDeque<Pair<String, Int>>()

        fun recordAndCheckStuck(actionKey: String, screenHash: Int): Boolean {
            val pair = actionKey to screenHash
            val isStuck = history.count { it == pair } >= 1
            while (history.size >= maxHistory) {
                history.removeFirst()
            }
            history.addLast(pair)
            return isStuck
        }

        fun reset() {
            history.clear()
        }
    }

    /**
     * Pure-JVM strict single-action JSON parser.
     * Strips <thought>/<think> blocks and fenced ```json markdown before parsing.
     */
    fun parsePlannedAction(rawModelOutput: String): PlannedAction {
        var cleaned = DirectLlmClient.stripThinkingTags(rawModelOutput).trim()
        cleaned = cleaned
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start == -1 || end <= start) return PlannedAction.Invalid(rawModelOutput)

        return try {
            val json = JSONObject(cleaned.substring(start, end + 1))
            when (json.optString("action", "").trim().lowercase(Locale.ROOT)) {
                "open_app" -> PlannedAction.OpenApp(json.optString("app", ""))
                "tap_id" -> PlannedAction.TapId(json.optInt("id", -1))
                "tap_xy" -> PlannedAction.TapXy(
                    json.optDouble("x_norm", 0.5).toFloat(),
                    json.optDouble("y_norm", 0.5).toFloat()
                )
                "long_press_id" -> PlannedAction.LongPressId(json.optInt("id", -1))
                "long_press_xy" -> PlannedAction.LongPressXy(
                    json.optDouble("x_norm", 0.5).toFloat(),
                    json.optDouble("y_norm", 0.5).toFloat()
                )
                "type" -> PlannedAction.TypeText(
                    id = if (json.has("id") && !json.isNull("id")) json.optInt("id") else null,
                    text = json.optString("text", ""),
                    submit = json.optBoolean("submit", false)
                )
                "scroll" -> PlannedAction.Scroll(json.optString("direction", "down").lowercase(Locale.ROOT))
                "swipe" -> PlannedAction.Swipe(
                    json.optDouble("x1", 0.5).toFloat(),
                    json.optDouble("y1", 0.7).toFloat(),
                    json.optDouble("x2", 0.5).toFloat(),
                    json.optDouble("y2", 0.3).toFloat(),
                    json.optLong("ms", 320L).coerceIn(120L, 1200L)
                )
                "back" -> PlannedAction.Back
                "home" -> PlannedAction.Home
                "recents" -> PlannedAction.Recents
                "wait" -> PlannedAction.Wait(json.optLong("ms", 800L).coerceIn(100L, 3000L))
                "confirm" -> PlannedAction.Confirm(json.optString("message", "Please confirm this sensitive action."))
                "done" -> PlannedAction.Done(json.optString("reply", "Done, sir."))
                else -> PlannedAction.Invalid(rawModelOutput)
            }
        } catch (_: Exception) {
            PlannedAction.Invalid(rawModelOutput)
        }
    }

    /**
     * Checks SafetyGate before executing a planned action so destructive/pay/send steps
     * always require confirmation.
     */
    fun requiresSafetyConfirmation(action: PlannedAction, targetLabel: String = ""): Boolean {
        val (type, text) = when (action) {
            is PlannedAction.TypeText -> "type" to action.text
            is PlannedAction.TapId -> "tap" to targetLabel
            is PlannedAction.LongPressId -> "long_press" to targetLabel
            is PlannedAction.Confirm -> return true
            else -> return false
        }
        return SafetyGate.evaluate(type, text).requiresConfirmation
    }

    private fun buildPlannerPrompt(
        goal: String,
        snapshotText: String,
        stepIndex: Int,
        stuckHint: Boolean
    ): String {
        val extra = if (stuckHint) {
            "\nWARNING: The previous action did not change the screen. Try a different approach (tap_xy, scroll, or back)."
        } else ""
        return """
You are the Invisible Hand Android UI agent. Control the screen to complete the user's goal.
Emit EXACTLY ONE JSON object and NOTHING else:
- {"action":"open_app","app":"chrome"}
- {"action":"tap_id","id":14}
- {"action":"tap_xy","x_norm":0.42,"y_norm":0.61}
- {"action":"long_press_id","id":14}
- {"action":"type","id":7,"text":"query","submit":true}
- {"action":"scroll","direction":"down|up|left|right"}
- {"action":"swipe","x1":0.5,"y1":0.7,"x2":0.5,"y2":0.3,"ms":320}
- {"action":"back"} | {"action":"home"} | {"action":"recents"} | {"action":"wait","ms":800}
- {"action":"confirm","message":"..."} (for delete, pay, uninstall, send-to-all, passwords)
- {"action":"done","reply":"short spoken confirmation"}

Goal: $goal
Step: ${stepIndex + 1}/$DEFAULT_MAX_STEPS$extra

Current Screen UI Tree:
$snapshotText
        """.trimIndent()
    }

    /**
     * Runs the autonomous Observe -> Plan -> Act -> Verify loop.
     */
    suspend fun runGoal(
        context: Context,
        service: JarvisAccessibilityService,
        goal: String,
        maxSteps: Int = DEFAULT_MAX_STEPS,
        isFa: Boolean = false,
        onStepUpdate: ((String) -> Unit)? = null
    ): AgentOutcome {
        cancelRequested = false
        val loopGuard = LoopGuard(maxHistory = 3)
        val llmConfig = ServerConfig.loadDirectLlmConfig(context)
        var stuckHint = false

        // Zero-LLM fast path for direct ordinal taps ("tap 4th photo from the left", "چهارمین عکس از سمت چپ")
        val initialSnap = ScreenSnapshotBuilder.capture(service)
        val ordinalMatch = ScreenSnapshotBuilder.selectOrdinalItem(initialSnap.nodes, goal)
        if (ordinalMatch != null && !Regex("""\b(?:open|search|type|find)\b|(?:باز کن|بنویس|تایپ کن|جستجو)""").containsMatchIn(ScreenControlEngine.normalizeText(goal))) {
            if (requiresSafetyConfirmation(PlannedAction.TapId(ordinalMatch.id), ordinalMatch.safeLabel())) {
                return AgentOutcome(false, 0, "Confirmation required before tapping ${ordinalMatch.safeLabel()}.", needsConfirmation = true)
            }
            val liveNode = initialSnap.liveNodeMap[ordinalMatch.id]
            val tapped = service.tapNodeWithHumanFallback(liveNode, ordinalMatch.cx.toFloat(), ordinalMatch.cy.toFloat())
            val reply = if (tapped) {
                if (isFa) "روی مورد شماره ${ordinalMatch.id} زدم قربان." else "Tapped item ${ordinalMatch.id}, sir."
            } else {
                if (isFa) "نتوانستم روی مورد انتخاب‌شده بزنم." else "Could not tap the selected item."
            }
            return AgentOutcome(tapped, 1, reply)
        }

        for (step in 0 until maxSteps) {
            if (cancelRequested) {
                return AgentOutcome(false, step, if (isFa) "متوقف شد قربان." else "Cancelled, sir.", cancelled = true)
            }

            // 1. OBSERVE
            val snap = ScreenSnapshotBuilder.capture(service)
            val screenshotB64 = ScreenVisionCapture.captureBase64Jpeg(service)

            // 2. PLAN
            onStepUpdate?.invoke("Step ${step + 1}/$maxSteps: Planning...")
            val prompt = buildPlannerPrompt(goal, snap.toPromptText(), step, stuckHint)
            val llmRes = DirectLlmClient.completeVisionJson(prompt, screenshotB64, llmConfig)
            if (!llmRes.ok) {
                return AgentOutcome(false, step, llmRes.errorMessage ?: "Vision planner failed.")
            }

            val action = parsePlannedAction(llmRes.text)
            if (action is PlannedAction.Done) {
                return AgentOutcome(true, step + 1, action.reply)
            }
            if (action is PlannedAction.Confirm) {
                return AgentOutcome(false, step + 1, action.message, needsConfirmation = true)
            }
            if (action is PlannedAction.Invalid) {
                return AgentOutcome(false, step + 1, if (isFa) "پاسخ نامعتبر از مدل." else "Planner returned an invalid action.")
            }

            // Safety gate check
            val targetLabel = if (action is PlannedAction.TapId) {
                snap.nodes.firstOrNull { it.id == action.id }?.safeLabel().orEmpty()
            } else ""
            if (requiresSafetyConfirmation(action, targetLabel)) {
                return AgentOutcome(
                    completed = false,
                    stepsTaken = step + 1,
                    reply = if (isFa) "این اقدام حساس است؛ لطفاً تایید کنید." else "Please confirm this sensitive action before I proceed.",
                    needsConfirmation = true
                )
            }

            // Loop guard check
            stuckHint = loopGuard.recordAndCheckStuck(action.actionKey(), snap.screenHash)
            if (stuckHint && step >= maxSteps - 2) {
                return AgentOutcome(
                    completed = false,
                    stepsTaken = step + 1,
                    reply = if (isFa) "صفحه تغییری نکرد، متوقف شدم قربان." else "Screen didn't change, stopping to avoid a loop.",
                    stoppedByLoopGuard = true
                )
            }

            // 3. ACT
            val (sw, sh) = service.getScreenDimensions()
            when (action) {
                is PlannedAction.OpenApp -> {
                    val resolved = AppLauncher.resolveAppWithScore(context, action.app, "").first
                    if (resolved != null) AppLauncher.launchPackageGuaranteed(context, resolved)
                }
                is PlannedAction.TapId -> {
                    val n = snap.nodes.firstOrNull { it.id == action.id }
                    if (n != null) {
                        service.tapNodeWithHumanFallback(snap.liveNodeMap[action.id], n.cx.toFloat(), n.cy.toFloat())
                    }
                }
                is PlannedAction.TapXy -> {
                    val (px, py) = mapNormToPixels(action.xNorm, action.yNorm, sw, sh)
                    service.performHumanTap(px, py)
                }
                is PlannedAction.LongPressId -> {
                    val n = snap.nodes.firstOrNull { it.id == action.id }
                    if (n != null) service.performHumanLongPress(n.cx.toFloat(), n.cy.toFloat())
                }
                is PlannedAction.LongPressXy -> {
                    val (px, py) = mapNormToPixels(action.xNorm, action.yNorm, sw, sh)
                    service.performHumanLongPress(px, py)
                }
                is PlannedAction.TypeText -> {
                    val liveNode = action.id?.let { snap.liveNodeMap[it] } ?: service.rootInActiveWindow
                    service.typeTextWithClipboardFallback(liveNode, action.text, action.submit)
                }
                is PlannedAction.Scroll -> {
                    ScreenControlEngine.swipe(service, ScreenControlEngine.SwipeDirection.parse(action.direction))
                }
                is PlannedAction.Swipe -> {
                    val (x1, y1) = mapNormToPixels(action.x1, action.y1, sw, sh)
                    val (x2, y2) = mapNormToPixels(action.x2, action.y2, sw, sh)
                    service.performHumanSwipe(x1, y1, x2, y2, action.ms)
                }
                PlannedAction.Back -> ScreenControlEngine.goBack(service)
                PlannedAction.Home -> ScreenControlEngine.goHome(service)
                PlannedAction.Recents -> ScreenControlEngine.openRecents(service)
                is PlannedAction.Wait -> delay(action.ms)
                else -> Unit
            }

            // 4. VERIFY (settle window)
            delay(550L)
        }

        return AgentOutcome(
            completed = false,
            stepsTaken = maxSteps,
            reply = if (isFa) "حداکثر مراحل انجام شد قربان." else "Reached the step limit, sir."
        )
    }
}
