package dev.pocketagent.m0c.display

/**
 * One virtual display, owned by one helper process.
 *
 * This is the S2 implementation of [VirtualDisplayDevice]: it pushes the helper dex that was
 * compiled into our assets, starts it through the shell, speaks [HelperProtocol] with it, and
 * guarantees the lifecycle rules come what may.
 *
 * What it deliberately does **not** do:
 *  - it never decides *whether* an app may be launched (own-UI, blocklist, trusted component):
 *    the caller passes a [LaunchComponent] it already vetted, and this class only refuses when the
 *    launch did not become visible on the leased display;
 *  - it never touches the phone's own screen: the only paths into a display are the helper's
 *    display and `am start --display <lease id>`;
 *  - it never retries a launch or a close. An uncertain result is reported as
 *    [DisplayLaunch.Uncertain] / left to the lease, because "try again" is exactly how one send
 *    becomes two.
 */
class LeaseVirtualDisplayDevice(
    private val transport: ShellTransport,
    private val helperJarPath: String,
    private val helperJarProvider: () -> ByteArray,
    private val displaySpec: DisplaySpec,
    private val clock: () -> Long = System::currentTimeMillis,
) : VirtualDisplayDevice {

    /** The lease this device is currently serving; a second [create] is refused while it is live. */
    @Volatile
    private var lease: LeaseLifecycle? = null

    @Volatile
    private var session: ShellSession? = null

    /** Ids are generated from the clock so two tasks cannot collide inside one process. */
    private var leaseCounter = 0

    override suspend fun create(connection: DebugConnectionId, spec: DisplaySpec): DisplayCreation {
        val live = lease
        if (live != null && !live.terminal) {
            // One display per device instance: the caller's resource manager holds one per task.
            return DisplayCreation.Unavailable(DisplayFailure.DISPLAY_IN_USE)
        }
        val leaseId = "lease-${connection.value.take(8)}-${clock()}-${++leaseCounter}"
        // Push the helper dex that ships inside our own assets; it is never downloaded and never
        // read from another app's storage.
        val pushed = runCatching {
            transport.pushFile(helperJarPath, helperJarProvider(), timeoutMs = 20_000)
        }
        if (pushed.isFailure) return DisplayCreation.Unavailable(DisplayFailure.DISCONNECTED)
        val start = runCatching { transport.open(helperCommand(leaseId, spec)) }.getOrNull()
            ?: return DisplayCreation.Unavailable(DisplayFailure.DISCONNECTED)
        session = start

        val reply = readReply(start, timeoutMs = 20_000)
        val ready = reply as? HelperProtocol.Reply.Ready
            ?: run {
                // A helper that spoke but did not create a display must be cleaned up, not reused.
                runCatching { start.sendLine(HelperProtocol.STOP_COMMAND) }
                runCatching { start.close() }
                session = null
                return DisplayCreation.Unavailable(failureOf(reply))
            }

        val created = LeaseLifecycle(leaseId, ready.displayId)
        created.markReady()
        lease = created
        watchHelper(created, start)
        return DisplayCreation.Created(VirtualDisplayLease(ready.displayId, leaseId, connection))
    }

    override suspend fun launch(lease: VirtualDisplayLease, component: LaunchComponent): DisplayLaunch {
        val current = liveLease(lease) ?: return DisplayLaunch.Refused(DisplayFailure.HELPER_UNSUPPORTED)
        if (!current.usable) return DisplayLaunch.Refused(DisplayFailure.DISCONNECTED)
        // The component was resolved by the trusted launcher; only its shape is checked here, so a
        // malformed one can never be spliced into the shell command.
        if (!isSafeComponent(component)) return DisplayLaunch.Refused(DisplayFailure.LAUNCH_DENIED)
        val command = "am start --display ${current.displayId} -n ${component.packageName}/${component.className}"
        val output = runCatching { transport.exec(command, timeoutMs = 20_000) }.getOrElse {
            // The shell failed: the launch may or may not have happened.
            return DisplayLaunch.Uncertain
        }
        // `am start` reports "Error:" / "Exception" and exits 0 in some builds, so the text matters.
        if (output.contains("Error:") || output.contains("Exception")) {
            return DisplayLaunch.Refused(DisplayFailure.LAUNCH_DENIED)
        }
        // `am start` exiting 0 is not the app coming up: an existing task elsewhere wins the launch, and the front
        // stays on whatever was there. Verified the way PhoneGo does it — look, dismiss a prompt, and once retry
        // after a hard stop and an unwind (see LaunchVerify for why each step is there).
        return verifyReachedFront(current, component.packageName)
    }

    /**
     * Confirms the app really came to the front on this display, applying [LaunchVerify]'s plan.
     *
     * The verdict that is *not* a refusal matters as much as the others: an unreadable dump is reported as
     * [DisplayLaunch.Uncertain], because "I could not read the screen" is not evidence about the app, and treating
     * it as a failed launch refused apps whose dumps merely happened to fail.
     */
    private fun verifyReachedFront(
        lease: LeaseLifecycle,
        targetPackage: String,
    ): DisplayLaunch {
        var unreadable = 0
        var backPressed = 0
        repeat(LaunchVerify.MAX_LOOKS) { attempt ->
            val verdict = readFront(lease, targetPackage)
            when (verdict) {
                is LaunchVerify.Verdict.Visible -> return DisplayLaunch.Visible(movableTask = null)

                is LaunchVerify.Verdict.Dismiss -> {
                    // A launch-time prompt on OUR display: back closes it, scoped to that display.
                    if (backPressed >= LaunchVerify.MAX_UNWIND_PRESSES) return DisplayLaunch.Uncertain
                    backOn(lease.displayId)
                    backPressed++
                }

                is LaunchVerify.Verdict.Unwind ->
                    // Only an ordinary app, on this display, may be backed out of. Own UI or a system auth page
                    // means the owner's screen is what is showing, and pressing Back there is an action on their
                    // screen — report uncertain and let the caller decide.
                    if (!LaunchVerify.mayUnwind(verdict.pkg) || backPressed >= LaunchVerify.MAX_UNWIND_PRESSES) {
                        return DisplayLaunch.Uncertain
                    } else {
                        backOn(lease.displayId)
                        backPressed++
                    }

                LaunchVerify.Verdict.Unreadable -> unreadable++
            }
            // A cold start takes seconds to draw its first window (Settings measured at 2.7 s), so a read that
            // finds nothing is "not yet", not "never". Waiting here is what stops the loop from pressing Back on
            // an app that is still coming up.
            if (attempt < LaunchVerify.MAX_LOOKS - 1) Thread.sleep(LaunchVerify.LOOK_INTERVAL_MILLIS)
        }
        if (unreadable >= LaunchVerify.UNREADABLE_GIVE_UP) return DisplayLaunch.Uncertain
        // The screen was readable throughout and nothing came to the front: the app genuinely cannot come up
        // here, which is what a singleTask activity on another task guarantees.
        return if (backPressed > 0) DisplayLaunch.Uncertain else DisplayLaunch.Refused(DisplayFailure.LAUNCH_DENIED)
    }

    /**
     * Presses Back **on the virtual display**.
     *
     * The display argument is not optional and not cosmetic: `input keyevent 4` alone goes to the focused
     * display, which during a launch is the owner's own screen. Every key press this layer makes carries the
     * display it is meant for, the same way the rest of the device layer does.
     */
    private fun backOn(displayId: Int) {
        runCatching { transport.exec("input -d $displayId keyevent 4", timeoutMs = 8_000) }
    }

    /**
     * What is in front **on this lease's display**, as [LaunchVerify] understands it.
     *
     * Read from the per-display sections of `dumpsys activity activities`, scoped to [lease]'s display id.
     *
     * The review's preferred source is the accessibility windows (VD-INTEGRATION S2) — the same view the engine
     * acts on — and that is **not** what this does yet: this layer holds a shell, not an
     * `AccessibilityService`, and wiring the service's `windowsOnAllDisplays` here would mean depending on a
     * backend that worker A is still changing. The dump is correct on its own (it says which display the resumed
     * activity belongs to) and is scoped so it can never answer about the owner's screen; switching to the
     * accessibility windows is a strictly better source once that backend settles, and this is the one place
     * that would change.
     */
    private fun readFront(lease: LeaseLifecycle, targetPackage: String): LaunchVerify.Verdict {
        val out = runCatching {
            transport.exec("dumpsys activity activities", timeoutMs = 8_000)
        }.getOrNull()
        if (out.isNullOrBlank()) return LaunchVerify.Verdict.Unreadable
        // Scoped to our display, and never falling back to another one: a dump without a section for this
        // display is "I could not read this display".
        val pkg = LaunchVerify.frontOnDisplay(out, lease.displayId) ?: return LaunchVerify.Verdict.Unreadable
        return LaunchVerify.judge(targetPackage, LaunchVerify.Front.On(pkg))
    }

    override suspend fun moveTask(
        lease: VirtualDisplayLease,
        task: DisplayAppTask,
        direction: TaskMoveDirection,
    ): DisplayTaskMove {
        val current = liveLease(lease) ?: return DisplayTaskMove.Refused
        if (!current.usable) return DisplayTaskMove.Refused
        // v1 disables task migration outside the owner-authorized path; this layer only refuses
        // rather than guessing, and the caller decides whether to offer it.
        return DisplayTaskMove.Refused
    }

    override suspend fun capturePreviewPng(lease: VirtualDisplayLease): ByteArray? {
        val current = liveLease(lease) ?: return null
        if (!current.usable) return null
        val path = "/data/local/tmp/pa-frame-${current.leaseId}.png"
        val active = session ?: return null
        runCatching { active.sendLine(HelperProtocol.frameCommand(path)) }
            .getOrElse { return null }
        val reply = readReply(active, timeoutMs = 8_000)
        return when (reply) {
            is HelperProtocol.Reply.Frame -> runCatching { transport.readFile(path) }.getOrNull()
            else -> null
        }
    }

    /** Starts the H.264 stream; the caller connects to the returned loopback port. */
    suspend fun startStream(lease: VirtualDisplayLease, requestedFps: Int): Int? {
        val current = liveLease(lease) ?: return null
        if (!current.usable) return null
        val active = session ?: return null
        runCatching { active.sendLine(HelperProtocol.fpsCommand(requestedFps)) }.getOrElse { return null }
        readReply(active, timeoutMs = 5_000)
        runCatching { active.sendLine(HelperProtocol.streamCommand()) }.getOrElse { return null }
        val reply = readReply(active, timeoutMs = 15_000) as? HelperProtocol.Reply.Streaming ?: return null
        return reply.port.takeIf { it in 1..65535 }
    }

    /** Live frame-rate change; the helper caps it at the panel and the encoder. */
    suspend fun setStreamFps(lease: VirtualDisplayLease, fps: Int): Int? {
        val current = liveLease(lease) ?: return null
        if (!current.usable) return null
        val active = session ?: return null
        runCatching { active.sendLine(HelperProtocol.fpsCommand(fps)) }.getOrElse { return null }
        return (readReply(active, timeoutMs = 5_000) as? HelperProtocol.Reply.FpsChanged)?.fps
    }

    override suspend fun close(lease: VirtualDisplayLease) {
        val current = this.lease ?: return
        // A stale lease must never close a newer display: display ids are reused.
        if (current.leaseId != lease.leaseId || current.displayId != lease.displayId) return
        if (!current.beginClose()) {
            // Already closed or dead: still make sure the process is gone.
            teardownSession()
            return
        }
        teardownSession()
    }

    /**
     * Watches the helper for the whole life of the lease.
     *
     * A display has no other host: when the helper process ends, the platform moves the tasks that
     * were on it back to display 0, and anything still holding the lease would then be aiming at a
     * screen that no longer exists. Nothing else in the system reports that, so this thread is the
     * only place that can turn "the process is gone" into "the lease is dead".
     */
    private fun watchHelper(current: LeaseLifecycle, session: ShellSession) {
        val thread = Thread({
            while (!current.terminal) {
                try {
                    Thread.sleep(250)
                } catch (interrupted: InterruptedException) {
                    return@Thread
                }
                if (!session.isAlive()) {
                    onHelperExited()
                    return@Thread
                }
            }
        }, "pa-lease-${current.leaseId.take(12)}")
        thread.isDaemon = true
        thread.start()
    }

    /**
     * The helper process ended without being asked (crash, kill, connection loss).
     *
     * Called from the session watcher; it kills the lease permanently so nothing can target a
     * display that no longer exists.
     */
    fun onHelperExited() {
        val current = lease ?: return
        if (current.onHelperExit()) {
            session = null
        }
    }

    private fun teardownSession() {
        val active = session
        session = null
        if (active == null) return
        runCatching { active.sendLine(HelperProtocol.STREAM_STOP_COMMAND) }
        runCatching { active.sendLine(HelperProtocol.STOP_COMMAND) }
        // Give the helper a moment to release the display itself; then make sure it is gone.
        val deadline = clock() + 2_000
        while (clock() < deadline && active.isAlive()) {
            val line = runCatching { active.readLine(200) }.getOrNull()
            val parsed = line?.let { HelperProtocol.parse(it) }
            if (parsed is HelperProtocol.Reply.Stopped) break
        }
        runCatching { active.close() }
    }

    private fun liveLease(candidate: VirtualDisplayLease): LeaseLifecycle? {
        val current = lease ?: return null
        // Both ids: a display id alone is reused, a lease id alone is not enough to trust a display.
        if (current.leaseId != candidate.leaseId) return null
        if (current.displayId != candidate.displayId) return null
        return current
    }

    /**
     * Reads until a reply that is an *answer*, skipping the heartbeat.
     *
     * The helper sends `HB <id>` every second. It arrives between commands as often as during one, so a
     * reader that returned the first line it saw would answer a `frame` with a heartbeat — or, worse,
     * answer a `stop` with one and then wait out the full timeout for a `RELEASED` that had already
     * gone by.
     */
    private fun readReply(session: ShellSession, timeoutMs: Int): HelperProtocol.Reply? {
        val deadline = clock() + timeoutMs
        while (clock() < deadline) {
            val line = runCatching { session.readLine(250) }.getOrNull() ?: continue
            val reply = HelperProtocol.parse(line)
            // Heartbeats and startup notes are not answers: returning either would answer a command
            // with something the helper did not say about it.
            if (reply is HelperProtocol.Reply.Heartbeat) continue
            if (reply is HelperProtocol.Reply.Note) continue
            return reply
        }
        return null
    }

    private fun helperCommand(leaseId: String, spec: DisplaySpec): String =
        "CLASSPATH=$helperJarPath app_process / com.pocketagent.helper.Main " +
            "${spec.width} ${spec.height} ${spec.densityDpi} pa-$leaseId"

    private fun failureOf(reply: HelperProtocol.Reply?): DisplayFailure = when (reply) {
        null -> DisplayFailure.DISCONNECTED
        is HelperProtocol.Reply.Failed -> DisplayFailure.HELPER_UNSUPPORTED
        else -> DisplayFailure.HELPER_UNSUPPORTED
    }

    /** `pkg/Class` with no shell metacharacters, and a fully qualified class. */
    private fun isSafeComponent(component: LaunchComponent): Boolean {
        val pkg = component.packageName
        val cls = component.className
        if (pkg.isBlank() || cls.isBlank()) return false
        val safe = Regex("""^[A-Za-z][A-Za-z0-9_.]*$""")
        if (!safe.matches(pkg)) return false
        val className = cls.removePrefix(".")
        if (!safe.matches(className)) return false
        return className.contains('.')
    }

    /** Exposed for the fake transport tests: the raw bytes that get pushed once per device. */
    fun helperJarBytes(): ByteArray = helperJarProvider()
}
