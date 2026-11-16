package dev.pocketagent.engine

import dev.pocketagent.contracts.Clock

/**
 * Stop is a latch, not a request: [stop] takes effect before it returns. The
 * controller also owns the three PLAN metrics:
 *
 * - [StopMetrics.acceptedLatencyMillis]: time from the stop call to acceptance.
 * - [StopMetrics.dispatchesAfterStop]: dispatches the gate let through after the
 *   latch was set (must be 0 in production).
 * - [StopMetrics.inFlightFinishMillis]: time from an accepted stop that arrived
 *   mid-dispatch until that in-flight dispatch returned, or null.
 */
data class StopMetrics(
    val acceptedLatencyMillis: Long,
    val dispatchesAfterStop: Int,
    val inFlightFinishMillis: Long?,
)

/** Returned by [StopController.stop]; stop is already accepted at this point. */
data class StopReport(
    val acceptedAt: Long,
    val acceptedLatencyMillis: Long,
)

/**
 * Thread-safe stop latch with a serialized commit lock.
 *
 * The gate wraps its final validation and the physical injection in
 * [withCommitLock]. [stop] publishes the latch immediately, then waits for any
 * in-progress commit to finish before returning. That makes it impossible for a
 * stop call to return while a physical input it could have prevented is still
 * queued later: either the commit sees the latch and aborts, or the input is
 * already in flight and [stop] returns after it.
 */
class StopController(private val clock: Clock) {
    /** Test-only emulation of the old wait-under-commit-lock window. */
    @Volatile
    var artificialWaitMillis: Long = 0L
    private val lock = Any()
    private val stopLock = Any()
    private val commitLock = Any()

    @Volatile
    private var stoppedAt: Long? = null

    private var stopCompleted = false
    private var stopInProgress = false
    private var acceptedLatency = 0L
    private var dispatchCountAfterStop = 0
    private var inFlight: InFlight? = null
    private var inFlightFinish: Long? = null

    private data class InFlight(var stopAt: Long? = null)

    fun stop(): StopReport {
        val t0: Long
        synchronized(stopLock) {
            if (stopInProgress) {
                val monitor = stopLock as java.lang.Object
                while (!stopCompleted) monitor.wait(100)
                return StopReport(acceptedAt = stoppedAt!!, acceptedLatencyMillis = acceptedLatency)
            }
            if (stoppedAt != null) {
                return StopReport(acceptedAt = stoppedAt!!, acceptedLatencyMillis = acceptedLatency)
            }
            stopInProgress = true
            t0 = clock.now()
            stoppedAt = t0
        }
        // Admission lock covers only the cheap final checks + physical enqueue.
        // Observations and acknowledgement waits never hold it.
        synchronized(commitLock) {
            synchronized(lock) { inFlight?.stopAt = t0 }
        }
        val wait = artificialWaitMillis
        if (wait > 0L) Thread.sleep(wait)
        val latency = clock.now() - t0
        synchronized(stopLock) {
            acceptedLatency = latency
            stopCompleted = true
            stopInProgress = false
            (stopLock as java.lang.Object).notifyAll()
        }
        return StopReport(acceptedAt = stoppedAt!!, acceptedLatencyMillis = latency)
    }

    fun isStopped(): Boolean = stoppedAt != null

    fun stoppedAt(): Long? = stoppedAt

    fun <T> withCommitLock(block: () -> T): T = synchronized(commitLock, block)

    /**
     * Claims the right to dispatch. Returns false (and counts a forbidden
     * dispatch) when the latch is set, unless [allowWhileStopped] is enabled by a
     * test-only mutation.
     */
    fun beginDispatch(allowWhileStopped: Boolean = false): Boolean =
        synchronized(lock) {
            if (stoppedAt != null && !allowWhileStopped) {
                dispatchCountAfterStop++
                return false
            }
            inFlight = InFlight()
            true
        }

    /** Closes an in-flight dispatch and records its finish time after a stop. */
    fun endDispatch() {
        synchronized(lock) {
            val flight = inFlight ?: return
            val stopAt = flight.stopAt
            if (stopAt != null) inFlightFinish = clock.now() - stopAt
            inFlight = null
        }
    }

    val metrics: StopMetrics
        get() = synchronized(lock) {
            StopMetrics(
                acceptedLatencyMillis = acceptedLatency,
                dispatchesAfterStop = dispatchCountAfterStop,
                inFlightFinishMillis = inFlightFinish,
            )
        }
}
