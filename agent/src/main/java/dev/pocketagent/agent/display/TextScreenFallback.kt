/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Sources: app/src/main/java/com/wangzan101/mika/cap/phone/a11y/{ScreenCapture,PhoneOcr,AndroidScreen}.kt
 *            core/src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenSession.kt (the OCR-wait policy)
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.display
 *  - the screenshot is our helper's own frame (`capturePreviewPng`, the path step screenshots already use)
 *    rather than a second screencap mechanism
 *  - the OCR engine is an interface; the ML Kit clients live in `m0c-lib` where Android types belong
 *  - Mika's `OCR_WAIT_MS`/`OCR_WAIT_POOR_MS` policy is kept as a deadline: OCR must never become the thing the
 *    next model call waits on
 */
package dev.pocketagent.agent.display

import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.m0c.display.OcrLine

/**
 * Reads a screen from its picture, for the pages the accessibility tree cannot describe.
 *
 * Everything that touches Android is behind [capture] and [ocr]; the decisions above them — whether the picture
 * is blank, whether the words are legible, when to stop asking — are the testable part and live here.
 */
class TextScreenFallback(
    /**
     * The display's latest frame, with its origin on screen, or null when the capture path cannot provide one.
     *
     * E1: a main-screen capture is a picture of **one window**, so its pixels are not screen pixels; the origin is what
     * turns a recognised point back into a place to tap. A whole-screen capture reports (0, 0).
     */
    private val captureFrame: suspend (Set<String>) -> dev.pocketagent.m0c.display.CapturedFrame?,
    /**
     * Whether the capture path's last failure was the platform refusing to photograph the window (FLAG_SECURE).
     *
     * A protected page is not an absent one: the owner has a screen to fix, and the loop's existing PROTECTED handback
     * is the honest answer. Without this, `screenshot_secure` arrived as `no_capture` and the run said "I could not
     * look" about a page it was never allowed to look at (VD-1124 G5).
     */
    private val captureWasProtected: () -> Boolean = { false },
    /**
     * Why [capture] returned nothing, when the caller can say.
     *
     * `no_capture` alone was the whole diagnosis on vivo: the capture had six ways to end empty (no lease, no
     * session, a file that never appeared, a frame under the size floor, a short read) and the log could not tell
     * which one cost the run. Null keeps a caller without a reason exactly as it was.
     */
    private val captureRefusal: () -> String = { "none" },
    private val ocr: dev.pocketagent.m0c.display.ScreenOcr,
    /** The display's size, for the ported area rules. */
    private val size: () -> Pair<Int, Int> = { 1080 to 2400 },
    /** How long OCR may take before the loop is better off with "no view" than another second of waiting. */
    private val budget: OcrBudget = OcrBudget(),
    /**
     * Whether the picture is one flat colour — FLAG_SECURE's signature — and how much of it is not black.
     *
     * Injected because decoding a PNG needs Android's BitmapFactory, which a host unit test does not have; the
     * rule that *uses* these facts is what the tests are about.
     */
    private val frameFacts: (ByteArray) -> FrameFacts? = ::bitmapFrameFacts,
    private val log: (String) -> Unit = {},
    /**
     * M01c: the judged frame, for the live window's still picture.
     *
     * Called for every successful capture, including a refused one (`shareable == false`): the refused verdict is
     * what tells the live window to clear rather than show it. Null keeps every existing caller/test unchanged.
     */
    private val onSample: ((dev.pocketagent.contracts.FrameSample) -> Unit)? = null,
) {

    /** What the last call decided, for the log line that answers "why is there no picture view". */
    @Volatile
    var lastOutcome: String = "none"
        private set

    /**
     * The observation generation [lastOutcome] belongs to.
     *
     * The loop asks "was the frame I just read blank?" after the fallback has run, and an older answer must not
     * describe a newer screen: a blank read one turn ago says nothing about a page that is readable now.
     */
    @Volatile
    var lastJudgedGeneration: Long = -1L
        private set

    /** The facts of the last captured frame: flat colour and non-black share, measured once per capture. */
    @Volatile
    private var lastFacts: FrameFacts? = null

    /**
     * Whether [observation]'s frame was a display that is drawing nothing.
     *
     * True only for the observation the last fallback run actually captured: a blank frame means the run waits and
     * captures again rather than handing it to the planner as a page.
     */
    fun blankFor(observation: Observation): Boolean =
        lastOutcome == BLANK_OUTCOME &&
            lastJudgedGeneration == observation.generation &&
            !protectedFor(observation.generation)

    /**
     * The view for [observation], or null when the picture had nothing readable.
     *
     * A secure page is reported through [OcrView.OcrResult.Protected] rather than as an empty screen: the owner
     * has to take over, and saying "I cannot read it" is the honest answer.
     */
    suspend fun viewFor(observation: Observation, displayId: Int, packageNames: Set<String>): DisplayPlanningView? {
        val view = sampleFrame(observation, displayId, packageNames).let { pair ->
            pair?.let { (sample, frame) -> viewFrom(sample, observation, displayId, packageNames, frame) }
        }
        // The verdict belongs to the observation it was captured for; the loop reads it to tell a blank display
        // from a blank page. E1 changed only where the pixels come from (one window, with an origin); the verdict
        // is still recorded here, for exactly the observation that asked.
        lastJudgedGeneration = observation.generation
        return view
    }

    /** One package, for callers and tests that drive a single-app run. */
    suspend fun viewFor(observation: Observation, displayId: Int, packageName: String): DisplayPlanningView? =
        viewFor(observation, displayId, setOf(packageName))

    /**
     * M06a: the frame bound to this observation, with proof of the screen it came from.
     *
     * Unlike [sample], a failed capture is a typed [dev.pocketagent.agent.vision.FrameOutcome.Refused] and never an
     * older frame: the caller asked "what is on the screen now", and the previous screen's bytes are not an answer.
     * The frame's shareability is still decided here, once; a sensitive page or a blocklisted app produces a
     * [dev.pocketagent.agent.vision.BoundFrame] with `shareable == false` so local OCR may read it while no upload
     * path will.
     */
    suspend fun bound(
        observation: Observation,
        displayId: Int,
        leaseId: String,
        capturedAtMs: Long,
        packages: Set<String> = emptySet(),
    ): dev.pocketagent.agent.vision.FrameOutcome {
        // H2: the same live package set the text path uses. `emptySet()` here meant a window screenshot had nothing
        // to choose from, so a vision-only screen on a virtual display photographed nothing at all.
        val captured = runCatching { captureFrame(packages) }.getOrNull()
        val png = captured?.png
        if (png == null) {
            // J3: a secure window is a protected page, not an absent one — the same answer the text path gives.
            if (captureWasProtected()) {
                protected = true
                protectedGeneration = observation.generation
                lastOutcome = PROTECTED_OUTCOME
                log("ocr-fallback display=$displayId outcome=protected why=screenshot_secure bound")
                return dev.pocketagent.agent.vision.FrameOutcome.Refused(
                    dev.pocketagent.agent.vision.FrameRefusalKind.SECURE_CAPTURE,
                )
            }
            lastOutcome = "no_capture:${captureRefusal()}"
            log("ocr-fallback display=$displayId outcome=no_capture why=${captureRefusal()} bound")
            return dev.pocketagent.agent.vision.FrameOutcome.Refused(
                dev.pocketagent.agent.vision.FrameRefusalKind.NO_CAPTURE,
            )
        }
        val (displayWidth, displayHeight) = size()
        val facts = runCatching { frameFacts(png) }.getOrNull()
        lastFacts = facts
        // The picture's own size when it was measured; the display's when the frame was not decoded. The origin is
        // the crop's, which is (0,0) for a whole-display still.
        val width = facts?.width?.takeIf { it > 0 } ?: displayWidth
        val height = facts?.height?.takeIf { it > 0 } ?: displayHeight
        // J6: the window this picture was chosen for has to be the window this observation names. A window screenshot
        // is of one window; reading it against another one's tree is how a tap lands on a control that was never
        // photographed. The same package set the text path uses decides which window that is.
        val window = observation.windows.lastOrNull {
            it.type == WindowType.APPLICATION && (packages.isEmpty() || it.pkg in packages)
        }
        if (captured != null && captured.windowId != 0 && window?.windowId != captured.windowId) {
            lastOutcome = "window_mismatch:${captured.windowId}!=${window?.windowId}"
            log("ocr-fallback display=$displayId outcome=window_mismatch frame=${captured.windowId} window=${window?.windowId}")
            return dev.pocketagent.agent.vision.FrameOutcome.Refused(
                dev.pocketagent.agent.vision.FrameRefusalKind.WINDOW_MISMATCH,
            )
        }
        // A black capture with no window is a display that is drawing nothing (the moment after a task was moved),
        // not a secure page: the owner has nothing to take over, and the loop should wait and capture again. A black
        // capture *with* a window is FLAG_SECURE, which is the owner's to solve.
        val blankDisplay = facts?.blank == true && observation.windows.none { it.type == WindowType.APPLICATION }
        val kind = when {
            observation.blockedApp -> dev.pocketagent.agent.vision.FrameRefusalKind.BLOCKED_APP
            observation.elements.any { it.sensitiveField || it.sensitive } ->
                dev.pocketagent.agent.vision.FrameRefusalKind.SENSITIVE_FIELD
            facts?.singleColour == true -> dev.pocketagent.agent.vision.FrameRefusalKind.SECURE_CAPTURE
            // Every window, not only the run's: a whole-display still shows whatever is drawn over it.
            observation.windows.any {
                it.type == WindowType.APPLICATION && dev.pocketagent.engine.AppBlocklist.blocked(it.pkg)
            } -> dev.pocketagent.agent.vision.FrameRefusalKind.BLOCKED_APP
            window == null -> dev.pocketagent.agent.vision.FrameRefusalKind.NO_APPLICATION_WINDOW
            else -> null
        }
        val reason = kind?.let { dev.pocketagent.contracts.FrameSample.FrameRefusal(it.name.lowercase()) }
        val judged = dev.pocketagent.contracts.FrameSample(
            png = png,
            width = width,
            height = height,
            shareable = kind == null,
            reason = reason,
        )
        lastFrame = judged
        // A live still is the display; a one-window picture would be shown at the display's geometry (see sampleFrame).
        if (captured?.windowId == 0) onSample?.invoke(judged)
        lastJudgedGeneration = observation.generation
        if (blankDisplay) {
            lastOutcome = BLANK_OUTCOME
            log("ocr-fallback display=$displayId outcome=blank bound permille=${facts?.nonBlackPermille}")
        } else if (kind != null) {
            lastOutcome = "frame_refused:${reason?.wire}"
            log("ocr-fallback display=$displayId outcome=frame_refused reason=${reason?.wire}")
        } else {
            lastOutcome = "proven"
        }
        return dev.pocketagent.agent.vision.FrameOutcome.Proven(
            dev.pocketagent.agent.vision.BoundFrame(
                sample = judged,
                stamp = observation.stampForPlan(),
                leaseId = leaseId,
                windowId = window?.windowId?.toString(),
                capturedAtMs = capturedAtMs,
                // J1: the scale is the window's size over the picture's, then the origin — one shared rule with OCR.
                geometry = dev.pocketagent.agent.vision.FrameMapping.geometryOf(
                    pictureWidth = width,
                    pictureHeight = height,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    originX = captured?.originX ?: 0,
                    originY = captured?.originY ?: 0,
                    windowWidth = captured?.windowWidth ?: 0,
                    windowHeight = captured?.windowHeight ?: 0,
                ),
                refusal = kind,
            ),
        )
    }

    /**
     * The frame for this observation, judged once, ready for anything that may share it.
     *
     * This is the seam W1e (a vision model asked to locate a control) plugs into: it takes the frame and the
     * verdict rather than deciding either for itself, so the exceptions the owner set are applied in one place.
     * Null means the capture path itself failed. A *refused* frame is still returned — with `shareable = false`
     * and a reason — because the local OCR may still read it even though it must not be uploaded.
     */
    suspend fun sample(observation: Observation, displayId: Int): dev.pocketagent.contracts.FrameSample? =
        sampleFrame(observation, displayId)?.first

    /**
     * The judged frame and where its pixels sit on the screen.
     *
     * The origin is part of the answer, not a second capture: asking twice would let the picture and the origin
     * describe different moments.
     */
    suspend fun sampleFrame(
        observation: Observation,
        displayId: Int,
        packages: Set<String> = emptySet(),
    ): Pair<dev.pocketagent.contracts.FrameSample, dev.pocketagent.m0c.display.CapturedFrame?>? {
        val frame = runCatching { captureFrame(packages) }.getOrNull()
        if (frame == null) {
            if (captureWasProtected()) {
                protected = true
                protectedGeneration = observation.generation
                lastOutcome = PROTECTED_OUTCOME
                log("ocr-fallback display=$displayId outcome=protected why=screenshot_secure")
                return null
            }
            lastOutcome = "no_capture:${captureRefusal()}"
            log("ocr-fallback display=$displayId outcome=no_capture why=${captureRefusal()}")
            return null
        }
        val png = frame.png
        val (width, height) = size()
        val facts = runCatching { frameFacts(png) }.getOrNull()
        lastFacts = facts
        val refusal = frameRefusal(observation, facts)
        val judged = dev.pocketagent.contracts.FrameSample(
            png = png,
            width = width,
            height = height,
            shareable = refusal == null,
            reason = refusal,
        )
        lastFrame = judged
        // M01c: the live window's still comes from this same capture; a refused frame reaches the publisher too, as
        // a clear instruction rather than a picture.
        //
        // Not when the picture is ONE WINDOW (`frame.windowId != 0`): the live window shows the display, and a cropped
        // picture would be shown at the display's geometry — a dialog would be stretched across the screen, and every
        // point the owner taps would be off. A window picture is for OCR, which knows its origin.
        if (frame.windowId == 0) onSample?.invoke(judged)
        if (refusal != null) {
            lastOutcome = "frame_refused:${refusal.wire}"
            log("ocr-fallback display=$displayId outcome=frame_refused reason=${refusal.wire}")
        } else {
            protected = false
            lastOutcome = "proven"
        }
        return judged to frame
    }

    /** The last frame judged, for the caller that wants it and for the log line about a refused one. */
    @Volatile
    var lastFrame: dev.pocketagent.contracts.FrameSample? = null
        private set

    /**
     * Whether this frame may be shown to a model.
     *
     * The owner's exceptions (2026-11-19): a blocked app, a screen with a sensitive field, a payment/password
     * page, and a capture that came back black — the last of which is FLAG_SECURE's signature. Each is a refusal
     * to *share*, not to read: the local recogniser may still read a frame that must never be uploaded.
     */
    private fun frameRefusal(
        observation: Observation,
        facts: FrameFacts?,
    ): dev.pocketagent.contracts.FrameSample.FrameRefusal? {
        if (observation.blockedApp) return REFUSED_BLOCKED_APP
        if (observation.elements.any { it.sensitiveField || it.sensitive }) return REFUSED_SENSITIVE
        if (facts?.singleColour == true) return REFUSED_SECURE_CAPTURE
        val pkg = observation.windows.lastOrNull { it.type == WindowType.APPLICATION }?.pkg
        if (pkg != null && dev.pocketagent.engine.AppBlocklist.blocked(pkg)) return REFUSED_BLOCKED_APP
        return null
    }

    private suspend fun viewFrom(
        sample: dev.pocketagent.contracts.FrameSample,
        observation: Observation,
        displayId: Int,
        packageNames: Set<String>,
        frame: dev.pocketagent.m0c.display.CapturedFrame?,
    ): DisplayPlanningView? {
        val png = sample.png
        // A screen that is entirely one colour is what FLAG_SECURE gives a capturer: nothing was drawn for us, and
        // no local recogniser can help either. The owner takes over.
        //
        // Unless the capture is black *and* no application window exists: that is the moment after a task was moved
        // between displays, when the display is drawing nothing at all. There is nothing for the owner to solve,
        // and the loop waits and captures again instead of reporting a protected screen (PhoneGo 5283a24, MIT).
        if (sample.reason == REFUSED_SECURE_CAPTURE) {
            if (lastFacts?.blank == true && observation.windows.none { it.type == WindowType.APPLICATION }) {
                lastOutcome = BLANK_OUTCOME
                log("ocr-fallback display=$displayId outcome=blank permille=${lastFacts?.nonBlackPermille}")
                return null
            }
            lastOutcome = "protected"
            log("ocr-fallback display=$displayId outcome=protected bytes=${png.size}")
            protected = true
            return null
        }
        val lines: List<OcrLine> = try {
            ocr.read(png)
        } catch (t: Throwable) {
            // A recogniser that failed is not "the screen has no text"; say so and let the caller decide.
            lastOutcome = "ocr_failed:${t.javaClass.simpleName}"
            log("ocr-fallback display=$displayId outcome=ocr_failed cause=${t.message?.take(80)}")
            return null
        }
        // TOOLS-1124 A3 (session A's half): the same run-wide set the tree view uses. Picking the last APPLICATION
        // window adopted whatever was drawn over the page — an IME, a system dialog, the owner's other app — and a
        // page that handed over to another package of the run (Settings' intelligence search) was read against the
        // wrong window or refused. The run's allowed set is the only identity this view needs.
        //
        // H3: there is no "any application window" fallback. When nothing on screen belongs to the run's packages,
        // the honest answer is that this picture is not the run's page — returning the topmost foreign window would
        // hang the recognised text on an app the run may not act on, and the model would then be told its taps are
        // on a page it can reach.
        val window = observation.windows.lastOrNull {
            it.type == WindowType.APPLICATION && it.pkg in packageNames
        } ?: run {
            lastOutcome = "no_window_for_packages"
            log("ocr-fallback display=$displayId outcome=no_window_for_packages allowed=${packageNames.size}")
            return null
        }
        // J6: a window screenshot is a picture of ONE window; it must be the window this view will read. The window
        // chosen here is already the run's, so a frame of a different window means the screen changed between the
        // capture and this read — its points describe a control that was never photographed.
        if (frame != null && frame.windowId != 0 && frame.windowId != window.windowId) {
            lastOutcome = "window_mismatch:${frame.windowId}!=${window.windowId}"
            log("ocr-fallback display=$displayId outcome=window_mismatch frame=${frame.windowId} window=${window.windowId}")
            return null
        }
        val screen = ocrScreenOf(
            elements = observation.elements,
            window = window,
            width = sample.width,
            height = sample.height,
        )
        // J1/J2: the picture's own size, the window's size and the crop's origin — the same geometry the vision path
        // builds, so a scaled window picture gives one answer on both routes.
        val (displayWidth, displayHeight) = size()
        val geometry = if (frame != null) {
            dev.pocketagent.agent.vision.FrameMapping.geometryOf(
                pictureWidth = lastFacts?.width?.takeIf { it > 0 } ?: sample.width,
                pictureHeight = lastFacts?.height?.takeIf { it > 0 } ?: sample.height,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                originX = frame.originX,
                originY = frame.originY,
                windowWidth = frame.windowWidth,
                windowHeight = frame.windowHeight,
            )
        } else {
            null
        }
        return when (val result = OcrView.build(
            stamp = observation.stampForPlan(),
            window = window,
            screen = screen,
            recognized = lines,
            capturedBlack = false,
            geometry = geometry,
        )) {
            is OcrView.OcrResult.Readable -> {
                lastOutcome = "readable lines=${result.lines.size} quality=${result.quality.quality?.wire ?: "unknown"}"
                log(
                    "ocr-fallback display=$displayId outcome=readable lines=${result.lines.size} " +
                        "quality=${result.quality.quality?.wire ?: "unknown"} " +
                        // Every line, not a sample: this is the only record of what the picture said, and a manual run
                        // has nothing else to compare the model's choice against.
                        "lines=${result.lines.joinToString(" | ") { it.text }}",
                )
                result.view
            }
            OcrView.OcrResult.Protected -> {
                lastOutcome = "protected"
                protected = true
                log("ocr-fallback display=$displayId outcome=protected")
                null
            }
            is OcrView.OcrResult.Empty -> {
                lastOutcome = "empty"
                log("ocr-fallback display=$displayId outcome=empty quality=${result.quality.quality?.wire ?: "unknown"}")
                null
            }
        }
    }

    companion object {
        val REFUSED_BLOCKED_APP = dev.pocketagent.contracts.FrameSample.FrameRefusal("blocked_app")
        val REFUSED_SENSITIVE = dev.pocketagent.contracts.FrameSample.FrameRefusal("sensitive_field")
        val REFUSED_SECURE_CAPTURE = dev.pocketagent.contracts.FrameSample.FrameRefusal("secure_capture")

        /**
         * The outcome of a frame that showed a display drawing nothing.
         *
         * Its own word rather than `protected`: the owner has nothing to solve on a blank display, and the loop's
         * reaction is to wait and capture again (PhoneGo 5283a24, MIT).
         */
        const val BLANK_OUTCOME = "blank"

        /** The platform refused to photograph the window (FLAG_SECURE); the owner has to take over. */
        const val PROTECTED_OUTCOME = "protected"
    }

    /**
     * True when the failure for *this* observation was a screen that cannot be captured.
     *
     * Per generation, not a latch: a secure page once seen must not make every later read look protected (VD-1124
     * G6). `blankFor` and the loop's handback both ask about the observation in hand.
     */
    @Volatile
    private var protectedGeneration: Long = Long.MIN_VALUE

    /** Whether the observation [generation] was refused because the window cannot be captured. */
    fun protectedFor(generation: Long): Boolean = protectedGeneration == generation

    /** The compatibility spelling for callers with no observation: true only while the last read said protected. */
    var protected: Boolean = false
        private set
}

