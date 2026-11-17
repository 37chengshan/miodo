package dev.pocketagent.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Per-gesture completion tokens. A completion/cancellation for an older gesture
 * can never satisfy the await of a later gesture.
 */
class GestureCompletionRegistry {
    private val lock = Any()
    private var sequence = 0L
    private var completedId = -1L
    private var latch: CountDownLatch? = null

    fun begin(): Long = synchronized(lock) {
        sequence++
        completedId = -1L
        latch = CountDownLatch(1)
        sequence
    }

    fun completed(id: Long) {
        val current = synchronized(lock) {
            if (sequence != id) return
            completedId = id
            latch
        }
        current?.countDown()
    }

    fun cancelled(id: Long) {
        synchronized(lock) {
            if (sequence != id) return
            latch
        }?.countDown()
    }

    fun currentId(): Long = synchronized(lock) { sequence }

    fun await(id: Long, timeoutMillis: Long): Boolean {
        val current = synchronized(lock) { if (sequence == id) latch else null }
        current?.await(timeoutMillis, TimeUnit.MILLISECONDS)
        return synchronized(lock) { sequence == id && completedId == id }
    }
}
