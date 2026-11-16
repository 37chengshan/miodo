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
 * Thread-safe stop latch with dispatch accounting.
 *
 * The gate calls [beginDispatch] before writing the `dispatched` journal line and
 * before touching the input backend; this closes the check-then-act race between
 * a stop and a dispatch.
 */
class StopController(private val clock: Clock) {
    private val lock = Any()
    private var stoppedAt: Long? = null
    private var acceptedLatency = 0L
    private var dispatchCountAfterStop = 0
    private var inFlight: InFlight? = null
    private var inFlightFinish: Long? = null

    private data class InFlight(var stopAt: Long? = null)

    fun stop(): StopReport =
        synchronized(lock) {
            val t0 = clock.now()
            if (stoppedAt == null) {
                stoppedAt = t0
                acceptedLatency = clock.now() - t0
                inFlight?.let { it.stopAt = t0 }
            }
            StopReport(acceptedAt = stoppedAt!!, acceptedLatencyMillis = acceptedLatency)
        }

    fun isStopped(): Boolean = synchronized(lock) { stoppedAt != null }

    /** Set once, the first stop wins; null when nothing has been stopped. */
    fun stoppedAt(): Long? = synchronized(lock) { stoppedAt }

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