/** How long OCR may take, and when it is worth doing at all. */
data class OcrBudget(
    /** Mika: 2 s for a normal read, 5 s when the tree was the poor one — here the tree is *absent*, so the long one. */
    val waitMs: Long = 5_000L,
)

/**
 * Measures the frame once, on the bitmap the capture path just wrote.
 *
 * Null when the PNG cannot be decoded: an unreadable capture is neither flat nor blank, and guessing either way
 * would refuse a page the owner can see. One decode answers both questions (flat colour for FLAG_SECURE, non-black
 * share for a display that is drawing nothing) — the second decode is what this seam exists to avoid.
 */
internal fun bitmapFrameFacts(png: ByteArray): FrameFacts? {
    val bitmap = runCatching {
        android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
    }.getOrNull() ?: return null
    return runCatching {
        FrameFacts.sample(bitmap.width, bitmap.height) { x, y -> bitmap.getPixel(x, y) }
    }.getOrNull().also { bitmap.recycle() }
}


/** The stamp a plan is built against, from the observation itself. */
internal fun Observation.stampForPlan(): dev.pocketagent.contracts.ObservationStamp =
    dev.pocketagent.contracts.ObservationStamp(
        taskId = taskId,
        epoch = epoch,
        displayId = displayId,
        incarnation = incarnation,
        generation = generation,
        contentVersion = contentVersion,
    )
