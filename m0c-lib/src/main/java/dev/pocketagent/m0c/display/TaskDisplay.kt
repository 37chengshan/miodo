package dev.pocketagent.m0c.display

import kotlinx.coroutines.delay

/**
 * Which screen a task is allowed to use.
 *
 * Declared here rather than reusing the agent module's `RunMode` because the device layer must not
 * depend on the session layer (the dependency runs the other way), and because the *device* only needs
 * three answers. The agent maps its own mode onto this one in a single line, so there is still exactly
 * one implementation of "create a display and give it back".
 */
enum class DisplayMode {
    /** The hidden display when it can be made; otherwise the owner's screen, with a sentence saying so. */
    Auto,

    /** Only the hidden display. If it cannot be made, the task does not run. */
    VirtualOnly,

    /** The owner's own screen, always. No display is created. */
    Foreground,
}

/** Why a task could not have a virtual display, in terms a sentence can be built from. */
enum class TaskDisplayRefusal {
    /** There is no shell: no pairing, no adbd port, or a peer that never proved itself. */
    NO_TRANSPORT,

    /** A shell existed but the display itself did not become usable (push, start, or helper refusal). */
    DISPLAY_FAILED,
}

/** How a task's screen was decided. */
sealed interface TaskDisplayStart {
    /** The task runs on a virtual display; [release] is the only thing that ends it. */
    data class OnVirtual(
        val lease: VirtualDisplayLease,
        val transport: ShellTransport,
        /** Ends the display. Suspending because the device's close is; callers run it in a coroutine. */
        val release: suspend () -> Unit,
    ) : TaskDisplayStart

    /** Foreground mode: the owner's own screen, by request, and nothing was created. */
    data object OnMain : TaskDisplayStart

    /** Auto: the virtual display was not available, so the task runs on the main screen and says why. */
    data class FellBackToMain(val reason: TaskDisplayRefusal) : TaskDisplayStart

    /** VirtualOnly: the task does not run at all rather than take the owner's screen. */
    data class HandedBack(val reason: TaskDisplayRefusal) : TaskDisplayStart

    companion object {
        /**
         * What "no display" means for a mode.
         *
         * One function on purpose: this is the difference between a task that quietly appears in front of
         * the owner (Auto) and one that refuses to run where it was not allowed (VirtualOnly). Two copies
         * of that decision — one here, one in the session — is how the two would eventually disagree.
         */
        fun unavailable(mode: DisplayMode, reason: TaskDisplayRefusal): TaskDisplayStart =
            if (mode == DisplayMode.VirtualOnly) HandedBack(reason) else FellBackToMain(reason)
    }
}

/**
 * Gives a task its screen, exactly once, and takes it away exactly once.
 *
 * The rules the spec fixes, each of which a test drives:
 *  - **Foreground never creates a display.** That mode is defined by the owner watching their own
 *    screen; a hidden display there would be one nobody can see, and every action would land on the
 *    wrong screen. It is decided before any shell work, so it costs nothing.
 *  - **No transport is not an error, it is a mode decision.** Auto says one line and runs on the main
 *    screen; VirtualOnly hands the task back. Nothing silently moves a task between screens.
 *  - **Creation is attempted again only when adbd hung up at once and the leftovers are proven gone.** A second
 *    attempt after a half-created display is how two helpers end up owning two displays and the task ends up
 *    observing neither.
 *  - **Release is idempotent and runs on every path** — done, ask, handback, stop, exception — because
 *    a lease that outlives its task keeps a shell process and a display alive with nothing driving it.
 *
 * The device, the registration and the clock are injected: on a phone they are
 * [LeaseVirtualDisplayDevice] and `M0cService.registerVirtualDisplay`, and both are fakes in a test.
 */
