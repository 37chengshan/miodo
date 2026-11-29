package dev.pocketagent.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Device-content invalidation fence. Every received event is conservative: the
 * global version advances on every event, and per-display counters isolate
 * quiet-window waiters so main-screen activity never resets a virtual-display wait.
 */
class ContentVersionTracker {
    private val version = AtomicLong(0L)
    private val perDisplay = ConcurrentHashMap<Int, AtomicLong>()

    fun onReceivedEvent(
        type: String,
        packageName: String?,
        windowKnown: Boolean,
        displayId: Int? = null,
    ): Long {
        if (displayId != null) {
            perDisplay.computeIfAbsent(displayId) { AtomicLong(0L) }.incrementAndGet()
        } else {
            // System-wide invalidation (interrupt, configuration change, service connect): advance all displays.
            for (counter in perDisplay.values) {
                counter.incrementAndGet()
            }
        }
        return version.incrementAndGet()
    }

    fun current(): Long = version.get()

    /** Content version scoped to [displayId], unaffected by events on other displays. */
    fun currentForDisplay(displayId: Int): Long =
        perDisplay.computeIfAbsent(displayId) { AtomicLong(0L) }.get()
}
