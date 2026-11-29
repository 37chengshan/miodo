package dev.pocketagent.engine

import java.util.concurrent.CopyOnWriteArrayList

/**
 * One sanitized accessibility event published by the device service for event-driven waiters
 * (`phone_event` / `nextEvent` / `watchEvents` / `awaitChange`).
 *
 * [kind] uses Mika's canonical event families: [AccessibilityEventHub.KIND_WINDOW],
 * [AccessibilityEventHub.KIND_CONTENT], or [AccessibilityEventHub.KIND_NOTIFICATION].
 * [text] is always null when the source event comes from a password field or a blocked app.
 * [displayId] identifies the display that emitted the event (`0` = main display, `>0` = virtual display,
 * or `null` if unknown).
 */
data class AccessibilitySignal(
    val kind: String,
    val type: String,
    val packageName: String?,
    val text: String?,
    val atMs: Long,
    val displayId: Int? = null,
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
         * Whether [signal] belongs to [displayId].
         *
         * Tagged signals must match [displayId] exactly. Untagged signals (`displayId == null`) are never
         * delivered to a virtual display (`displayId != 0`), preventing main-screen or system-wide noise from
         * waking or leaking into a virtual-display run.
         */
        fun matchesDisplay(signal: AccessibilitySignal, displayId: Int): Boolean {
            val sigDisplay = signal.displayId
            if (sigDisplay != null) return sigDisplay == displayId
            return displayId == dev.pocketagent.contracts.MAIN_DISPLAY_ID
        }

        /**
         * Whether [signal] matches the requested [kind] (`window`, `content`, `notification`, `any`),
         * optional [packageName] filter, and optional [displayId] isolation filter.
         */
        fun matches(
            signal: AccessibilitySignal,
            kind: String,
            packageName: String?,
            displayId: Int? = null,
        ): Boolean {
            if (displayId != null && !matchesDisplay(signal, displayId)) return false
            val kindOk = kind == KIND_ANY || signal.kind == kind
            if (!kindOk) return false
            val filter = packageName?.takeIf { it.isNotBlank() } ?: return true
            return signal.packageName == filter
        }
    }
}
