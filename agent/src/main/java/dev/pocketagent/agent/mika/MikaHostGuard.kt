package dev.pocketagent.agent.mika

import dev.pocketagent.agent.display.BLIND_AFTER_FIRST_VIEW_MS
import dev.pocketagent.agent.display.BLIND_BEFORE_FIRST_VIEW_MS
import dev.pocketagent.agent.display.EMPTY_PAGE_MS
import dev.pocketagent.agent.display.EscapedApp
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.m0c.display.TaskMove

/**
 * Why the host ended a Mika run itself, before the loop spent its whole budget on a screen it cannot use.
 *
 * Deliberately not Mika's `FailKind`: those classify the model's ending, and these five are facts about the phone
 * that the host is the only party able to see. [MikaRun.Finished] carries one so `DisplayRun.mikaEndingOf` can put
 * the run's ending back in the old loop's vocabulary instead of reporting every one of them as "gave up".
 */
internal enum class MikaHostEnding {
    /** The platform no longer has the task's display (wireless debugging went away, the helper died). */
    DisplayLost,

    /** The target app left the task's display for the owner's and could not be brought back. */
    EscapedToMain,

    /** The display exists but no application window does: the target's process is gone. */
    AppClosed,

    /** Repeated attempts to launch the target app failed or crashed before reaching the foreground. */
    AppLaunchFailed,

    /** There is a window but not one node in it: a self-drawn app (WeChat) gives the accessibility tree nothing. */
    EmptyTree,

    /**
     * WeChat's tree was empty and the frame's OCR had no words either.
     *
     * Its own ending so the card says the WeChat picture is unreadable instead of sending the owner to a switch the
     * app does not have (V2405A, WeChat 8.0.80, 11-28).
     */
    WeChatTree,

    /** A virtual display has a foreground window but cannot supply a current frame. */
    VirtualFrameStale,
    MainLandingUnverified,

    /**
     * The owner pressed "handled it" on the same screen again and again; no reading will change, so no step can.
     * Reuses the mechanical-stuck handback.
     */
    OwnerHandledUnchanged,

    /** The owner skipped a question the run was frozen on; skipping is not an answer, so the run ends cleanly. */
    OwnerSkipped,

    /** Nobody answered the question within the owner wait; the run ends saying so instead of hanging. */
    OwnerTimeout,
}

/**
 * A host decision that ends the run, carried as cancellation so every Mika layer between the phone and the loop
 * rethrows it instead of turning it into a tool result.
 *
 * [detail] is a wire-shaped fact (`display_lost`, `app_closed_by_system`, `empty_tree_no_effect`, `vd-escape`), never
 * screen text. It becomes the handback's detail and the logcat line's rule.
 */
internal class MikaHalt(
    val ending: MikaHostEnding,
    val detail: String,
) : java.util.concurrent.CancellationException(detail)

/**
 * The host's own watch over the screen a Mika run is driving.
 *
 * The old loop (`DisplayAgentLoop` + `EngineSession`) learned four things on a real vivo that the Mika path had no
 * check for at all, and each of them was a run that spun to its budget on a screen nobody could use:
 *
 *  - **the display is gone** (b16): `displayExists` is asked before and after every read, exactly where the old
 *    loop asks. Nothing on the screen can answer it, so it is the host's question.
 *  - **the app escaped to display 0** (VD-1124 §3): the existing [EscapedApp] watcher judges the shell's own task
 *    listing before every read and the caller moves the task back with the same verified `TaskMove`. Two attempts,
 *    then the run hands back — the app is never followed to the owner's screen, and nothing is acted on there.
 *  - **the app's process is gone** (H8/H18): a display with no application window is not a page still loading. Once
 *    it has had the old loop's blind allowance, the run ends saying the system closed the app instead of reading
 *    nothing until the time budget runs out.
 *  - **the tree is empty** (H8/H18, V-17): a window with zero nodes is a self-drawn app. The old loop's empty-page
 *    allowance applies, and three taps that changed nothing on that same empty screen end the run rather than
 *    letting the model tap into the void.
 *
 * All of it is injected (clock, reader, listing, mover) so these rules are asserted on the JVM with no device; the
 * wiring in [MikaRun] only asks the platform.
 */
