package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Capability
import dev.pocketagent.contracts.CapabilityStatus
import dev.pocketagent.contracts.DisplayObservationBackend
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.displayProblem
import dev.pocketagent.contracts.withoutBlockedApp
import dev.pocketagent.contracts.WindowType
import java.util.UUID

/**
 * Pure JVM builder for a rootless-window observation (F07): when Android withholds an accessibility node tree
 * (`root == null`) for a protected/sensitive screen, a window whose package and pixel bounds are still known is
 * returned with `treeProblem = null` and `elements = emptyList()` so the loop's OCR fallback can read the frame.
 */
internal object RootlessObservation {
    fun build(
        taskId: String,
        epoch: Long,
        capturedAt: Long,
        generation: Long,
        contentVersion: Long,
        incarnation: String,
        displayId: Int,
        rootlessApps: List<CapturedWindow>,
        imeWindows: List<Window> = emptyList(),
        capabilities: List<Capability> = emptyList(),
    ): Observation? {
        if (rootlessApps.isEmpty()) return null
        if (rootlessApps.any { it.displayId != displayId }) return null
        val appWindows = rootlessApps.mapNotNull { w ->
            val bounds = Bounds.orNull(w.rootLeft, w.rootTop, w.rootRight, w.rootBottom)
                ?.takeIf { it.right > it.left && it.bottom > it.top }
                ?: return@mapNotNull null
            Window(
                pkg = w.pkg,
                type = WindowType.APPLICATION,
                ownedByUs = false,
                activity = w.activity,
                windowId = w.windowId,
                displayId = displayId,
                bounds = bounds,
            )
        }
        if (appWindows.isEmpty()) return null
        val validIme = imeWindows.filter {
            it.displayId == displayId && it.type == WindowType.INPUT_METHOD && it.bounds != null
        }
        val obs = Observation(
            taskId = taskId,
            epoch = epoch,
            capturedAt = capturedAt,
            generation = generation,
            contentVersion = contentVersion,
            incarnation = incarnation,
            displayId = displayId,
            windows = appWindows + validIme,
            elements = emptyList(),
            treeProblem = null,
            capabilities = capabilities,
        ).withoutBlockedApp()
        if (obs.displayProblem(displayId) != null) return null
        return obs
    }
}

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

    /** b16: the "this display is gone" line is worth saying once, not once per read. */
    @Volatile private var goneLogged = false

    /**
     * Packages already observed on this display with a real application window and 0 accessibility elements across
     * the initial layout grace window (e.g. WeChat on virtual displays). Subsequent reads short-circuit in <=100ms
     * so OCR fallback takes over immediately instead of stalling 8s on every openApp/peek/snapshot.
     */
    private val knownEmptyTreePackages = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun observe(taskId: String, epoch: Long): Observation {
        if (closed) return empty(taskId, epoch)
        // b16: a display the platform no longer has cannot be read, and waiting the full ceiling for it is the
        // eight-second stall the device showed four times in a row. This is the *only* early exit: a display that
        // still exists but has no window yet keeps the old waiting rule untouched (cold starts, transitions).
        // The rule is [DisplayReads]'s, so the "gone" answer and the "no window yet" wait can be tested as values
        // rather than argued about from a device log.
        val displayPresent = service.displayExists(displayId)
        if (dev.pocketagent.m0c.display.DisplayReads.onEmptyCapture(displayPresent, elapsedMs = 0, ceilingMs = timeoutMillis) ==
            dev.pocketagent.m0c.display.DisplayReads.ReadAction.ReturnEmpty && !displayPresent
        ) {
            if (dev.pocketagent.m0c.display.DisplayReads.shouldLogGone(goneLogged, displayExists = false)) {
                goneLogged = true
                android.util.Log.i("M0C", "vd-observe display=$displayId gone")
            }
            stamp = null
            return empty(taskId, epoch)
        }

        // FIX3: an app that has just been opened answers with a window whose root has no elements yet — the
        // layout has not run. Reading it once made the task look unobservable at exactly the moment it was most
        // observable, so a window with no content is worth waiting a moment for, up to the same ceiling the
        // backend already uses for its own waits.
        val deadline = System.currentTimeMillis() + timeoutMillis
        var captured = service.tryCaptureAppWindowsOn(displayId)
        // A window whose `root` is null is not an empty display and waiting cannot hand it a tree. When the
        // platform withholds the node tree on a protected/sensitive screen (F07), keep the window's package and
        // bounds with `treeProblem = null` so the OCR fallback can read the screen; only when neither package nor
        // bounds can be resolved does it fall back to `window_without_root`.
        if (captured.isEmpty() && service.lastCaptureRootless &&
            dev.pocketagent.m0c.display.DisplayReads.onEmptyCapture(
                displayPresent, elapsedMs = 0, ceilingMs = timeoutMillis, rootMissing = true,
            ) == dev.pocketagent.m0c.display.DisplayReads.ReadAction.ReturnEmpty
        ) {
            val rootless = service.captureRootlessAppWindowsOn(displayId, targetPkg)
            if (rootless.isNotEmpty()) {
                val imeWindows = service.captureInputMethodWindowsOn(displayId)
                val nextGen = ++generation
                contentVersion = service.currentContentVersion()
                val built = RootlessObservation.build(
                    taskId = taskId,
                    epoch = epoch,
                    capturedAt = System.currentTimeMillis(),
                    generation = nextGen,
                    contentVersion = contentVersion,
                    incarnation = incarnation,
                    displayId = displayId,
                    rootlessApps = rootless,
                    imeWindows = imeWindows,
                )
                if (built != null) {
                    stamp = built.stamp()
                    android.util.Log.i(
                        "M0C",
                        "vd-observe display=$displayId rootless_with_bounds windows=${built.windows.joinToString { it.pkg }}; allowing ocr",
                    )
                    return built
                }
            }
            stamp = null
            android.util.Log.i(
                "M0C",
                "vd-observe display=$displayId tree_problem=window_without_root; not waiting capture=${service.lastCaptureNote}",
            )
            return empty(taskId, epoch, treeProblem = "window_without_root")
        }
        // The topmost window is the one that counts: mid-transition (a tap that opened a sub-page) the new window
        // is on top but not laid out yet, while the page under it still has content.
        //
        // An **empty** capture is the same situation, not a different one. On the device a tap that opened
        // `NetworkProviderSettings` produced exactly one empty read and then nothing: the old rule broke out of
        // the loop immediately on empty (`if (captured.isEmpty()) break`), the caller got an empty observation,
        // and the run reported "I cannot read the screen" while the page was already up. The window set is
        // rebuilt during a display transition, so "no windows this instant" means "ask again", and only running
        // out of time means the display is really gone.
        var emptyWindowSinceMs: Long? = null
        var emptyWindowPkg: String? = null
        while ((captured.isEmpty() || captured.lastOrNull()?.elements.isNullOrEmpty()) &&
            System.currentTimeMillis() < deadline
        ) {
            val topWindow = captured.lastOrNull()
            if (topWindow != null && topWindow.elements.isEmpty()) {
                val nowMs = System.currentTimeMillis()
                if (emptyWindowPkg != topWindow.pkg || emptyWindowSinceMs == null) {
                    emptyWindowPkg = topWindow.pkg
                    emptyWindowSinceMs = nowMs
                }
                val knownEmpty = topWindow.pkg in knownEmptyTreePackages
                val limitMs = dev.pocketagent.m0c.display.DisplayReads.emptyTreeCeilingMs(knownEmpty, timeoutMillis)
                val waitedMs = (nowMs - emptyWindowSinceMs).coerceAtLeast(0L)
                if (waitedMs >= limitMs) {
                    knownEmptyTreePackages.add(topWindow.pkg)
                    android.util.Log.i(
                        "M0C",
                        "vd-observe display=$displayId empty_tree_short_circuit pkg=${topWindow.pkg} " +
                            "waitedMs=$waitedMs limitMs=$limitMs known=$knownEmpty",
                    )
                    break
                }
            } else {
                emptyWindowSinceMs = null
                emptyWindowPkg = null
            }
            // An empty capture has two causes with the same answer — ask again — and the device showed both:
            // the window set is being rebuilt, or a window is on the display but its `root` has not been handed
            // to the accessibility service yet. `lastCaptureNote` is which one it was.
            Thread.sleep(50)
            captured = service.tryCaptureAppWindowsOn(displayId)
        }
        // No window at all *after waiting the whole ceiling* means the display is gone, is empty, or the lease
        // died — all "not observable". This is now the only way to reach it.
        //
        // The distinction this line makes matters to the owner: `capture=wNNN=no_root` means the page is there
        // and the service was never handed its content (the device showed this for 24 s on the Wi-Fi page),
        // while an empty inventory means nothing is on the display at all. Both end as "not observable" here —
        // there is genuinely nothing to read — but the reason travels in the log instead of being guessed.
        if (captured.isEmpty()) {
            if (service.lastCaptureRootless) {
                val rootless = service.captureRootlessAppWindowsOn(displayId, targetPkg)
                if (rootless.isNotEmpty()) {
                    val imeWindows = service.captureInputMethodWindowsOn(displayId)
                    val nextGen = ++generation
                    contentVersion = service.currentContentVersion()
                    val built = RootlessObservation.build(
                        taskId = taskId,
                        epoch = epoch,
                        capturedAt = System.currentTimeMillis(),
                        generation = nextGen,
                        contentVersion = contentVersion,
                        incarnation = incarnation,
                        displayId = displayId,
                        rootlessApps = rootless,
                        imeWindows = imeWindows,
                    )
                    if (built != null) {
                        stamp = built.stamp()
                        android.util.Log.i(
                            "M0C",
                            "vd-observe display=$displayId rootless_with_bounds_after_wait windows=${built.windows.joinToString { it.pkg }}; allowing ocr",
                        )
                        return built
                    }
                }
            }
            stamp = null
            android.util.Log.i(
                "M0C",
                "vd-observe display=$displayId empty after ${timeoutMillis}ms; not observable " +
                    "known=${service.displayInventory()} capture=${service.lastCaptureNote}",
            )
            return empty(taskId, epoch)
        }
        // FIX3: "active" is the window the *platform* marks as such. On a virtual display nothing marks the
        // task's window active — the owner's screen holds the real focus — so a window that is plainly on
        // screen is `active=false`. Choosing by that flag alone then picked a window with no readable
        // elements and reported the task as unobservable, which looked like the observation layer losing data.
        //
        // Prefer the active window, but fall back to any window that actually has elements: an empty window is
        // not a screen, and the topmost window with content is what "the screen the owner would see" means.
        // `captured` is sorted by layer, so the last window with content is the topmost one the owner would see.
        // The `active` flag is not used to choose: on a virtual display it can still sit on the page a tap just
        // left, and reading that page would plan against a screen that is no longer in front.
        // The same rule the main-display backend uses, in one place: topmost window with content, the active
        // flag only breaking a tie. Two backends deciding this separately is how they drifted apart once already.
        val facts = captured.map {
            dev.pocketagent.engine.WindowFacts(
                pkg = it.pkg,
                windowId = it.windowId,
                layer = it.layer,
                active = it.active,
                focused = it.focused,
                elements = it.elements.size,
            )
        }
        val picked = dev.pocketagent.engine.ActiveWindowChoice.choose(facts)
        val active = picked?.let { p -> captured.firstOrNull { it.windowId == p.windowId } }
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
        // B1: what covers the page (the same app's tooltip or popup above it) is read with the page.
        val elements = (active.elements + dev.pocketagent.engine.ActiveWindowChoice.sameAppAbove(captured, active) { it.pkg }
            .flatMap { it.elements }).map { it.copy(displayId = displayId) }
        if (elements.isNotEmpty()) {
            knownEmptyTreePackages.remove(active.pkg)
        } else {
            knownEmptyTreePackages.add(active.pkg)
        }
        android.util.Log.i(
            "M0C",
            "vd-observe display=$displayId chosen=${active.pkg}/${active.windowId} elements=${elements.size} " +
                "windows=${captured.joinToString { "${it.pkg}/${it.windowId}:${it.elements.size}" + if (it.active) "*" else "" }}",
        )
        // The chosen window goes last: the planning layer takes the last application window as the foreground
        // one and keeps only its elements, so any other order hands it a window whose elements were never read.
        val appWindows = (captured.filter { it !== active } + active).map {
            Window(
                pkg = it.pkg,
                type = WindowType.APPLICATION,
                ownedByUs = false,
                activity = it.activity,
                windowId = it.windowId,
                displayId = displayId,
                bounds = Bounds.orNull(it.rootLeft, it.rootTop, it.rootRight, it.rootBottom),
            )
        }
        val imeWindows = service.captureInputMethodWindowsOn(displayId)
        val windows = appWindows + imeWindows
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
        ).withoutBlockedApp()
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
    private fun empty(taskId: String, epoch: Long, treeProblem: String? = null) = Observation(
        taskId = taskId,
        epoch = epoch,
        capturedAt = System.currentTimeMillis(),
        generation = ++generation,
        contentVersion = contentVersion,
        incarnation = incarnation,
        displayId = displayId,
        windows = emptyList(),
        elements = emptyList(),
        treeProblem = treeProblem,
        capabilities = emptyList(),
    )
}
