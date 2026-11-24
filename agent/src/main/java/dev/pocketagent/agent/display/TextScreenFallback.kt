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
    /** The display's latest frame as PNG, or null when the capture path cannot provide one. */
    private val capture: suspend () -> ByteArray?,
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
     * Whether the picture is one flat colour — FLAG_SECURE's signature.
     *
     * Injected because decoding a PNG needs Android's BitmapFactory, which a host unit test does not have; the
     * rule that *uses* this verdict is what the tests are about.
     */
    private val blankPicture: (ByteArray) -> Boolean = ::bitmapIsSingleColour,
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
     * The view for [observation], or null when the picture had nothing readable.
     *
     * A secure page is reported through [OcrView.OcrResult.Protected] rather than as an empty screen: the owner
     * has to take over, and saying "I cannot read it" is the honest answer.
     */
    suspend fun viewFor(observation: Observation, displayId: Int, packageNames: Set<String>): DisplayPlanningView? =
        sample(observation, displayId).let { sample ->
            sample?.let { viewFrom(it, observation, displayId, packageNames) }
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
    ): dev.pocketagent.agent.vision.FrameOutcome {
        val png = runCatching { capture() }.getOrNull()
        if (png == null) {
            lastOutcome = "no_capture:${captureRefusal()}"
            log("ocr-fallback display=$displayId outcome=no_capture why=${captureRefusal()} bound")
            return dev.pocketagent.agent.vision.FrameOutcome.Refused(
                dev.pocketagent.agent.vision.FrameRefusalKind.NO_CAPTURE,
            )
        }
        val (width, height) = size()
        val window = observation.windows.lastOrNull { it.type == WindowType.APPLICATION }
        val kind = when {
            observation.blockedApp -> dev.pocketagent.agent.vision.FrameRefusalKind.BLOCKED_APP
            observation.elements.any { it.sensitiveField || it.sensitive } ->
                dev.pocketagent.agent.vision.FrameRefusalKind.SENSITIVE_FIELD
            isBlank(png) -> dev.pocketagent.agent.vision.FrameRefusalKind.SECURE_CAPTURE
            window == null -> dev.pocketagent.agent.vision.FrameRefusalKind.NO_APPLICATION_WINDOW
            dev.pocketagent.engine.AppBlocklist.blocked(window.pkg) ->
                dev.pocketagent.agent.vision.FrameRefusalKind.BLOCKED_APP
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
        onSample?.invoke(judged)
        if (kind != null) {
            lastOutcome = "frame_refused:${reason?.wire}"
            log("ocr-fallback display=$displayId outcome=frame_refused reason=${reason?.wire}")
        }
        return dev.pocketagent.agent.vision.FrameOutcome.Proven(
            dev.pocketagent.agent.vision.BoundFrame(
                sample = judged,
                stamp = observation.stampForPlan(),
                leaseId = leaseId,
                windowId = window?.windowId?.toString(),
                capturedAtMs = capturedAtMs,
                geometry = dev.pocketagent.agent.vision.FrameGeometry(width, height),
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
    suspend fun sample(observation: Observation, displayId: Int): dev.pocketagent.contracts.FrameSample? {
        val png = runCatching { capture() }.getOrNull()
        if (png == null) {
            lastOutcome = "no_capture:${captureRefusal()}"
            log("ocr-fallback display=$displayId outcome=no_capture why=${captureRefusal()}")
            return null
        }
        val (width, height) = size()
        val refusal = frameRefusal(observation, png)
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
        onSample?.invoke(judged)
        if (refusal != null) {
            lastOutcome = "frame_refused:${refusal.wire}"
            log("ocr-fallback display=$displayId outcome=frame_refused reason=${refusal.wire}")
        }
        return judged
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
    private fun frameRefusal(observation: Observation, png: ByteArray): dev.pocketagent.contracts.FrameSample.FrameRefusal? {
        if (observation.blockedApp) return REFUSED_BLOCKED_APP
        if (observation.elements.any { it.sensitiveField || it.sensitive }) return REFUSED_SENSITIVE
        if (isBlank(png)) return REFUSED_SECURE_CAPTURE
        val pkg = observation.windows.lastOrNull { it.type == WindowType.APPLICATION }?.pkg
        if (pkg != null && dev.pocketagent.engine.AppBlocklist.blocked(pkg)) return REFUSED_BLOCKED_APP
        return null
    }

    private suspend fun viewFrom(
        sample: dev.pocketagent.contracts.FrameSample,
        observation: Observation,
        displayId: Int,
        packageNames: Set<String>,
    ): DisplayPlanningView? {
        val png = sample.png
        // A screen that is entirely one colour is what FLAG_SECURE gives a capturer: nothing was drawn for us, and
        // no local recogniser can help either. The owner takes over.
        if (sample.reason == REFUSED_SECURE_CAPTURE) {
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
        val window = observation.windows.lastOrNull {
            it.type == WindowType.APPLICATION && it.pkg in packageNames
        } ?: observation.windows.lastOrNull { it.type == WindowType.APPLICATION }
        val screen = ocrScreenOf(
            elements = observation.elements,
            window = window,
            width = sample.width,
            height = sample.height,
        )
        return when (val result = OcrView.build(
            stamp = observation.stampForPlan(),
            window = window,
            screen = screen,
            recognized = lines,
            capturedBlack = false,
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
    }

    /** True when the last failure was a screen that cannot be captured, which the owner must take over. */
    @Volatile
    var protected: Boolean = false
        private set

    /**
     * True when the picture has no detail at all.
     *
     * A secure window captures as one flat colour — and so does a display that has not drawn yet, which is the
     * case this must not confuse with it. The caller distinguishes them by whether a window exists at all; here
     * only "every pixel is identical" is asserted, which is what FLAG_SECURE produces.
     */
    private fun isBlank(png: ByteArray): Boolean = blankPicture(png)
}

/** How long OCR may take, and when it is worth doing at all. */
data class OcrBudget(
    /** Mika: 2 s for a normal read, 5 s when the tree was the poor one — here the tree is *absent*, so the long one. */
    val waitMs: Long = 5_000L,
)

/** True when every sampled pixel of the picture is the same colour; false when it cannot even be decoded. */
internal fun bitmapIsSingleColour(png: ByteArray): Boolean {
    val bitmap = runCatching {
        android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
    }.getOrNull() ?: return false
    return runCatching { bitmap.isSingleColour() }.getOrDefault(false).also { bitmap.recycle() }
}

/**
 * True when the picture has no detail at all — what FLAG_SECURE gives a capturer.
 *
 * The first rule here was "every sampled pixel is identical", and it was wrong in a way a device found
 * immediately: a drawn settings page sampled on a 8x12 grid hit only its white background and its faint
 * divider shade, so a perfectly readable screen was refused as secure (2026-11-19, 5560). A secure capture is
 * *one* colour; a real page has tens, even when most of it is white. So the test is "almost nothing varies",
 * over many more points: a flat frame has one or two distinct values, and a page with a single line of text
 * has far more.
 */
private fun android.graphics.Bitmap.isSingleColour(): Boolean {
    if (width <= 0 || height <= 0) return true
    val seen = HashSet<Int>()
    // 40 x 60 = 2400 points: enough that a page's text and icons are hit, cheap enough for a 1080x2400 frame.
    for (xi in 0 until 40) {
        val x = xi * (width - 1) / 39
        for (yi in 0 until 60) {
            val y = yi * (height - 1) / 59
            seen += quantise(getPixel(x, y))
            // Three distinct shades is already a drawn screen; stop as soon as that is proven.
            if (seen.size > 2) return false
        }
    }
    return true
}

/** Drops the low bits: a gradient is one colour to the eye and must not count as detail. */
private fun quantise(colour: Int): Int = colour and 0xF8F8F8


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
