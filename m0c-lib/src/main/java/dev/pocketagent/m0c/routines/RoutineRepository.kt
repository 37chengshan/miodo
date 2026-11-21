/*
 * W4b: what the UI needs from saved routes, with no Compose in it.
 *
 * The owner's side of this feature is a list ("常用任务"), a save button and a delete. All three are here as state and
 * calls, so the UI layer only has to draw them. The two switches that decide whether the feature does anything are
 * preferences, not fields: a saved route must not start replaying because a process restarted mid-task.
 */
package dev.pocketagent.m0c.routines

import dev.pocketagent.routines.Routine
import dev.pocketagent.routines.RoutineMatch
import dev.pocketagent.routines.RoutineStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * The preference keys the UI's switches write. Read by [RoutineSettings]; never by the store.
 */
object RoutinePreferenceKeys {
    /**
     * Whether a saved route may be replayed for a matching task at all. **Off by default**, for the reason the
     * accessibility-repair switch is off by default: a feature that replays actions on the owner's phone should be
     * turned on by the owner, not discovered by them.
     */
    const val REPLAY_ENABLED = "routines.replay.enabled"

    /**
     * Whether a successful run is saved as a route by itself. **Off by default**: a route records what a task did, and
     * a person may not want their phone keeping a script of it.
     */
    const val RECORD_ENABLED = "routines.record.enabled"

    /** Two stops in a row, and the route is not offered again. Mirrors [Routine.STALE_AFTER] for the report. */
    const val STALE_AFTER = 2
}

/** The two switches, as a plain value the replay path can read without a Context. */
data class RoutineSettings(
    val replayEnabled: Boolean = false,
    val recordEnabled: Boolean = false,
) {
    companion object {
        /** Defaults: both off. A missing preference is "the owner has not said yes". */
        fun from(read: (String) -> Boolean): RoutineSettings = RoutineSettings(
            replayEnabled = read(RoutinePreferenceKeys.REPLAY_ENABLED),
            recordEnabled = read(RoutinePreferenceKeys.RECORD_ENABLED),
        )
    }
}

/** One row of the 常用任务 list. */
data class RoutineRow(
    val id: String,
    val name: String,
    val appPackage: String,
    val steps: Int,
    val parameters: List<String>,
    val runs: Int,
    val ok: Int,
    /** True when the route has stopped too often to be offered; the row still lists it, greyed, so it can be deleted. */
    val stale: Boolean,
    val lastStopReason: String?,
    /** For ordering: what the owner last did with this route. */
    val lastUsedAt: Long,
)

/**
 * The saved routes as state, for the UI.
 *
 * Every call reloads from the store rather than keeping a second copy in memory: the list is small, and a second copy is
 * a thing that can disagree with the file the replay reads.
 */
class RoutineRepository(
    root: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val store = RoutineStore(root, clock)
    private val _rows = MutableStateFlow<List<RoutineRow>>(emptyList())

    /** The 常用任务 list, newest first. */
    val rows: StateFlow<List<RoutineRow>> = _rows.asStateFlow()

    /**
     * Re-reads the files; call on start and after any change.
     *
     * Stale routes sort last rather than being hidden: the owner needs to see the route that stopped working in order to
     * decide whether to re-record or delete it, and a route that silently vanishes is a route they cannot fix.
     */
    fun refresh(): List<RoutineRow> {
        val rows = store.all().map(::row).sortedWith(compareBy({ it.stale }, { -it.lastUsedAt }))
        _rows.value = rows
        return rows
    }

    /** Saves one route by hand (a 存为常用任务 from a run the owner chose to keep). */
    fun save(routine: Routine): Boolean = store.save(routine).also { if (it) refresh() }

    /** Deletes one; returns whether there was a file. */
    fun delete(appPackage: String, id: String): Boolean = store.delete(appPackage, id).also { if (it) refresh() }

    /** Records the outcome of a replay and refreshes, so the list shows a route going stale as it happens. */
    fun recordRun(routine: Routine, succeeded: Boolean, step: Int?, reason: dev.pocketagent.routines.RoutineStopReason?) {
        store.recordRun(routine.appPackage, routine.id, succeeded, step, reason)
        refresh()
    }

    /**
     * The route a task should offer, if any, as a one-line proposal for the planner.
     *
     * Returns null when replay is off, which is the default: the loop then runs exactly as it does today.
     */
    fun proposalFor(task: String, pkg: String, settings: RoutineSettings): Routine? {
        if (!settings.replayEnabled) return null
        return RoutineMatch.best(store.all(), task, pkg, clock())
    }

    private fun row(routine: Routine): RoutineRow = RoutineRow(
        id = routine.id,
        name = routine.name,
        appPackage = routine.appPackage,
        steps = routine.steps.size,
        parameters = routine.params,
        runs = routine.runs,
        // The route file counts runs and the current losing streak, not a lifetime tally of successes: the streak resets
        // on any success, so "runs minus streak" is only right when the streak is the tail. A route that succeeded
        // after failing reads as a success here, which is the useful fact and the honest one.
        ok = if (routine.failuresInARow == 0 && routine.runs > 0) routine.runs else routine.runs - routine.failuresInARow,
        stale = routine.stale,
        lastStopReason = routine.lastStopReason,
        lastUsedAt = routine.updatedAt,
    )
}
