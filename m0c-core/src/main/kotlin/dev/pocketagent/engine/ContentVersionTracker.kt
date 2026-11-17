package dev.pocketagent.engine

import java.util.concurrent.atomic.AtomicLong

/**
 * Device-content invalidation fence. Every received event is conservative: the
 * version advances even when the event looks unrelated, and callers must treat a
 * null package/unknown window as invalidating.
 */
class ContentVersionTracker {
    private val version = AtomicLong(0L)

    fun onReceivedEvent(type: String, packageName: String?, windowKnown: Boolean): Long {
        // All received events invalidate; null/unknown are explicitly conservative.
        return version.incrementAndGet()
    }

    fun current(): Long = version.get()
}
