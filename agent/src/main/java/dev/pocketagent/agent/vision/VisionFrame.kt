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

    /**
     * The picture is of one window, and it is not the window this observation names.
     *
     * A window screenshot is cropped to its window; read against another window's tree, its points describe a control
     * that was never photographed (VD-1124 J6).
     */
    WINDOW_MISMATCH,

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
 * Where a picture's pixels sit, and what area of the screen its pixels cover.
 *
 * [width]/[height] are the *picture's* pixels; [sourceWidth]/[sourceHeight] are the size of the thing it is a picture
 * of — the window for a window screenshot, the display for a whole-display still. A picture can be scaled relative to
 * that (a platform density, a provider's re-encode), so a point is scaled by `source/picture` and then moved by
 * [originX]/[originY] (VD-1124 J1). Scaling by the *display* would be wrong for a cropped window: a 960x700 dialog
 * on a 1080x2400 screen scales x by 1.125 but y by 3.43, and the tap lands outside the dialog.
 */
data class FrameGeometry(
    val width: Int,
    val height: Int,
    val sourceWidth: Int = width,
    val sourceHeight: Int = height,
    val originX: Int = 0,
    val originY: Int = 0,
    /** The display's size, when known: part of a window can lie off the screen, and no tap may go there. */
    val displayWidth: Int = Int.MAX_VALUE,
    val displayHeight: Int = Int.MAX_VALUE,
) {
    /** True when a picture point can be turned into a screen point at all. */
    val canMapToScreen: Boolean
        get() = width > 0 && height > 0 && sourceWidth > 0 && sourceHeight > 0

    /** Whether [x],[y] lies inside the picture's own pixels. */
    fun isInsidePicture(x: Int, y: Int): Boolean = x in 0 until width && y in 0 until height

    /** Whether [x],[y] lies inside the window/display the picture covers. */
    fun isInsideSource(x: Int, y: Int): Boolean =
        x >= originX && x < originX + sourceWidth && y >= originY && y < originY + sourceHeight

    /**
     * A point inside the picture, in screen pixels.
     *
     * Null when the picture cannot be mapped, when the point is not inside the picture, or when the result would not
     * be inside the window it came from — each is a fact the caller must refuse rather than a value to clamp.
     */
    fun toScreen(x: Int, y: Int): Pair<Int, Int>? {
        if (!canMapToScreen) return null
        if (!isInsidePicture(x, y)) return null
        val sx = originX + x * sourceWidth / width
        val sy = originY + y * sourceHeight / height
        if (!isInsideSource(sx, sy)) return null
        if (sx !in 0 until displayWidth || sy !in 0 until displayHeight) return null
        return sx to sy
    }

    /** A box inside the picture, in screen pixels; null when its centre cannot be placed ([toScreen]). */
    fun boundsOnScreen(box: List<Int>): List<Int>? {
        toScreen((box[0] + box[2]) / 2, (box[1] + box[3]) / 2) ?: return null
        return listOf(
            originX + box[0] * sourceWidth / width, originY + box[1] * sourceHeight / height,
            originX + box[2] * sourceWidth / width, originY + box[3] * sourceHeight / height,
        )
    }
}

/**
 * The one rule that turns a point inside a picture into a point on the screen.
 *
 * VD-1124 J2: the OCR path and the vision path used to do this differently — OCR added the origin only, vision scaled
 * by the display — so the same dialog gave two different taps depending on which route read it. Both now go through
 * [FrameGeometry.toScreen]: scale by `source/picture`, then move by the origin, and refuse anything that does not land
 * inside the picture and inside the window.
 */
object FrameMapping {

    /**
     * The geometry of [frame] as seen on a [displayWidth] x [displayHeight] display.
     *
     * A whole-display still (`windowId == 0`, or a window the platform described without bounds) has the display as
     * its source and origin (0,0). A window picture carries its window's bounds, and its source is that window — the
     * picture may be scaled relative to it, which is exactly what the old display-scaling formula got wrong.
     */
    fun geometryOf(
        pictureWidth: Int,
        pictureHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        originX: Int = 0,
        originY: Int = 0,
        windowWidth: Int = 0,
        windowHeight: Int = 0,
    ): FrameGeometry {
        val sourceW = windowWidth.takeIf { it > 0 } ?: displayWidth
        val sourceH = windowHeight.takeIf { it > 0 } ?: displayHeight
        return FrameGeometry(
            width = pictureWidth,
            height = pictureHeight,
            sourceWidth = sourceW,
            sourceHeight = sourceH,
            originX = originX,
            originY = originY,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
        )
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
 * Whether this picture may be used as *this* observation on *this* display.
 *
 * The loop asks this before it builds a vision-only view, and it is deliberately the same comparison the upload gate
 * makes in `VisionFallback.locate`: one rule, two call sites. It exists because the seam that produces the frame is
 * supplied by the host (`DisplayRun.visionBound`), and a host that answered with a frame of another display or an
 * older moment would otherwise hand the model a screen it is not looking at — the measured failure mode is a picture
 * of the owner's phone while the task runs on a virtual display.
 *
 * [expectedLease] null means the run is on a display with no lease (the owner's own screen); a frame that names a
 * lease then cannot be this run's picture either.
 */
fun BoundFrame?.bindsTo(
    observation: dev.pocketagent.contracts.Observation,
    displayId: Int,
    expectedLease: String?,
): Boolean {
    val frame = this ?: return false
    if (!frame.shareable) return false
    // The stamp carries the display, so this one comparison refuses another screen's picture as well as an older
    // moment of this one.
    if (frame.stamp != observation.stampForVision()) return false
    if (frame.stamp.displayId != displayId) return false
    if ((frame.leaseId.ifEmpty { null }) != (expectedLease?.ifEmpty { null })) return false
    val window = observation.windows.lastOrNull { it.type == dev.pocketagent.contracts.WindowType.APPLICATION }
        ?: return false
    return frame.windowId == window.windowId.toString()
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