class TaskDisplay(
    private val mode: DisplayMode,
    private val armTransport: () -> Boolean,
    private val currentTransport: () -> ShellTransport?,
    private val newDevice: (ShellTransport) -> VirtualDisplayDevice,
    private val register: (displayId: Int, leaseId: String, transport: ShellTransport) -> Boolean,
    private val unregister: (displayId: Int, leaseId: String) -> Unit,
    private val spec: DisplaySpec,
    private val connection: DebugConnectionId = DebugConnectionId("task-display"),
    private val log: (String) -> Unit = {},
    /**
     * How long the arm may take before this task decides it has no hidden screen.
     *
     * The arm itself is told about the budget through [dev.pocketagent.m0c.display.ArmPolicy], but a
     * budget that only the callee honours is a promise, not a guarantee: this is the wall the *task* puts
     * on the call it is waiting for. When it passes, the answer is [TaskDisplayRefusal.NO_TRANSPORT] and
     * the run continues — a task must never be held by a shell that may never come back (AUTO-STALL).
     */
    private val armBudgetMs: Long = dev.pocketagent.m0c.display.ArmPolicy.BUDGET_MS,
    /**
     * Removes a previous run's leftovers before this one creates anything.
     *
     * It runs after the shell exists and before `create`, which is the only window where it can help:
     * earlier there is no way to run the cleanup, and later the new display is already competing for
     * the same slot. A failure here is logged and ignored — cleanup must never be the reason a task
     * does not start.
     */
    private val reap: ((ShellTransport) -> Unit)? = null,
    /**
     * Takes this display's tasks away just before it is released.
     *
     * The platform moves a released display's tasks to display 0, which puts a finished task on top of
     * the owner. The helper also sets `DESTROY_CONTENT_ON_REMOVAL` (that is what covers a killed app),
     * but a build that ignores the flag would still migrate them, so this runs first while the display
     * and its shell are both still alive.
     */
    private val removeTasks: ((displayId: Int, transport: ShellTransport) -> Unit)? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {

    /**
     * Creates the task's display, or explains why it does not have one.
     */
    suspend fun start(): TaskDisplayStart {
        if (mode == DisplayMode.Foreground) {
            log("task-display skipped mode=Foreground")
            return TaskDisplayStart.OnMain
        }
        // Arm here when the caller has not yet: a task started before any pairing attempt would
        // otherwise fall back for a reason that is not about the display at all.
        val transport = currentTransport() ?: run {
            val armed = armWithinBudget()
            log("task-display arm ok=$armed")
            if (armed) currentTransport() else null
        } ?: return unavailable(TaskDisplayRefusal.NO_TRANSPORT)

        // A task that died without its finally (process kill) leaves a helper holding a display. Clear
        // it now: the new display needs the slot, and nothing would ever stop the old helper.
        reap?.let { step ->
            runCatching { step(transport) }
                .onFailure { log("task-display reap failed ${it.javaClass.simpleName}") }
        }

        val (device, created) = createDisplay(transport)
        if (created !is DisplayCreation.Created) {
            log("task-display create failed reason=${(created as DisplayCreation.Unavailable).reason}")
            return unavailable(TaskDisplayRefusal.DISPLAY_FAILED)
        }
        val lease = created.lease
        // Registration is what makes the engine *see* and *act on* this display; a lease without it is
        // a helper running for nobody, so a refusal here is a failed start, not a partial success.
        if (!register(lease.displayId, lease.leaseId, transport)) {
            log("task-display register refused display=${lease.displayId}")
            device.close(lease)
            return unavailable(TaskDisplayRefusal.DISPLAY_FAILED)
        }
        log("task-display ok display=${lease.displayId} lease=${lease.leaseId}")
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        return TaskDisplayStart.OnVirtual(lease, transport) {
            // Idempotent by construction: every ending path may call this and only the first releases.
            if (released.compareAndSet(false, true)) {
                // Before unregister/close: once the display is gone the platform has already decided
                // where its tasks go, and "remove" would be aimed at a display that no longer exists.
                removeTasks?.let { step ->
                    runCatching { step(lease.displayId, transport) }
                        .onFailure { log("task-display remove failed ${it.javaClass.simpleName}") }
                }
                unregister(lease.displayId, lease.leaseId)
                device.close(lease)
                log("task-display released display=${lease.displayId}")
            }
        }
    }

    /** adbd resets new connections for a moment while it is settling: a create cut off that way is asked again. */
    private suspend fun createDisplay(transport: ShellTransport): Pair<VirtualDisplayDevice, DisplayCreation> {
        for (pause in HANG_UP_PAUSES_MS) {
            val started = clock()
            val device = newDevice(transport)
            val created = device.create(connection, spec)
            val hungUp = created is DisplayCreation.Unavailable && created.reason == DisplayFailure.DISCONNECTED &&
                clock() - started < HANG_UP_MS
            val clear = reap
            if (!hungUp || clear == null) return device to created
            delay(pause)
            if (runCatching { clear(transport) }.isFailure) return device to created
            log("task-display create again")
        }
        val device = newDevice(transport)
        return device to device.create(connection, spec)
    }

    /**
     * Arms, but does not wait past [armBudgetMs] for it.
     *
     * The arming itself is deadline-aware ([dev.pocketagent.m0c.display.ArmPolicy.BUDGET_MS]); this is the
     * belt for the case it is not — a shell command stuck in a socket read, a future build that forgets the
     * deadline, a device whose mDNS never answers. The thread is left to finish on its own (a daemon, and its
     * own budget ends it): interrupting a half-written shell command is worse than letting it pass, and the
     * shell it installs is useful to the *next* task, not to this one.
     */
    private fun armWithinBudget(): Boolean {
        val outcome = java.util.concurrent.atomic.AtomicBoolean(false)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val worker = Thread({
            outcome.set(runCatching { armTransport() }.getOrDefault(false))
            finished.set(true)
        }, "task-display-arm").apply { isDaemon = true }
        worker.start()
        try {
            worker.join(armBudgetMs)
        } catch (interrupted: InterruptedException) {
            // Stop cancels the run; the arm's own thread carries on and is reclaimed when it returns.
            Thread.currentThread().interrupt()
        }
        val done = finished.get()
        if (!done) log("task-display arm abandoned after ${armBudgetMs}ms budget")
        return done && outcome.get()
    }

    /** Auto keeps the task alive on the owner's screen; VirtualOnly refuses to run where it was not asked to. */
    private fun unavailable(reason: TaskDisplayRefusal): TaskDisplayStart =
        TaskDisplayStart.unavailable(mode, reason)

    private companion object {
        val HANG_UP_PAUSES_MS = listOf(400L, 1_200L)

        /** A hang-up answers at once; a link that stays silent is not waited out again. */
        const val HANG_UP_MS = 5_000L
    }
}
