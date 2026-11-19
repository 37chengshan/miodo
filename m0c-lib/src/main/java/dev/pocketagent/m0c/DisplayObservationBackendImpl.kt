package dev.pocketagent.m0c

import dev.pocketagent.contracts.DisplayObservationBackend
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.displayProblem
import dev.pocketagent.contracts.WindowType
import java.util.UUID

/**
 * VD-MB-S3 round 2: the observation backend a virtual display gets.
 *
 * It is **bound**: one display, one lease, one backend incarnation, for its whole life. Everything it reports is
 * read from `windowsOnAllDisplays[displayId]`, and every element it hands out carries that display — so a target
 * resolved against it cannot be satisfied by an identically-named element on another screen.
 *
 * Fail-closed by construction. [currentStamp] goes null the moment the display has no readable window, the lease is
 * released, or the service stops reporting the display; the engine treats a null stamp as "not observable" and
 * refuses rather than dispatching against a screen it can no longer see. [close] is idempotent and a closed backend
 * stays unobservable forever, so a reused display id cannot be observed through a dead instance.
 */
class DisplayObservationBackend(
    private val service: M0cService,
    override val displayId: Int,
    private val leaseId: String,
    private val targetPkg: String,
    private val timeoutMillis: Long = 8_000L,
) : DisplayObservationBackend {

    /** This backend's identity; a reconnect produces a new one, which is what invalidates an old approval. */
    val incarnation: String = UUID.randomUUID().toString()

    @Volatile private var closed = false

    @Volatile private var stamp: ObservationStamp? = null

    @Volatile private var generation = 0L

    @Volatile private var contentVersion = 0L

    override fun currentStamp(): ObservationStamp? = if (closed) null else stamp

    override fun latestGeneration(): Long? = if (closed) null else generation

    override fun latestContentVersion(): Long? = if (closed) null else contentVersion

    /** Release the binding: from here on this backend answers "not observable", whatever the display does. */
    fun close() {
        closed = true
        stamp = null
    }

    override fun observe(taskId: String, epoch: Long): Observation {
        if (closed) return empty(taskId, epoch)

        // FIX3: an app that has just been opened answers with a window whose root has no elements yet — the
        // layout has not run. Reading it once made the task look unobservable at exactly the moment it was most
        // observable, so a window with no content is worth waiting a moment for, up to the same ceiling the
        // backend already uses for its own waits.
        val deadline = System.currentTimeMillis() + timeoutMillis
        var captured = runCatching { service.captureAppWindowsOn(displayId) }.getOrNull().orEmpty()
        while (captured.none { it.elements.isNotEmpty() } && System.currentTimeMillis() < deadline) {
            if (captured.isEmpty()) break
            Thread.sleep(50)
            captured = runCatching { service.captureAppWindowsOn(displayId) }.getOrNull().orEmpty()
        }
        // No window at all means the display is gone, is empty, or the lease died — all "not observable".
        if (captured.isEmpty()) {
            stamp = null
            return empty(taskId, epoch)
        }
        // FIX3: "active" is the window the *platform* marks as such. On a virtual display nothing marks the
        // task's window active — the owner's screen holds the real focus — so a window that is plainly on
        // screen is `active=false`. Choosing by that flag alone then picked a window with no readable
        // elements and reported the task as unobservable, which looked like the observation layer losing data.
        //
        // Prefer the active window, but fall back to any window that actually has elements: an empty window is
        // not a screen, and the topmost window with content is what "the screen the owner would see" means.
        val active = captured.lastOrNull { it.active && it.elements.isNotEmpty() }
            ?: captured.lastOrNull { it.elements.isNotEmpty() }
            ?: captured.lastOrNull()
        if (active == null) {
            stamp = null
            return empty(taskId, epoch)
        }
        // Whatever the backend can see must be on this display; anything else means the read straddled screens.
        // `displayProblem` is the same rule the tests hold, so the two cannot drift.
        if (captured.any { it.displayId != displayId }) {
            stamp = null
            return empty(taskId, epoch)
        }
        val elements = active.elements.map { it.copy(displayId = displayId) }
        val windows = captured.map {
            Window(
                pkg = it.pkg,
                type = WindowType.APPLICATION,
                ownedByUs = false,
                activity = it.activity,
                windowId = it.windowId,
                displayId = displayId,
            )
        }
        val nextGeneration = ++generation
        contentVersion = service.currentContentVersion()
        val observation = Observation(
            taskId = taskId,
            epoch = epoch,
            capturedAt = System.currentTimeMillis(),
            generation = nextGeneration,
            contentVersion = contentVersion,
            incarnation = incarnation,
            displayId = displayId,
            windows = windows,
            elements = elements,
            capabilities = emptyList(),
        )
        if (observation.displayProblem(displayId) != null) {
            stamp = null
            return empty(taskId, epoch)
        }
        stamp = observation.stamp()

        // FIX3: this used to drop every element when the window was not the one package the backend was built
        // for. That rule made sense when the only actor was the M0 target script; the general loop drives whatever
        // app the plan named, so the check is what turned a readable screen into `elements=0` and a task that
        // reported itself unobservable. The app the run may touch is already enforced twice — by the launch gate
        // (`LaunchTarget`) and by the engine's own binding — so a second copy here is both redundant and wrong.
        return observation
    }

    /** The "not observable" answer: the display is kept (so the engine knows which one), nothing is readable. */
    private fun empty(taskId: String, epoch: Long) = Observation(
        taskId = taskId,
        epoch = epoch,
        capturedAt = System.currentTimeMillis(),
        generation = ++generation,
        contentVersion = contentVersion,
        incarnation = incarnation,
        displayId = displayId,
        windows = emptyList(),
        elements = emptyList(),
        capabilities = emptyList(),
    )
}
