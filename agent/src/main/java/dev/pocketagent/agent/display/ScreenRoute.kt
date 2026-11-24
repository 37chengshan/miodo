package dev.pocketagent.agent.display

/**
 * Whether the screen a run is working on is still *its* screen, and whether a change on it was planned.
 *
 * Two contracts, both requested by W5A (cross-app runs) and both stated here rather than inside the loop so they
 * are testable without a device:
 *
 *  1. **Ownership is the screen, never the front package.** A run that walks Settings → Network → Wi-Fi on one
 *     virtual display sees three foreground windows, and none of them means "the run lost its screen". What does
 *     mean that is a different display, or an observation backend that was rebuilt under it — display ids are
 *     recycled, so the number alone is not the identity.
 *  2. **A planned app switch is not a stall.** When the loop deliberately opens another app (W5A's `switch(app)`),
 *     the window changes and the screen is briefly identical while the new app starts. Those reads must not count
 *     towards the identical-screen limit, or a legitimate switch would end the run with STRANDED — the failure
 *     that limit exists to catch, applied to the wrong event.
 *
 * This file is the *interface*: W5A fills [ScreenRoute] from the observation it already has and calls
 * [ScreenWatch.planSwitch] before it opens the next app. Nothing here opens an app.
 */
data class ScreenRoute(
    /** The display this run is bound to; 0 is the owner's own screen. */
    val displayId: Int,
    /**
     * The observation backend's incarnation, or null when the caller only knows the display.
     *
     * This is what makes "the same screen" mean something after a lease was replaced: a rebuilt backend is a new
     * incarnation, so a read from it is not the screen the run was driving — even though the display id may be
     * identical, because the platform hands the number out again.
     */
    val incarnation: String?,
) {
    /** True when [other] is the same screen this run is on. */
    fun sameScreenAs(other: ScreenRoute): Boolean =
        displayId == other.displayId && incarnation == other.incarnation

    companion object {
        /** The owner's own screen: display 0, and the only place no incarnation exists. */
        val OwnerScreen = ScreenRoute(displayId = 0, incarnation = null)

        /** The route an observation came from — the only constructor a caller should need. */
        fun of(observation: dev.pocketagent.contracts.Observation): ScreenRoute =
            ScreenRoute(observation.displayId, observation.incarnation)
    }
}

/** What a screen change turned out to be. */
enum class ScreenChange {
    /** The same screen, still ours: ordinary progress, so the identical-screen counter may move. */
    Progress,

    /**
     * A different screen, or a rebuilt backend. The run is no longer looking at what it thinks it is, and has to
     * re-establish where it is before acting — the loop's own NO_VIEW path is what does that.
     */
    Lost,

    /** A switch the loop itself asked for: not a stall, and not a loss. */
    Planned,
}

/**
 * The screen a run is on, and the planned switches it has made.
 *
 * One instance per run. Not thread-safe on purpose: a run's loop is one thread, and its switches happen between
 * two of its turns.
 */
class ScreenWatch(private val start: ScreenRoute) {

    /** How many switches this run asked for, for the record and for a test. */
    var switches: Int = 0
        private set

    /**
     * How many reads after a planned switch still belong to that switch. Two covers a launch: the animation shows
     * the old screen, then the new one paints. A third identical read is a real stall and must count again.
     */
    private var plannedRemaining = 0

    /** The route the run is on now. */
    private var current: ScreenRoute = start

    /** W5A: the loop is about to open another app deliberately. The next reads are not a stall. */
    fun planSwitch() {
        switches++
        plannedRemaining = PLANNED_READS
    }

    /** The gate was rebuilt for another app and [observed] is its first read: that is the run's screen from here. */
    fun arrivedAt(observed: ScreenRoute) {
        current = observed
    }

    /** Where the run believes it is, so a caller can log or compare without reaching into the loop. */
    fun route(): ScreenRoute = current

    /** Classifies the screen a read just came from. */
    fun classify(observed: ScreenRoute): ScreenChange {
        if (plannedRemaining > 0) {
            plannedRemaining--
            // The screen it arrived at is its screen: an arrival is what the switch was for.
            current = observed
            return ScreenChange.Planned
        }
        return if (observed.sameScreenAs(current)) ScreenChange.Progress else ScreenChange.Lost
    }

    private companion object {
        /** Two reads after a planned switch still belong to the switch. */
        const val PLANNED_READS = 2
    }
}
