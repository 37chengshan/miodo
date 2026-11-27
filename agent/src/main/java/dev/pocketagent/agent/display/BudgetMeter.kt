package dev.pocketagent.agent.display

import dev.pocketagent.contracts.Clock

/**
 * What one **task** may spend, across every loop it runs (TOOLS-1124 c12 requirement 2).
 *
 * The previous attempt shared an immutable `LoopBudget` between the first segment and its continuation, which reads
 * as "one budget" and is not: both segments received the whole allowance, so an escaped task got sixty turns and
 * twenty minutes twice. A value type cannot express "what is left"; this can, because it is the one mutable object
 * both segments report into.
 *
 * Two numbers, and both follow the loop's existing measures:
 *  - **turns** are the loop's own turns (one model call each), added as each segment uses them;
 *  - **duration** is wall time *with every wait for a person removed* — the same [PausableClock] arithmetic the loop
 *    already uses, so an owner taking a minute to answer a question does not spend the task's twenty minutes.
 *
 * Not thread-safe on purpose: a task's segments run one after another on the loop's single dispatcher, and a segment
 * hands over only when it has stopped.
 */
class BudgetMeter(
    /** The whole task's allowance, not one segment's. */
    val limit: LoopBudget = LoopBudget(),
    private val clock: Clock = WallClock,
) {

    private var turnsUsed = 0
    private var graceTurns = 0

    /** Whether this task has had its one grace (see [grantGrace]). */
    var graceGranted = false
        private set

    /**
     * Once per task: turns to act on the answer to a question asked on the last turn. Counted here so the next
     * segment inherits them; false when the task already had its grace.
     */
    fun grantGrace(turns: Int): Boolean {
        if (graceGranted) return false
        graceGranted = true
        graceTurns = turns
        return true
    }
    private var pausedTotalMs = 0L
    private var pausedSince: Long? = null
    private var startedAt: Long? = null

    /** The turns every segment so far has spent. */
    fun turns(): Int = turnsUsed

    /** Charge [count] turns (the loop reports its own count as it goes). */
    fun spendTurns(count: Int = 1) {
        turnsUsed += count
    }

    /** Turns this task has left. Never negative: the loop's own check is `turns >= max`. */
    fun turnsLeft(): Int = (limit.maxTurns + graceTurns - turnsUsed).coerceAtLeast(0)

    /**
     * The task's own elapsed time, with waits for a person removed.
     *
     * Null before the first [begin] — a meter is created by the session before any segment exists, and "no time has
     * passed" is a different statement from "zero".
     */
    fun elapsedMs(): Long {
        val start = startedAt ?: return 0L
        val running = pausedSince?.let { clock.now() - it } ?: 0L
        return (clock.now() - start - pausedTotalMs - running).coerceAtLeast(0L)
    }

    /** Wall-clock time left for this task. */
    fun timeLeftMs(): Long = (limit.maxDurationMs - elapsedMs()).coerceAtLeast(0L)

    /** Whether the task has spent everything, whichever limit came first. */
    fun exhausted(): Boolean = turnsLeft() == 0 || elapsedMs() >= limit.maxDurationMs

    /** Which limit the task has reached, or null. */
    fun spentLimit(): LoopHandback? = when {
        turnsLeft() == 0 -> LoopHandback.TURNS
        timeLeftMs() == 0L -> LoopHandback.TIME
        else -> null
    }

    /** A segment is starting. Called once per segment; the first call starts the task's clock. */
    fun begin() {
        if (startedAt == null) startedAt = clock.now()
    }

    /**
     * A wait for somebody else is starting or ending.
     *
     * Depth-counted for the same reason [PausableClock] is: an unlock wait can nest inside an owner wait, and the
     * inner one ending must not resume the outer one's charge.
     */
    fun pause() {
        if (pausedDepth++ == 0) pausedSince = clock.now()
    }

    fun resume() {
        if (pausedDepth == 0) return
        if (--pausedDepth > 0) return
        val since = pausedSince ?: return
        pausedTotalMs += clock.now() - since
        pausedSince = null
    }

    private var pausedDepth = 0

    /**
     * A [LoopBudget] for the *next* segment: the task's remaining turns and time, the detectors unchanged.
     *
     * A segment built from this cannot spend what the previous one already used, which is the whole point. The
     * detectors (identical screens, refreshes, stalls, mechanical refusals) are per segment on purpose: a new segment
     * starts with a screen it has never read, so the previous segment's counts say nothing about it.
     */
    fun budgetForNextSegment(remainingTurnsHint: Int? = null): LoopBudget = limit.copy(
        maxTurns = remainingTurnsHint?.coerceAtMost(turnsLeft()) ?: turnsLeft(),
        maxDurationMs = timeLeftMs(),
    )

    companion object {
        /** The wall clock a device uses; a test injects its own. */
        val WallClock: Clock = object : Clock {
            override fun now(): Long = System.currentTimeMillis()
        }
    }
}
