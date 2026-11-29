package dev.pocketagent.engine

import java.util.concurrent.CopyOnWriteArrayList

/**
 * One sanitized accessibility event published by the device service for event-driven waiters
 * (`phone_event` / `nextEvent` / `watchEvents` / `awaitChange`).
 *
 * [kind] uses Mika's canonical event families: [AccessibilityEventHub.KIND_WINDOW],
 * [AccessibilityEventHub.KIND_CONTENT], or [AccessibilityEventHub.KIND_NOTIFICATION].
 * [text] is always null when the source event comes from a password field or a blocked app.
 */
data class AccessibilitySignal(
    val kind: String,
    val type: String,
    val packageName: String?,
    val text: String?,
    val atMs: Long,
)

/**
 * Thread-safe, subscriber-only pub/sub hub for live accessibility signals.
 *
 * Listeners are registered only while a waiter (`nextEvent` / `watchEvents` / `awaitChange`) is active
 * and removed in `finally`, so idle runs pay zero retention cost.
 */
class AccessibilityEventHub {
    private val listeners = CopyOnWriteArrayList<(AccessibilitySignal) -> Unit>()

    fun publish(signal: AccessibilitySignal) {
        if (listeners.isEmpty()) return
        for (listener in listeners) {
            runCatching { listener(signal) }
        }
    }

    /** Registers [listener] and returns an idempotent unsubscribe handle. */
    fun subscribe(listener: (AccessibilitySignal) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun subscriberCount(): Int = listeners.size

    companion object {
        const val KIND_WINDOW = "window"
        const val KIND_CONTENT = "content"
        const val KIND_NOTIFICATION = "notification"
        const val KIND_ANY = "any"

        /**
         * Whether [signal] matches the requested [kind] (`window`, `content`, `notification`, `any`)
         * and optional [packageName] filter.
         */
        fun matches(signal: AccessibilitySignal, kind: String, packageName: String?): Boolean {
            val kindOk = kind == KIND_ANY || signal.kind == kind
            if (!kindOk) return false
            val filter = packageName?.takeIf { it.isNotBlank() } ?: return true
            return signal.packageName == filter
        }
    }
}
