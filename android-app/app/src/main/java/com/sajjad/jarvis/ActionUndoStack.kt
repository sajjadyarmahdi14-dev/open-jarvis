package com.sajjad.jarvis

import java.util.ArrayDeque

/**
 * Thread-safe ring buffer holding the last N reversible actions (default 10)
 * along with captured previous state so commands like "undo" / "برگردون"
 * can restore the exact prior state (e.g., exact volume level, torch state, app).
 */
class ActionUndoStack(
    private val maxCapacity: Int = DEFAULT_CAPACITY,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_CAPACITY = 10
        val shared: ActionUndoStack by lazy { ActionUndoStack() }
    }

    data class UndoEntry(
        val actionType: String,
        val inverseActionType: String,
        val target: String? = null,
        val previousState: Map<String, String> = emptyMap(),
        val timestampMs: Long = System.currentTimeMillis(),
        val label: String = actionType
    )

    private val deque = ArrayDeque<UndoEntry>(maxCapacity)

    @Synchronized
    fun record(
        actionType: String,
        target: String? = null,
        previousState: Map<String, String> = emptyMap(),
        label: String = actionType
    ): UndoEntry? {
        val inverse = ActionSymmetryRegistry.getInverseActionType(actionType) ?: return null
        val entry = UndoEntry(
            actionType = actionType.trim().lowercase(),
            inverseActionType = inverse,
            target = target,
            previousState = previousState.toMap(),
            timestampMs = clockMs(),
            label = label
        )
        while (deque.size >= maxCapacity) {
            deque.removeFirst()
        }
        deque.addLast(entry)
        return entry
    }

    @Synchronized
    fun popLast(): UndoEntry? {
        return if (deque.isEmpty()) null else deque.removeLast()
    }

    @Synchronized
    fun peekLast(): UndoEntry? {
        return if (deque.isEmpty()) null else deque.peekLast()
    }

    @Synchronized
    fun size(): Int = deque.size

    @Synchronized
    fun isEmpty(): Boolean = deque.isEmpty()

    @Synchronized
    fun snapshot(): List<UndoEntry> = deque.toList().reversed()

    @Synchronized
    fun clear() {
        deque.clear()
    }
}
