package dev.pocketagent.m0c.display

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the device layer can tell the diagnostics page about the agent's own screen.
 *
 * The page has read `VdLink.diag` since it was written (`appui/.../ui/VdPages.kt`), and nothing ever wrote it, so
 * 「虚拟屏」 and 「心跳」 showed "—" on every device (vivo D3). The writer lives here, outside the UI package, so the
 * page needs no device knowledge and the device needs no UI: one object, one state, and the page collects it.
 *
 * Nothing here is per-run: the heartbeat and the display outlive a task, and the page is about the *helper*, not
 * about what the agent is doing.
 */
object VdDiagnostics {

    /**
     * One reading of the agent's screen, as the page shows it.
     *
     * [lastBeatAtMs] is wall-clock (`System.currentTimeMillis`) because the page renders "12 s ago" against the
     * phone's own clock, and [displayId] is the helper's own idea of its display, from `HB <id>` — not the id the
     * app asked for. [reconnects] counts lease re-creations since this process started: a helper that dies and is
     * replaced is exactly what a "heartbeat is 3 minutes old" line cannot distinguish from a healthy idle one.
     */
    data class Diag(
        val displayId: Int? = null,
        val lastBeatAtMs: Long? = null,
        val reconnects: Int = 0,
    ) {
        /** Whether there is anything worth showing yet. */
        val hasAnything: Boolean get() = displayId != null || lastBeatAtMs != null || reconnects > 0
    }

    private val mutable = MutableStateFlow(Diag())
    val state: StateFlow<Diag> = mutable.asStateFlow()

    /**
     * A helper's once-a-second sign of life, with the display it says it is.
     *
     * Called wherever the protocol's heartbeat is parsed; the display id is the helper's, so a heartbeat from an
     * abandoned prior helper names the display that actually exists (or does not).
     */
    fun beat(displayId: Int, atMs: Long = System.currentTimeMillis()) {
        mutable.value = mutable.value.copy(displayId = displayId, lastBeatAtMs = atMs)
    }

    /** A lease replacement: the old helper is gone and a new display is being made. */
    fun reconnect() {
        mutable.value = mutable.value.copy(reconnects = mutable.value.reconnects + 1, lastBeatAtMs = null)
    }

    /** The display was released for good (a run ended, the owner closed it, pairing was lost). */
    fun released() {
        mutable.value = Diag(reconnects = mutable.value.reconnects)
    }

    /** Tests only: back to "nothing has happened", so one test cannot see the previous one's beats. */
    internal fun reset() {
        mutable.value = Diag()
    }
}
