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
    /**
     * Where the capture path says what it did.
     *
     * Injected rather than calling `android.util.Log` directly: this class is unit-tested on the JVM, where that
     * call throws (`Method i in android.util.Log not mocked`), and a diagnostic line must never be the reason a
     * test of the *behaviour* fails. The device passes [AndroidsLog]; tests keep the default.
     */
    private val log: (String) -> Unit = {},
) : VirtualDisplayDevice {

    /** Whether this device has ever made a display; the second one is a reconnect for the diagnostics page. */
    private val createdAnyDisplay = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The lease this device is currently serving; a second [create] is refused while it is live. */
    @Volatile
    private var lease: LeaseLifecycle? = null

    /**
     * Told every lease this device creates, so the service can answer "which device owns this lease".
     *
     * H4: with one remembered device per process, a run that reused an older lease asked the newest device to
     * start its stream, and the ownership check refused it. The caller keys its registry by lease id from here.
     */
    @Volatile
    var onLeaseCreated: ((VirtualDisplayLease) -> Unit)? = null

    /** Whether [candidate] is the lease this device is serving right now. */
    fun holds(candidate: VirtualDisplayLease): Boolean {
        val current = lease ?: return false
        return current.leaseId == candidate.leaseId && current.displayId == candidate.displayId
    }

    @Volatile
    private var session: ShellSession? = null

    /**
     * Serialises everything that talks to the helper.
     *
     * ADB's shell stream is a write/ack/read conversation, not a message bus: two callers interleaving on it
     * desynchronise the protocol (the second write is refused, and a reply is read by whoever gets there first).
     * The frame path and the launch path both use this session, so they share one lock.
     */
    private val sessionLock = java.util.concurrent.locks.ReentrantLock()

    /**
     * Held from a command that waits for its reply until that reply is read. The still-capture probe reads the same
     * stream and a line it reads is gone, so it only looks when nobody is waiting for one.
     */
    private val replyLock = java.util.concurrent.locks.ReentrantLock()

    /** Ids are generated from the clock so two tasks cannot collide inside one process. */
    private var leaseCounter = 0

    /**
     * M12a's capture-wait counters: how many `stat` polls the last wait took, and the total across waits.
     *
     * The file wait is a bounded poll (size stable for 1.2 s, then a PNG check); the number is the measurement the
     * performance work compares before and after any change to it. No screen content, just counts.
     */
    @Volatile
    var lastFramePollCount: Int = 0
        private set

    private val framePollTotal = java.util.concurrent.atomic.AtomicLong()

    /** Total stat polls since this device was created. */
    val totalFramePolls: Long get() = framePollTotal.get()

    /**
     * Why the last capture produced nothing, in the same words the `frame-refused` lines use.
     *
     * The OCR/vision fallback logs `outcome=no_capture` and, before this, could not say *which* of the six ways a
     * capture ends empty did it: a display whose lease is gone, a helper that is not answering, a file that never
     * appeared, or a frame below the size floor. On vivo two of those lines were the whole evidence for a run that
     * spun to its time budget, so the reason now rides on the same field the caller reads.
     */
    @Volatile
    var lastCaptureRefusal: String = "none"
        private set

    /**
     * The age of the last successful inline frame, when the helper reported it.
     *
     * A static page leaves this growing while the sequence stays put; a dead display or a stalled helper makes
     * the capture fail instead. Diagnostic only: an old still is still a valid picture of a page that did not
     * change, so the capture path does not turn it into an error.
     */
    @Volatile
    var lastCaptureAgeMs: Long? = null
        private set

    /** The helper's wall-clock capture timestamp from the last successful inline capture, when reported. */
    @Volatile
    var lastCaptureCapturedAtMs: Long? = null
        private set

    /** The helper's monotonically increasing accepted-image count from the last successful inline capture. */
    @Volatile
    var lastCaptureSeq: Int? = null
        private set

    private fun refuseCapture(reason: String, tag: String): ByteArray? {
        lastCaptureRefusal = reason
        lastCaptureAgeMs = null
        lastCaptureSeq = null
        return null
    }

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
        pushed.onFailure {
            log("create cut off at=push ${it.javaClass.simpleName}")
            return DisplayCreation.Unavailable(DisplayFailure.DISCONNECTED)
        }
        val start = runCatching { transport.open(helperCommand(leaseId, spec)) }.getOrElse {
            log("create cut off at=open ${it.javaClass.simpleName}")
            return DisplayCreation.Unavailable(DisplayFailure.DISCONNECTED)
        }
        session = start

        val reply = readReply(start, timeoutMs = 20_000)
        val ready = reply as? HelperProtocol.Reply.Ready
            ?: run {
                // A helper that spoke but did not create a display must be cleaned up, not reused.
                if (reply == null) log("create cut off at=reply")
                runCatching { start.sendLine(HelperProtocol.STOP_COMMAND) }
                runCatching { start.close() }
                session = null
                return DisplayCreation.Unavailable(failureOf(reply))
            }

        // D3: a display created after another one is a reconnection the page can count. The first display of a
        // process is not a reconnect; every later one is.
        if (createdAnyDisplay.compareAndSet(false, true)) Unit else VdDiagnostics.reconnect()
        val created = LeaseLifecycle(leaseId, ready.displayId)
        created.markReady()
        lease = created
        watchHelper(created, start)
        val identity = VirtualDisplayLease(ready.displayId, leaseId, connection)
        runCatching { onLeaseCreated?.invoke(identity) }
        return DisplayCreation.Created(identity)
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

    /**
     * A PNG of the display, taken through the helper and read back from the file system.
     *
     * The file, not the helper's stdout, is what this waits on. The helper answers `frame` with a `FRAME ...`
     * line, but that line does not survive its own long-lived shell: measured on 5560 (2026-11-19), the `OK`
     * printed at startup arrived and nothing the helper printed afterwards did — not the heartbeat, not the
     * frame reply — while the PNG itself was written every time. Reading the file is the honest version of
     * "the picture is ready", and it is the same channel both processes already share.
     *
     * The size is only trusted once it stops changing and the PNG signature is there: the helper writes the
     * file in place, so a half-written image would otherwise be decoded as a broken screen.
     */
    override suspend fun capturePreviewPng(lease: VirtualDisplayLease): ByteArray? =
        capturePreviewPng(lease, timeoutMs = OCR_CAPTURE_TIMEOUT_MS)

    /**
     * The same capture with the caller's deadline.
     *
     * A step screenshot can afford the 45 s default; the OCR/vision fallback cannot. Its whole premise is that the
     * picture must never become the thing the next model call waits on (Mika's `OCR_WAIT_MS`), yet two failed
     * captures at 45 s each were the entire 90-second run budget on vivo: the log said `outcome=no_capture` twice
     * and the owner read "this task ran out of time". A fallback capture is now bounded by [OcrBudget.waitMs].
     */
    suspend fun capturePreviewPng(
        lease: VirtualDisplayLease,
        timeoutMs: Long,
    ): ByteArray? = captureThrough(lease, timeoutMs = timeoutMs, minBytes = MIN_FRAME_BYTES, tag = "ocr")

    /**
     * The newest picture this display has already produced, as PNG; null when it has produced none.
     *
     * H3: on vivo a still never appeared while the H.264 stream was perfect — the helper's frame writer shared a
     * thread with the encoder's upload, and a blocked upload kept every capture from running. The helper keeps its
     * last still now and answers `recapture` from memory (no display work, nothing queued behind the encoder); this
     * is that path, and it never waits on the display.
     */
    suspend fun recapturePreviewPng(lease: VirtualDisplayLease, timeoutMs: Long = 3_000): ByteArray? {
        val current = liveLease(lease)
        if (current == null) {
            log("frame-refused why=no_live_lease asked=${lease.leaseId} tag=recapture")
            lastCaptureRefusal = "no_live_lease"
            return null
        }
        if (!current.usable) {
            log("frame-refused why=not_usable lease=${current.leaseId} tag=recapture")
            lastCaptureRefusal = "not_usable"
            return null
        }
        val active = session
        if (active == null) {
            log("frame-refused why=no_session lease=${current.leaseId} tag=recapture")
            lastCaptureRefusal = "no_session"
            return null
        }
        val path = "/data/local/tmp/pa-frame-${current.leaseId}.png"
        runCatching { transport.exec("rm -f $path", 3_000) }
        dropStaleReplies(active)
        val sent = runCatching {
            sessionLock.lock()
            try { active.sendLine(HelperProtocol.recaptureCommand(path)) } finally { sessionLock.unlock() }
        }
        if (sent.isFailure) {
            lastCaptureRefusal = "recapture_send_refused"
            return null
        }
        // Same early exit: `recapture` answers `NOFRAME` when the helper holds no picture at all.
        return awaitFrameFile(path, timeoutMs = timeoutMs, minBytes = MIN_FRAME_BYTES, active = active)
    }

    /**
     * M01c: a still with a short deadline and no minimum size.
     *
     * The live window's first picture is the display right after it was made — usually before the target has drawn
     * anything. The OCR path's 8 KiB floor would treat that as "no picture yet" and wait for content that may be
     * seconds away (or never come), so this accepts any whole PNG and leaves the showing decision to the caller.
     * It shares the one capture channel with [capturePreviewPng]; the caller must not run both at once.
     */
    /**
     * Remembered per device once the `/data/local/tmp` file path fails while inline capture succeeds.
     *
     * On devices like vivo Android 17 where the static file never appears (`file_never_appeared`), promoting inline
     * capture avoids paying a 5 s file-poll timeout on every subsequent screenshot, OCR pass, or `checkScreen`.
     */
    // vivo 11-28: inline answered 146 KB in one call while the file path spent its whole 10 s budget on `stat`
    // replies adbd never delivered (service_to_fd errors). Inline first everywhere; the file path is the fallback.
    @Volatile
    var preferInlineCapture: Boolean = true
        private set

    /**
     * Best available still of [lease]: tries the file path first unless inline capture was already promoted, and
     * falls back to the file-free `frameb64` channel (without opening any extra H.264 stream) whenever the file path
     * fails for a reason other than `helper_noframe`.
     */
    suspend fun captureBestStillPng(
        lease: VirtualDisplayLease,
        timeoutMs: Long = OCR_CAPTURE_TIMEOUT_MS,
        minCapturedAtMs: Long = 0L,
    ): ByteArray? {
        if (preferInlineCapture) {
            var inline = captureInlinePng(lease, timeoutMs = timeoutMs, minBytes = MIN_FRAME_BYTES)
            if (inline != null && minCapturedAtMs > 0L) {
                var attempts = 0
                while (attempts < FRESH_FRAME_RETRIES) {
                    val capturedAt = lastCaptureCapturedAtMs
                    if (capturedAt == null || capturedAt >= minCapturedAtMs) break
                    kotlinx.coroutines.delay(FRESH_FRAME_RETRY_DELAY_MS)
                    val refreshed = captureInlinePng(lease, timeoutMs = timeoutMs, minBytes = MIN_FRAME_BYTES)
                    if (refreshed != null) inline = refreshed
                    attempts++
                }
            }
            if (inline != null) return inline
            // Only fall back to `/data/local/tmp` file polling when an older helper dex rejected `frameb64` itself
            // (`helper_error:...`). For `helper_noframe`, `below_floor`, or `inline_timeout`, stat polling wastes
            // several seconds on the same empty/stale frame.
            if (lastCaptureRefusal.startsWith("helper_error:")) {
                return capturePreviewPng(lease, timeoutMs = timeoutMs)
            }
            return null
        }
        val viaFile = capturePreviewPng(lease, timeoutMs = timeoutMs)
        if (viaFile != null) return viaFile
        val fileRefusal = lastCaptureRefusal
        if (fileRefusal == "helper_noframe") return null
        val inline = captureInlinePng(lease, timeoutMs = timeoutMs, minBytes = MIN_FRAME_BYTES)
        if (inline != null) {
            preferInlineCapture = true
            log("frame-inline-promoted why=$fileRefusal bytes=${inline.size}")
            return inline
        }
        // Older helper binary without `frameb64`: fall back to `recapture` on the file path.
        return recapturePreviewPng(lease)
    }

    /**
     * File-free still capture over the helper's existing shell channel (`frameb64`).
     *
     * Reuses the helper's in-memory `latest[0]` bitmap (the same frame feeding the H.264 stream), requires no
     * `/data/local/tmp` write/stat/base64, opens no extra video stream, and enforces [HelperProtocol.MAX_INLINE_PNG_BYTES].
     */
    suspend fun captureInlinePng(
        lease: VirtualDisplayLease,
        timeoutMs: Long = OCR_CAPTURE_TIMEOUT_MS,
        minBytes: Long = MIN_FRAME_BYTES,
        requireFresh: Boolean = false,
    ): ByteArray? {
        val current = liveLease(lease)
        if (current == null) {
            log("frame-inline-refused why=no_live_lease asked=${lease.leaseId}")
            return refuseCapture("no_live_lease", "inline")
        }
        if (!current.usable) {
            log("frame-inline-refused why=not_usable lease=${current.leaseId}")
            return refuseCapture("not_usable", "inline")
        }
        val active = session
        if (active == null) {
            log("frame-inline-refused why=no_session lease=${current.leaseId}")
            return refuseCapture("no_session", "inline")
        }
        replyLock.lock()
        try {
            // Drain any stale lines without unlocking replyLock so stream commands cannot interleave.
            // tt 11-30: this was `?: return@repeat`, which skips to the next turn instead of stopping, and each
            // empty read waits the socket's own 500 ms (not the 30 ms asked) — 16 x 500 ms, the flat ~8 s every
            // screenshot cost on the vivo. Stop at the first empty read, and do not wait at all when nothing is there.
            for (i in 0 until STALE_REPLY_MAX) {
                if (!active.hasBufferedInput()) break
                val stale = runCatching { active.readLine(NOFRAME_PROBE_MS) }.getOrNull() ?: break
                (HelperProtocol.parse(stale) as? HelperProtocol.Reply.Heartbeat)?.let { VdDiagnostics.beat(it.displayId, clock()) }
            }
            val minCapturedAt = if (requireFresh) clock() - MAX_ACTION_FRAME_AGE_MS else null
            val sent = runCatching {
                sessionLock.lock()
                try {
                    active.sendLine(
                        minCapturedAt?.let(HelperProtocol::freshFrameCommand)
                            ?: HelperProtocol.FRAME_B64_COMMAND,
                    )
                } finally { sessionLock.unlock() }
            }
            if (sent.isFailure) {
                log("frame-inline-refused why=send_refused err=${sent.exceptionOrNull()?.message?.take(60)}")
                return refuseCapture("inline_send_refused", "inline")
            }
            val deadline = clock() + timeoutMs
            // tt 11-30: one still cost 7.6 s on the emulator's virtual display. Which half — the helper answering,
            // or the lines arriving — goes in the ok line.
            val sentAt = clock()
            var beginAt = 0L
            var dataLines = 0
            var expectedBytes = -1
            var width = 0
            var height = 0
            var capturedAtMs: Long? = null
            var seq: Int? = null
            var b64: StringBuilder? = null
            val maxB64Chars = (HelperProtocol.MAX_INLINE_PNG_BYTES * 4) / 3 + 64
            while (clock() < deadline) {
                val line = runCatching { active.readLine(200) }.getOrNull() ?: continue
                when (val reply = HelperProtocol.parse(line)) {
                    is HelperProtocol.Reply.Heartbeat -> VdDiagnostics.beat(reply.displayId, clock())
                    is HelperProtocol.Reply.Note -> Unit
                    is HelperProtocol.Reply.Frame -> Unit
                    is HelperProtocol.Reply.Stopped -> if (reply.kind == "STREAMSTOPPED") Unit
                    is HelperProtocol.Reply.Unexpected -> if (reply.line.startsWith("STREAM_ERROR")) Unit
                    HelperProtocol.Reply.NoFrame -> {
                        if (requireFresh) return refuseCapture("vd_frame_stale", "inline")
                        log("frame-inline-refused why=helper_noframe")
                        return refuseCapture("helper_noframe", "inline")
                    }
                    is HelperProtocol.Reply.Failed -> {
                        log("frame-inline-refused why=helper_error detail=${reply.detail}")
                        return refuseCapture("helper_error:${reply.detail.take(64)}", "inline")
                    }
                    is HelperProtocol.Reply.FrameB64Begin -> {
                        beginAt = clock()
                        expectedBytes = reply.byteCount
                        width = reply.width
                        height = reply.height
                        capturedAtMs = reply.capturedAtMs
                        seq = reply.seq
                        b64 = StringBuilder((reply.byteCount * 4) / 3 + 16)
                    }
                    is HelperProtocol.Reply.FrameB64Data -> {
                        val buf = b64 ?: continue
                        if (buf.length + reply.chunk.length > maxB64Chars) {
                            log("frame-inline-refused why=inline_overflow")
                            return refuseCapture("inline_overflow", "inline")
                        }
                        buf.append(reply.chunk)
                        dataLines++
                    }
                    HelperProtocol.Reply.FrameB64End -> {
                        val buf = b64 ?: return refuseCapture("inline_missing_begin", "inline")
                        val decoded = runCatching {
                            java.util.Base64.getDecoder().decode(buf.toString())
                        }.getOrNull() ?: return refuseCapture("inline_bad_base64", "inline")
                        if (decoded.size < minBytes) {
                            log("frame-inline-refused why=below_floor size=${decoded.size} min=$minBytes")
                            return refuseCapture("below_floor size=${decoded.size} min=$minBytes", "inline")
                        }
                        if (!isPng(decoded) && !isJpeg(decoded)) {
                            log("frame-inline-refused why=not_a_whole_png size=${decoded.size}")
                            return refuseCapture("not_a_whole_png", "inline")
                        }
                        val ageMs = HelperProtocol.frameAgeMs(capturedAtMs, clock())
                        if (minCapturedAt != null &&
                            (capturedAtMs == null || capturedAtMs < minCapturedAt || seq == null || seq <= 0 ||
                                ageMs == null || ageMs > MAX_ACTION_FRAME_AGE_MS)
                        ) {
                            log("frame-inline-refused why=vd_frame_stale ageMs=$ageMs seq=$seq")
                            return refuseCapture("vd_frame_stale", "inline")
                        }
                        lastCaptureRefusal = "none"
                        lastCaptureAgeMs = ageMs
                        lastCaptureCapturedAtMs = capturedAtMs
                        lastCaptureSeq = seq
                        log("frame-inline-ok bytes=${decoded.size} expected=$expectedBytes dims=${width}x${height} " +
                            "at=${capturedAtMs ?: "unknown"} ageMs=${ageMs ?: "unknown"} seq=${seq ?: "unknown"} " +
                            "waitMs=${beginAt - sentAt} xferMs=${clock() - beginAt} lines=$dataLines")
                        if (ageMs != null && ageMs >= STALE_FRAME_LOG_MS) {
                            // A diagnostic, not a refusal: the newest accepted frame is old. If the page is moving,
                            // this plus an unchanged sequence is the capture-stall signal; a static page is not a bug.
                            log("frame-inline-stale ageMs=$ageMs seq=${seq ?: "unknown"}")
                        }
                        return decoded
                    }
                    else -> Unit
                }
            }
            log("frame-inline-refused why=inline_timeout")
            return refuseCapture("inline_timeout", "inline")
        } finally {
            replyLock.unlock()
        }
    }

    suspend fun captureAnyPng(lease: VirtualDisplayLease, timeoutMs: Long = 2_000): ByteArray? {
        // vivo 11-28: the helper writes the file and replies FRAME, yet the app's `stat` over the paired shell reads
        // nothing (file_never_appeared). The inline channel needs no file, so it answers whenever the file path fails.
        val fileFirst = !preferInlineCapture
        if (fileFirst) {
            captureThrough(lease, timeoutMs = timeoutMs, minBytes = 64, tag = "live-frame")?.let { return it }
            // A helper with no picture at all will not grow one by switching channels.
            if (lastCaptureRefusal == "helper_noframe") return null
        }
        val inline = captureInlinePng(lease, timeoutMs = maxOf(timeoutMs, 3_000), minBytes = 64)
        if (inline != null) {
            if (!preferInlineCapture) {
                preferInlineCapture = true
                log("frame-inline-promoted why=live-frame bytes=${inline.size}")
            }
            return inline
        }
        if (lastCaptureRefusal == "helper_noframe") return null
        // Inline-first must not turn an unsupported/slow `frameb64` into "the display never drew": a helper
        // that rejected or timed out on the inline command may still have written the file. This was M01c's
        // first small blank PNG; the file-first branch already paid for that attempt, so do not repeat it.
        if (fileFirst) return null
        return captureThrough(lease, timeoutMs = timeoutMs, minBytes = 64, tag = "live-frame")
    }

    /** The one capture path: judge the lease, ask the helper, then wait for a whole PNG in the file. */
    private suspend fun captureThrough(
        lease: VirtualDisplayLease,
        timeoutMs: Long,
        minBytes: Long,
        tag: String,
    ): ByteArray? {
        val current = liveLease(lease)
        if (current == null) {
            log("frame-refused why=no_live_lease asked=${lease.leaseId} tag=$tag")
            return refuseCapture("no_live_lease", tag)
        }
        if (!current.usable) {
            log("frame-refused why=not_usable lease=${current.leaseId} tag=$tag")
            return refuseCapture("not_usable", tag)
        }
        val path = "/data/local/tmp/pa-frame-${current.leaseId}.png"
        val active = session
        if (active == null) {
            log("frame-refused why=no_session lease=${current.leaseId} tag=$tag")
            return refuseCapture("no_session", tag)
        }
        // Remove the previous image first: a stale file of the right shape would answer for the new request.
        runCatching { transport.exec("rm -f $path", 3_000) }
        dropStaleReplies(active)
        val sent = runCatching {
            sessionLock.lock()
            try { active.sendLine(HelperProtocol.frameCommand(path)) } finally { sessionLock.unlock() }
        }
        if (sent.isFailure) {
            // A refused write is the helper's stdin window being full — it happens while the helper is still
            // working through an earlier command — and the command may well have been delivered anyway (measured:
            // a refused write was followed by the frame appearing 37 s later). Waiting for the file is the honest
            // answer; the wait costs nothing when nothing arrives, and re-sending would only queue more work on
            // a helper that is already behind.
            log("frame-send-refused, waiting for the file anyway: ${sent.exceptionOrNull()?.message?.take(50)}")
        }
        return awaitFrameFile(path, timeoutMs = timeoutMs, minBytes = minBytes, active = active)
    }

    /**
     * Reads [path] once the helper has finished writing it, or null when it never appeared.
     *
     * VD-1124 a15 (2): when the display has not drawn, the helper answers `NOFRAME` immediately — there is no file
     * to wait for, and waiting out the caller's whole deadline was 2 s (first frame) or 5 s (OCR) of the run's time.
     * The probe reads only while no other command waits for its reply ([replyLock]); the file decides everything else.
     */
    private suspend fun awaitFrameFile(
        path: String,
        timeoutMs: Long,
        minBytes: Long,
        active: ShellSession? = null,
    ): ByteArray? {
        val deadline = clock() + timeoutMs
        var lastSize = -1L
        var stableSince = 0L
        // A count as well as a deadline: the wait is measured on an injected clock, and a clock that never
        // advances (a test double, a stalled monotonic source) would otherwise turn "no picture" into a loop
        // that never returns.
        var polls = 0
        var statFailures = 0
        var helperConfirmedReady = false
        while (clock() < deadline && polls < MAX_FRAME_POLLS) {
            polls++
            framePollTotal.incrementAndGet()
            val statRun = runCatching { transport.exec("stat -c %s $path 2>/dev/null", 2_000) }
            if (statRun.isFailure) {
                statFailures++
                if (statFailures >= 3) {
                    lastFramePollCount = polls
                    lastCaptureRefusal = "stat_unavailable"
                    log("frame-refused why=stat_unavailable polls=$polls")
                    return null
                }
            } else {
                statFailures = 0
            }
            val size = statRun.getOrNull()?.trim()?.toLongOrNull() ?: -1L
            // DIAG 11-23 (vivo): the file is on disk every time, yet this read never sees it. Say why, once per wait.
            if (size <= 0 && polls == 1) log("frame-stat-diag path=$path err=${statRun.exceptionOrNull()?.let { it.javaClass.simpleName + ":" + it.message?.take(160) }} raw=${statRun.getOrNull()?.take(160)?.replace("\n", "|")}")
            if (size <= 0) {
                lastSize = -1L
                // Surface helper replies immediately: NOFRAME or ERROR frame-write/encode ends the wait instead of
                // spinning until the deadline and misreporting `file_never_appeared`.
                if (active != null) {
                    when (val probe = probeFrameReply(active)) {
                        FrameProbe.NoFrame -> {
                            lastFramePollCount = polls
                            lastCaptureRefusal = "helper_noframe"
                            log("frame-refused why=helper_noframe path=$path polls=$polls")
                            return null
                        }
                        is FrameProbe.Error -> {
                            lastFramePollCount = polls
                            lastCaptureRefusal = "helper_error:${probe.detail.take(64)}"
                            log("frame-refused why=helper_error detail=${probe.detail} path=$path polls=$polls")
                            return null
                        }
                        is FrameProbe.Ready -> {
                            helperConfirmedReady = true
                            log("frame-reply-ready path=${probe.path} waiting-stat polls=$polls")
                        }
                        FrameProbe.None -> Unit
                    }
                }
                kotlinx.coroutines.delay(if (helperConfirmedReady) 50 else 200)
                continue
            }
            if (size != lastSize) {
                lastSize = size
                stableSince = clock()
                if (!helperConfirmedReady && active != null && probeFrameReply(active) is FrameProbe.Ready) {
                    helperConfirmedReady = true
                }
                if (!helperConfirmedReady) {
                    kotlinx.coroutines.delay(150)
                    continue
                }
            }
            // A 1080x2400 screen cannot compress below ~8 KiB: for the OCR path a smaller file is a frame still being
            // written or a display that has not drawn yet (the first capture on a fresh display was 4.4 KB of blank
            // page). The live-window first frame passes a lower floor on purpose: a blank display is a valid picture
            // to show while the target starts.
            if (size < minBytes) {
                lastSize = size
                // The floor is a size probe, not a verdict: a display that has not drawn yet writes a *whole* PNG
                // and the loop would wait for one that never grows. Record the shape so the refusal that follows
                // (or replaces it, if the file stops appearing entirely) names the case.
                lastCaptureRefusal = "below_floor size=$size min=$minBytes"
                kotlinx.coroutines.delay(150)
                continue
            }
            // If the helper already confirmed an atomic FRAME write, read immediately; otherwise wait for size stability.
            if (helperConfirmedReady || clock() - stableSince >= 1_200) {
                val bytes = transport.readFile(path)
                if (bytes != null && bytes.size >= 8 && isPng(bytes)) {
                    lastFramePollCount = polls
                    lastCaptureRefusal = "none"
                    log("frame-ok lease-path=$path bytes=${bytes.size} polls=$polls confirmed=$helperConfirmedReady")
                    return bytes
                }
                lastCaptureRefusal = "not_a_whole_png"
            }
            kotlinx.coroutines.delay(150)
        }
        lastFramePollCount = polls
        lastCaptureRefusal = "file_never_appeared"
        log("frame-refused why=file_never_appeared path=$path polls=$polls")
        return null
    }

    /**
     * A whole PNG, not the start of one.
     *
     * The signature alone was not enough: a file caught mid-write passed it at 57 bytes and the recogniser then
     * refused to decode it (2026-11-19, 5560). A PNG ends with the IEND chunk, and its IHDR must name a
     * plausible size — those two checks are what "the helper finished writing" actually looks like.
     */
    private companion object {
        /**
         * The smallest a real PNG of this screen can be.
         *
         * Measured: a drawn 1080x2400 settings page is ~118 KB; a blank one was 4.4 KB. The threshold is far
         * below the real size and far above the blank one, so it separates "the display has drawn" from "it has
         * not" without being a size the layout can drift under.
         */
        const val MIN_FRAME_BYTES = 8_192L

        /** The vivo stays-alive probe's 15 s: a successful frame this old gets a `frame-inline-stale` line. */
        const val STALE_FRAME_LOG_MS = 15_000L

        /** Bounded retries to wait for a post-action frame when `minCapturedAtMs` is requested. */
        const val FRESH_FRAME_RETRIES = 3
        const val FRESH_FRAME_RETRY_DELAY_MS = 100L

        /** 45 s of real waiting, at ~150 ms a poll. The backstop for a clock that does not advance. */
        const val MAX_FRAME_POLLS = 320

        /**
         * How long the OCR fallback waits for a frame.
         *
         * The same five seconds the recogniser itself is given: a page that has not produced a picture in five
         * seconds is not going to be read by the fallback this turn, and waiting longer only spends the run's budget
         * on a screen nobody can see (measured on vivo: two 45 s waits were the whole run).
         */
        const val OCR_CAPTURE_TIMEOUT_MS = 5_000L
        private const val MAX_ACTION_FRAME_AGE_MS = 2_000L

        /** How long the "did the helper say there is no picture" probe waits: enough to drain a buffer, not a wait. */
        const val NOFRAME_PROBE_MS = 30

        /** More unread answers than a run leaves behind between two stills. */
        const val STALE_REPLY_MAX = 16
    }

    internal sealed interface FrameProbe {
        data object None : FrameProbe
        data object NoFrame : FrameProbe
        data class Error(val detail: String) : FrameProbe
        data class Ready(val path: String) : FrameProbe
    }

    /**
     * Whether the helper answered this still with `NOFRAME`; false while anything else is, or nothing has, arrived.
     *
     * Never reads while another command waits for its reply: that reply would be lost to it.
     */
    internal fun helperSaidNoFrame(active: ShellSession): Boolean =
        probeFrameReply(active) == FrameProbe.NoFrame

    internal fun probeFrameReply(active: ShellSession): FrameProbe {
        if (!replyLock.tryLock()) return FrameProbe.None
        try { return readFrameProbe(active) } finally { replyLock.unlock() }
    }

    /** Throws away answers no one waited for, so an earlier still's late `NOFRAME` cannot end the next one. */
    private fun dropStaleReplies(active: ShellSession) {
        if (!replyLock.tryLock()) return
        try {
            repeat(STALE_REPLY_MAX) {
                if (!active.hasBufferedInput()) return
                val line = runCatching { active.readLine(NOFRAME_PROBE_MS) }.getOrNull() ?: return
                (HelperProtocol.parse(line) as? HelperProtocol.Reply.Heartbeat)?.let { VdDiagnostics.beat(it.displayId, clock()) }
            }
        } finally {
            replyLock.unlock()
        }
    }

    private fun readFrameProbe(active: ShellSession): FrameProbe {
        repeat(3) {
            // A short read, not zero: a zero-length window can expire before the first socket read, which is how this
            // probe would miss a reply that had already arrived. 30 ms is enough to drain what is buffered and too
            // short to become part of the run's time.
            val line = runCatching { active.readLine(NOFRAME_PROBE_MS) }.getOrNull() ?: return FrameProbe.None
            when (val reply = HelperProtocol.parse(line)) {
                HelperProtocol.Reply.NoFrame -> return FrameProbe.NoFrame
                is HelperProtocol.Reply.Failed -> return FrameProbe.Error(reply.detail)
                is HelperProtocol.Reply.Frame -> return FrameProbe.Ready(reply.path)
                is HelperProtocol.Reply.Heartbeat -> VdDiagnostics.beat(reply.displayId, clock())
                is HelperProtocol.Reply.Note -> Unit
                else -> return FrameProbe.None
            }
        }
        return FrameProbe.None
    }

    private fun isPng(bytes: ByteArray): Boolean {
        if (bytes.size < 64) return false
        val signature = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        if (!signature) return false
        // The 12 trailing bytes a PNG cannot end without: length 0, "IEND", crc 0xAE426082.
        val tail = bytes.size - 12
        val hasEnd = bytes[tail + 4] == 'I'.code.toByte() && bytes[tail + 5] == 'E'.code.toByte() &&
            bytes[tail + 6] == 'N'.code.toByte() && bytes[tail + 7] == 'D'.code.toByte()
        return hasEnd
    }

    private fun isJpeg(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        return bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[bytes.size - 2] == 0xFF.toByte() &&
            bytes[bytes.size - 1] == 0xD9.toByte()
    }

    /** Moves [rootTaskId] to [toDisplayId] via the live helper Binder command (`movetask`), or null if unsupported. */
    fun moveTaskViaBinder(lease: VirtualDisplayLease, rootTaskId: Int, toDisplayId: Int, timeoutMs: Long = 5_000L): TaskMove.MoveOutcome? {
        val current = liveLease(lease) ?: return null
        if (!current.usable) return null
        return moveTaskBinder(rootTaskId, toDisplayId, timeoutMs)
    }

    /** Moves [rootTaskId] to [toDisplayId] via the live helper Binder command (`movetask`) on the current active lease. */
    fun moveTaskBinder(rootTaskId: Int, toDisplayId: Int, timeoutMs: Long = 5_000L): TaskMove.MoveOutcome? {
        val current = lease ?: return null
        if (current.terminal || !current.usable) return null
        val active = session ?: return null
        replyLock.lock()
        return try {
            val sent = runCatching {
                sessionLock.lock()
                try { active.sendLine(HelperProtocol.moveTaskCommand(rootTaskId, toDisplayId)) } finally { sessionLock.unlock() }
            }.isSuccess
            if (!sent) return null
            val deadline = clock() + timeoutMs
            while (clock() < deadline) {
                val line = runCatching { active.readLine(200) }.getOrNull() ?: continue
                when (val reply = HelperProtocol.parse(line)) {
                    is HelperProtocol.Reply.Heartbeat -> VdDiagnostics.beat(reply.displayId, clock())
                    is HelperProtocol.Reply.Note -> Unit
                    is HelperProtocol.Reply.MoveTaskOk ->
                        return TaskMove.MoveOutcome(rootTaskId, toDisplayId, refused = false, verified = true, error = null)
                    is HelperProtocol.Reply.MoveTaskErr ->
                        return TaskMove.MoveOutcome(rootTaskId, toDisplayId, refused = true, verified = false, error = reply.detail)
                    is HelperProtocol.Reply.Failed ->
                        return null
                    else -> Unit
                }
            }
            null
        } finally {
            replyLock.unlock()
        }
    }

    /** Lists root tasks directly through the live helper Binder command (`list-tasks`), or null if unsupported. */
    fun listRootTasksViaBinder(lease: VirtualDisplayLease, timeoutMs: Long = 3_000L): List<TaskMove.RootTask>? {
        val current = liveLease(lease) ?: return null
        if (!current.usable) return null
        return listRootTasksBinder(timeoutMs)
    }

    /** Lists root tasks directly through the live helper Binder command (`list-tasks`) on the current active lease. */
    fun listRootTasksBinder(timeoutMs: Long = 3_000L): List<TaskMove.RootTask>? {
        val current = lease ?: return null
        if (current.terminal || !current.usable) return null
        val active = session ?: return null
        replyLock.lock()
        return try {
            val sent = runCatching {
                sessionLock.lock()
                try { active.sendLine(HelperProtocol.LIST_TASKS_COMMAND) } finally { sessionLock.unlock() }
            }.isSuccess
            if (!sent) return null
            val tasks = mutableListOf<TaskMove.RootTask>()
            val deadline = clock() + timeoutMs
            while (clock() < deadline) {
                val line = runCatching { active.readLine(200) }.getOrNull() ?: continue
                when (val reply = HelperProtocol.parse(line)) {
                    is HelperProtocol.Reply.Heartbeat -> VdDiagnostics.beat(reply.displayId, clock())
                    is HelperProtocol.Reply.Note -> Unit
                    is HelperProtocol.Reply.ListedTask ->
                        tasks += TaskMove.RootTask(reply.id, reply.displayId, reply.pkg, reply.userId)
                    HelperProtocol.Reply.ListTasksEnd -> return tasks
                    is HelperProtocol.Reply.Failed -> return null
                    else -> Unit
                }
            }
            if (tasks.isEmpty()) null else tasks
        } finally {
            replyLock.unlock()
        }
    }

    /** Starts the H.264 stream; the caller connects to the returned loopback port. */
    suspend fun startStream(lease: VirtualDisplayLease, requestedFps: Int): Int? {
        val current = liveLease(lease) ?: return null
        if (!current.usable) return null
        val active = session ?: return null
        replyLock.lock()
        try {
            runCatching {
                sessionLock.lock()
                try { active.sendLine(HelperProtocol.fpsCommand(requestedFps)) } finally { sessionLock.unlock() }
            }.getOrElse { return null }
            readReply(active, timeoutMs = 5_000)
            runCatching { active.sendLine(HelperProtocol.streamCommand()) }.getOrElse { return null }
            val reply = readReply(active, timeoutMs = 15_000) as? HelperProtocol.Reply.Streaming ?: return null
            return reply.port.takeIf { it in 1..65535 }
        } finally {
            replyLock.unlock()
        }
    }

    /** Live frame-rate change; the helper caps it at the panel and the encoder. */
    suspend fun setStreamFps(lease: VirtualDisplayLease, fps: Int): Int? {
        val current = liveLease(lease) ?: return null
        if (!current.usable) return null
        val active = session ?: return null
        replyLock.lock()
        try {
            runCatching {
                sessionLock.lock()
                try { active.sendLine(HelperProtocol.fpsCommand(fps)) } finally { sessionLock.unlock() }
            }.getOrElse { return null }
            return (readReply(active, timeoutMs = 5_000) as? HelperProtocol.Reply.FpsChanged)?.fps
        } finally {
            replyLock.unlock()
        }
    }

    /**
     * M01b: asks the encoder for an immediate key frame.
     *
     * A decoder that has just attached a surface has no reference frames, so it cannot draw anything until an
     * I frame arrives. Returns false when the command could not be sent or the helper did not acknowledge it;
     * the stream keeps running either way (the next GOP still comes).
     */
    suspend fun requestKeyFrame(lease: VirtualDisplayLease): Boolean {
        val current = liveLease(lease) ?: return false
        if (!current.usable) return false
        val active = session ?: return false
        replyLock.lock()
        try {
            val sent = runCatching {
                sessionLock.lock()
                try { active.sendLine(HelperProtocol.keyframeCommand()) } finally { sessionLock.unlock() }
            }.isSuccess
            if (!sent) return false
            return readReply(active, timeoutMs = 2_000) is HelperProtocol.Reply.KeyFrame
        } finally {
            replyLock.unlock()
        }
    }

    /**
     * M01b: tells the helper to stop encoding, without waiting for its reply.
     *
     * Fire-and-forget on purpose: this runs on the stop path, where the display is about to be released anyway
     * (`teardownSession` sends `streamstop` too). Waiting for `STREAMSTOPPED` here would make the owner's Stop
     * hang on a helper that is already behind.
     */
    fun sendStreamStop(lease: VirtualDisplayLease): Boolean {
        val current = liveLease(lease) ?: return false
        if (!current.usable) return false
        val active = session ?: return false
        return runCatching {
            sessionLock.lock()
            try { active.sendLine(HelperProtocol.STREAM_STOP_COMMAND) } finally { sessionLock.unlock() }
        }.isSuccess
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
        // D3: no display, no heartbeat worth showing. The page says "—" rather than an age that keeps growing.
        VdDiagnostics.released()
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
    internal fun readReply(session: ShellSession, timeoutMs: Int): HelperProtocol.Reply? {
        val deadline = clock() + timeoutMs
        while (clock() < deadline) {
            val line = runCatching { session.readLine(250) }.getOrNull() ?: continue
            val reply = HelperProtocol.parse(line)
            // D3: the heartbeat is the only evidence the helper is alive, and it carries the display id it
            // believes it owns. That is exactly what the diagnostics page shows; record it at the one place every
            // reply passes through, so no caller has to remember to.
            if (reply is HelperProtocol.Reply.Heartbeat) {
                VdDiagnostics.beat(reply.displayId, clock())
                continue
            }
            if (reply is HelperProtocol.Reply.Note) continue
            // M01b: a still capture answers on stdout with `FRAME ...`, and the capture itself waits on the
            // file rather than this line. If a capture happened while a stream command was waiting, that
            // stale answer is not the reply to the command.
            if (reply is HelperProtocol.Reply.Frame ||
                reply is HelperProtocol.Reply.FrameB64Begin ||
                reply is HelperProtocol.Reply.FrameB64Data ||
                reply is HelperProtocol.Reply.FrameB64End
            ) continue
            // A `NOFRAME` is the answer to a `frame`/`recapture` command *of a different command*: still captures
            // wait on the PNG in the file system and never read their reply, so it stays in the buffer. Returning it
            // here answers a `fps` with "there is no picture", and the `stream` after it then reads the previous
            // command's `FPS` and reports `port=null` (measured on 5560, 2026-11-24: the live stream was refused
            // 12 ms after the codec started, because the earlier 2 s first-frame capture had left this line behind).
            if (reply is HelperProtocol.Reply.NoFrame) continue
            // `streamstop` is sent without waiting, and a socket closed under the encoder says so on its own: neither
            // answers the command that follows (a kept screen's next run stops the old stream, then starts its own).
            if (reply is HelperProtocol.Reply.Stopped && reply.kind == "STREAMSTOPPED") continue
            if (reply is HelperProtocol.Reply.Unexpected && reply.line.startsWith("STREAM_ERROR")) continue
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
