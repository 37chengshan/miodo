/*
 * Ported from Mika, commits 2fa4e1a3 and 82b08529 (Apache-2.0; see third_party/mika/LICENSE and NOTICE).
 *   Project: wangzan101/Mika
 *   Source:  core/src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenSession.kt (blankTree / snapshot retry)
 *
 * Changes from upstream:
 *  - Mika's ScreenSnapshot becomes our Observation, and "named elements" are our visible labels; the
 *    judgement itself — retry a blank tree once, but never a window the system reports unreadable — is
 *    unchanged.
 *  - the retry returns the *later* read, not the earlier one: our action binding compares the plan's stamp
 *    with the backend's current stamp, so keeping a superseded generation would make every action stale.
 */
package dev.pocketagent.agent.display

import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.contracts.withoutBlockedApp

/**
 * A tree that came back blank is re-read once before it is judged.
 *
 * A window that has just switched, is repainting, or has not been handed to the accessibility service yet
 * reads as an empty tree for a moment. One short re-read is far cheaper than what a blank verdict does next:
 * the picture pass (a capture plus OCR) or a "screen is unreadable" wait. A window the system reports
 * unreadable, or the app not being in front at all, is *not* this case — that is a persistent state, so a
 * re-read only burns time on every read of that app.
 */
internal object BlankReadRetry {

    /** How long to wait before the one re-read: enough for a redraw or a root handoff, not a user-visible pause. */
    const val WAIT_MS = 300L

    /**
     * True when this read's tree shows nothing a person could name, so it is worth one re-read.
     *
     * Deliberately narrow, and Mika's rule: the app's window must be in front and readable, and either no
     * element belongs to it or at most one does and none has a label. Everything else — no window (the
     * backend's "not observable"), another app in front, a blocked or sensitive read — is a verdict about
     * *this* screen, not a transient flicker.
     */
    /** One package: the shape every existing caller and test uses. */
    fun isBlankTree(observation: Observation, packageName: String, displayId: Int): Boolean =
        isBlankTree(observation, setOf(packageName), displayId)

    /**
     * The same judgement for a run that may act on several packages (TOOLS-1124 A1–A3).
     *
     * A blank tree of *any* allowed package is worth the one re-read; a blank tree of an app the run may not act on
     * is not this case at all (it is OTHER_APP_IN_FRONT, a verdict the loop reports rather than retries).
     */
    fun isBlankTree(observation: Observation, packageNames: Set<String>, displayId: Int): Boolean {
        // A backend answering "not observable" says so with a negative generation: that is a state, not a blink.
        if (observation.generation < 0 || observation.contentVersion < 0) return false
        if (!observation.isOnDisplay(displayId)) return false
        val safe = observation.withoutBlockedApp()
        if (safe.blockedApp) return false
        // No window of the task's app in front: the system (or the backend) reported it gone or unreadable.
        val window = ObservationFacts.foregroundWindow(safe) ?: return false
        if (window.pkg !in packageNames) return false
        val inWindow = safe.elements.filter { it.pkg == window.pkg && it.windowId == window.windowId }
        if (inWindow.isEmpty()) return true
        val named = inWindow.count { !it.label.isNullOrBlank() }
        return named == 0 && inWindow.size <= 1
    }

    /**
     * [observation] itself when its tree is readable, else the one re-read that follows [WAIT_MS].
     *
     * The re-read's result is returned even when it is blank again: it is the current state of the screen,
     * and the caller's stamp binding must point at the same generation the backend last handed out.
     */
    suspend fun read(
        observation: Observation,
        packageNames: Set<String>,
        displayId: Int,
        pause: suspend (Long) -> Unit,
        reread: () -> Observation,
    ): Observation {
        if (!isBlankTree(observation, packageNames, displayId)) return observation
        pause(WAIT_MS)
        return reread()
    }

    /** One package: the shape every existing caller and test uses. */
    suspend fun read(
        observation: Observation,
        packageName: String,
        displayId: Int,
        pause: suspend (Long) -> Unit,
        reread: () -> Observation,
    ): Observation = read(observation, setOf(packageName), displayId, pause, reread)
}
