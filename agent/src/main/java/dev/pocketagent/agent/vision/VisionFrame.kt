package dev.pocketagent.agent.vision

import dev.pocketagent.contracts.FrameSample
import dev.pocketagent.contracts.ObservationStamp

/**
 * M06a: a picture that is bound to the screen it was taken from.
 *
 * A PNG on its own is not evidence of anything: the same bytes may belong to a page the run has already left, to
 * another display, or to a screen whose tree was read before the picture existed. Every field here is a way to
 * prove that this picture and this view are the same moment:
 *
 *  - [stamp] is the observation's identity (task, epoch, display, generation and content), so a reused observation
 *    and a fresh one are distinguishable without comparing pixels;
 *  - [leaseId] and [windowId] name the display and the application window the capture came from, so a cross-task
 *    picture or a different front window is refused rather than uploaded;
 *  - [capturedAtMs] is when the capture happened, not when it was judged; the upload rule has a short age limit;
 *  - [geometry] is the display's pixel size, so a rotated or resized screen cannot be pointed at with old pixels.
 *
 * The verdict is typed ([FrameRefusalKind]) rather than a nullable frame: "capture failed" and "this page may not
 * be uploaded" have different next steps, and a null that means both is how a refused picture gets treated as a
 * missing one (or, worse, a previous one is reused to fill the gap).
 */
enum class FrameRefusalKind {
    /** The capture returned nothing. No picture exists; never fall back to an older one. */
    NO_CAPTURE,

    /** No application window was on the display, so the picture's owner is unknown. */
    NO_APPLICATION_WINDOW,

    /** The application on screen is on the owner's blocklist. */
    BLOCKED_APP,

    /** The screen holds a sensitive field (password, payment, credentials). */
    SENSITIVE_FIELD,

    /** A FLAG_SECURE capture: one flat colour, nothing was drawn for the capturer. */
    SECURE_CAPTURE,

    /** The application window changed between the picture and the view. */
    UNKNOWN_WINDOW,

    /** The picture is older than the upload age limit. */
    STALE,

    /** The picture's observation and the view's observation are different moments. */
    STAMP_MISMATCH,

    /** The display's pixel size changed (rotation, resize, a different display). */
    GEOMETRY_MISMATCH,

    /** The display lease is gone, replaced or not the one the run holds. */
    LEASE_MISMATCH,

    /** The owner turned visual fallback off. */
    DISABLED,

    /** The tree already describes the screen; a picture would be spent for nothing. */
    TREE_SUFFICIENT,

    /** OCR already found the thing that was asked for. */
    OCR_SUFFICIENT,

    /** No provider declared capable of reading a picture, or no usable key. */
    NO_PROVIDER,

    /** This step or this run has used its vision calls. */
    BUDGET_EXHAUSTED,

    /** The run was stopped or cancelled before the next call. */
    CANCELLED,
}

/**
 * Where a picture's pixels sit, and how big its own picture is.
 *
 * [width]/[height] are the *picture's* pixels; [originX]/[originY] are where its top-left sits on the display; and
 * [displayWidth]/[displayHeight] are the display's. A whole-display capture has origin (0,0) and picture == display,
 * so a point needs no change. A window screenshot is cropped (a dialog in the middle) and sometimes scaled, and a
 * provider may answer in its own pixel space — either way a located point is in the picture, and a tap is on the
 * screen (VD-1124 H2: without this a dialog's tap landed above-left of where the model pointed).
 */
data class FrameGeometry(
    val width: Int,
    val height: Int,
    val displayWidth: Int = width,
    val displayHeight: Int = height,
    val originX: Int = 0,
    val originY: Int = 0,
) {
    /** True when a picture point can be turned into a screen point at all. */
    val canMapToScreen: Boolean
        get() = width > 0 && height > 0 && displayWidth > 0 && displayHeight > 0

    /** A point inside the picture, in screen pixels, or null when the picture cannot be mapped. */
    fun toScreen(x: Int, y: Int): Pair<Int, Int>? {
        if (!canMapToScreen) return null
        val sx = originX + x * displayWidth / width
        val sy = originY + y * displayHeight / height
        // A point outside the picture is not a location on this screen; refusing it is honest, clamping would tap
        // something the model did not name.
        if (sx !in 0 until displayWidth || sy !in 0 until displayHeight) return null
        return sx to sy
    }
}

/**
 * A captured picture with the proof that it belongs to [stamp] and [windowId].
 *
 * [refusal] is non-null when the picture may be read locally but must not leave the phone (a sensitive page, a
 * blocked app, a secure capture, or no application window to attribute it to). In that case [sample] still carries
 * the bytes — the local OCR may use them — but `shareable` is false and every upload path refuses.
 */
data class BoundFrame(
    val sample: FrameSample,
    val stamp: ObservationStamp,
    val leaseId: String,
    val windowId: String?,
    val capturedAtMs: Long,
    val geometry: FrameGeometry,
    val refusal: FrameRefusalKind? = null,
) {
    /** True only when every gate agrees this picture may be attached to a model call. */
    val shareable: Boolean get() = sample.shareable && refusal == null
}

/** The capture's answer: a bound picture, or the typed reason there is none. */
sealed interface FrameOutcome {
    data class Proven(val frame: BoundFrame) : FrameOutcome

    data class Refused(val kind: FrameRefusalKind) : FrameOutcome
}

/**
 * How much of the screen the cheap channels described.
 *
 * This is its own type because the W1e prototype derived "the tree is adequate" from `textLines.isEmpty()`, which
 * conflated "no tree and no OCR" (the case a picture exists for) with "the tree described the page" (the case a
 * picture must not be spent on). The caller now states both facts; the gate only decides.
 */
data class ScreenEvidence(
    /** True when the accessibility tree described the page fully. */
    val treeComplete: Boolean,
    /** How many actionable nodes the tree offered (0 for a refused/empty tree). */
    val treeNodes: Int,
    /** How many lines OCR read from the picture (0 when OCR was not run or read nothing). */
    val ocrLines: Int,
    /** True when OCR already contains the text the caller wants located. */
    val wantedFoundByOcr: Boolean,
)