internal class MikaHostGuard(
    private val displayId: Int,
    private val pkg: String,
    private val displayExists: () -> Boolean,
    private val handedOver: () -> Boolean,
    private val listTasks: (() -> List<TaskMove.RootTask>?)?,
    private val moveTask: ((Int) -> TaskMove.MoveOutcome?)?,
    private val observe: () -> Observation,
    private val clock: () -> Long,
    /** Every action this run's port recorded, read after a read to count taps that changed nothing. */
    private val actions: () -> List<GateScreenPort.GateAction> = { emptyList() },
    private val log: (String) -> Unit = {},
    private val emptyBeforeFirstViewMs: Long = BLIND_BEFORE_FIRST_VIEW_MS,
    private val emptyAfterFirstViewMs: Long = BLIND_AFTER_FIRST_VIEW_MS,
    private val emptyPageMs: Long = EMPTY_PAGE_MS,
    /** N consecutive empty reads on one screen is stuck, whatever the clock says. */
    private val maxEmptyReads: Int = MAX_EMPTY_READS,
    /** Taps on one unchanged empty screen before the run stops trying to hit something that is not there. */
    private val maxNoEffectTaps: Int = MAX_NO_EFFECT_TAPS,
    /**
     * True when an empty tree is expected to be reconstructed from the frame's OCR (WeChat's self-drawn pages).
     *
     * The empty-page allowance must not end the run before the OCR read has had its chance; the port ends it with
     * its own reason when the picture also has no readable text.
     */
    private val ocrFallback: Boolean = false,
    /**
     * Main-display only: true when Miodo's own UI is currently the foreground window on display 0 (e.g. right after
     * answering an in-app confirmation card, or after `phone_back` popped the target app's root activity back to Miodo).
     * That state is own-UI foreground, NOT `app_closed_by_system`.
     */
    private val ownUiInFront: () -> Boolean = { false },
    /** Optional main-display callback asking Miodo's own UI to step aside once when it is covering the run's screen. */
    private val stepAsideOwnUi: () -> Boolean = { false },
) {

    @Volatile
    private var currentPkg: String = pkg

    @Volatile
    private var escape: EscapedApp? = buildEscape(pkg)

    private fun buildEscape(targetPkg: String): EscapedApp? =
        if (listTasks != null && moveTask != null && targetPkg.isNotBlank()) {
            EscapedApp(
                pkg = targetPkg,
                ownDisplay = displayId,
                handedOver = handedOver,
                log = log,
            )
        } else {
            null
        }

    /** Updates the guarded package after an in-run `phone_launch_app` switches to a different app. */
    fun updatePackage(nextPkg: String) {
        if (nextPkg.isBlank() || nextPkg == currentPkg) return
        currentPkg = nextPkg
        escape = buildEscape(nextPkg)
        resetEmpty()
    }

    /** Whether this run has ever seen a readable screen, which chooses the old loop's cold-start allowance. */
    private var firstViewSeen = false
    private var emptySince: Long? = null
    private var emptyReads = 0
    private var emptySignature: String? = null
    private var tapsAtEmptyStart = 0

    /**
     * The read the port hands the model, after the host has checked the things only the host can see.
     *
     * Throws [MikaHalt] rather than returning a sentinel: every layer between here and the loop already rethrows a
     * `CancellationException`, so the run ends at once instead of the model being offered a screen that is not there.
     */
    fun read(): Observation {
        if (!displayExists()) halt(MikaHostEnding.DisplayLost, "display_lost")
        checkEscape()
        var obs = observe()
        if (displayId == dev.pocketagent.contracts.MAIN_DISPLAY_ID &&
            obs.elements.isEmpty() &&
            obs.windows.none { it.type == WindowType.APPLICATION && !it.ownedByUs } &&
            ownUiInFront() &&
            stepAsideOwnUi()
        ) {
            obs = observe()
        }
        // The display may have gone between the check and the capture; the second answer is the one the action would
        // have been submitted into.
        if (!displayExists()) halt(MikaHostEnding.DisplayLost, "display_lost")
        checkDisplay(obs)
        checkEmptyTree(obs)
        return obs
    }

    /** Logs every host ending once, in the same shape the old loop's device lines use. */
    private fun halt(ending: MikaHostEnding, detail: String): Nothing {
        log("mika-guard ending=${ending.name.lowercase()} rule=$detail display=$displayId reads=$emptyReads taps=${attemptedTaps()}")
        throw MikaHalt(ending, detail)
    }

    /**
     * The old loop's pre-read escape judgement, from `DisplayRun.run`'s own watcher: judge, move, and judge again.
     *
     * A successful move is not a reason to reuse the read that was about to happen — the screen it described is the
     * one the app had left — so the caller reads after this returns, not before. A refused move is still an attempt,
     * and the cap is the same two attempts the old path counts.
     */
    private fun checkEscape() {
        val watcher = escape ?: return
        // Fine, Moved, and GaveUp are the only exits; PullBack spends an attempt and loops. One extra judgement after
        // the cap turns the last failed attempt into GaveUp, exactly as the old loop's next read would.
        repeat(EscapedApp.MAX_ATTEMPTS + 1) {
            when (val verdict = watcher.judge(listTasks!!.invoke().orEmpty())) {
                EscapedApp.Verdict.Fine, is EscapedApp.Verdict.Moved -> return
                is EscapedApp.Verdict.PullBack -> {
                    val outcome = runCatching { moveTask!!.invoke(verdict.taskId) }.getOrNull()
                    if (outcome == null) watcher.couldNotMove(verdict.taskId, "no_lease_shell")
                    else watcher.moved(verdict.taskId, outcome)
                }
                EscapedApp.Verdict.GaveUp -> halt(MikaHostEnding.EscapedToMain, "vd-escape")
            }
        }
        // Defensive: the attempt cap makes the loop above end in GaveUp. If a watcher implementation ever answered
        // otherwise, the honest host answer is still that the app is not on this screen.
        halt(MikaHostEnding.EscapedToMain, "vd-escape")
    }

    /** A frame from another display is not this run's screen; acting on it is how a tap lands on display 0. */
    private fun checkDisplay(obs: Observation) {
        if (obs.displayId != displayId) halt(MikaHostEnding.DisplayLost, "foreign_display")
    }

    /**
     * The old empty-page/blank rules, with the app-closed distinction the old loop did not have.
     *
     * A blocked app is not empty — the engine withheld it on purpose — so it never counts. A readable screen resets
     * everything: loading looks identical, which is why the allowance is time, not one read.
     */
    private fun checkEmptyTree(obs: Observation) {
        if (obs.blockedApp) {
            resetEmpty()
            return
        }
        if (obs.elements.isNotEmpty()) {
            firstViewSeen = true
            resetEmpty()
            return
        }
        // The OCR fallback is the read for this app: an empty tree is the input to it, not the ending. The port
        // throws its own empty reason if the picture has no words either.
        if (ocrFallback && obs.windows.any { it.type == WindowType.APPLICATION && !it.ownedByUs }) {
            resetEmpty()
            return
        }

        val now = clock()
        val signature = ObservationFacts.screenSignature(obs)
        val started = emptySince?.takeIf { signature == emptySignature }
        if (started == null) {
            // A different empty screen is a new stretch: its own allowance, and its own count of taps.
            emptySince = now
            emptyReads = 0
            emptySignature = signature
            tapsAtEmptyStart = attemptedTaps()
        }
        emptyReads++

        val appWindow = obs.windows.any { it.type == WindowType.APPLICATION && !it.ownedByUs }
        // In single-entry mode before any target app is launched, an empty display is expected and must not halt.
        if (!appWindow && currentPkg.isBlank()) {
            resetEmpty()
            return
        }
        // On the main display, Miodo's own UI is filtered out of `obs.windows`; its being in front (right after an
        // in-app confirmation answer or after `phone_back` exited the target app's root activity) is not `app_closed_by_system`.
        if (!appWindow && displayId == dev.pocketagent.contracts.MAIN_DISPLAY_ID && ownUiInFront()) {
            resetEmpty()
            return
        }
        val allowance = when {
            // No app window is the process-gone case (H8/H18). Before the first view it is also every cold start's
            // first frames, so it gets the same 12 s the old loop gives before its first readable screen.
            !appWindow -> if (firstViewSeen) emptyAfterFirstViewMs else emptyBeforeFirstViewMs
            // A window with no nodes is a self-drawn app; the old loop's empty-page allowance is the same 12 s.
            else -> emptyPageMs
        }
        val since = emptySince ?: now
        val taps = attemptedTaps() - tapsAtEmptyStart
        if (now - since >= allowance || emptyReads >= maxEmptyReads || taps >= maxNoEffectTaps) {
            val detail = when {
                taps >= maxNoEffectTaps -> "empty_tree_no_effect"
                !appWindow -> "app_closed_by_system"
                else -> "empty_tree"
            }
            halt(if (!appWindow) MikaHostEnding.AppClosed else MikaHostEnding.EmptyTree, detail)
        }
    }

    private fun resetEmpty() {
        emptySince = null
        emptyReads = 0
        emptySignature = null
        tapsAtEmptyStart = attemptedTaps()
    }

    /**
     * Taps the model asked for on this screen, accepted or refused.
     *
     * On an empty tree both mean the same thing: there is nothing to hit, and the port refuses an invented ref or
     * a point with `NOT_DISPATCHED`. Counting only completed taps would never reach the bound on the very screens
     * the rule exists for. Only taps count; a refused launch or a refused scroll is not the model tapping into the
     * void.
     */
    private fun attemptedTaps(): Int = actions().count { it.kind == "tap" }

    private companion object {
        /** Twelve reads on one empty screen is no longer a slow page; the old loop's clock ceiling is the same idea. */
        const val MAX_EMPTY_READS = 12

        /** Three taps on one unchanged empty screen are V-17's "2-3 taps had no effect". */
        const val MAX_NO_EFFECT_TAPS = 3
    }
}
