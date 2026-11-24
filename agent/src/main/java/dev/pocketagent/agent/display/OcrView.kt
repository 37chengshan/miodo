/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Sources: core/src/main/kotlin/com/wangzan101/mika/core/uistate/{TreeQuality,VisibleText,ScreenMap}.kt and
 *            core/src/main/resources/prompts/tools/phone_observe.md
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.display
 *  - Mika's observation result is a JSON tool payload; ours is a [DisplayPlanningView], because that is what our
 *    loop and our gate already speak. The *content* follows Mika: the lines, their points, and a quality hint.
 *  - coordinates stay in pixels (see ocr/ScreenMap.kt)
 */
package dev.pocketagent.agent.display

import dev.pocketagent.agent.display.ocr.OcrNode
import dev.pocketagent.agent.display.ocr.OcrScreen
import dev.pocketagent.agent.display.ocr.ScreenMap
import dev.pocketagent.agent.display.ocr.TreeAdequacy
import dev.pocketagent.agent.display.ocr.TreeCheck
import dev.pocketagent.agent.display.ocr.TreeQuality
import dev.pocketagent.agent.display.ocr.VisibleText
import dev.pocketagent.agent.display.ocr.VisibleTextLine

/** One line of text read off the picture, with the point a tap on it should land on. */
data class OcrLineView(val text: String, val x: Int, val y: Int)

/**
 * The screen as its *picture* describes it, for when the accessibility tree does not.
 *
 * This exists because a page can be plainly on screen and have no readable tree at all: Android 14 marks some
 * pages `accessibilityDataSensitive`, and their windows hand out no root to a service that is not declared an
 * accessibility tool. Declaring that flag would make the app a screen reader for every app on the phone, which the
 * owner did not ask for, so the picture is used instead — Mika's route, and the one the owner chose.
 *
 * What the model gets is deliberately humble: the recognised words and where they are. It is *not* told that a
 * word is a button, because OCR cannot know that. Tapping one is a coordinate tap, which our gate already
 * supports and which cannot claim to be a semantic click.
 */
object OcrView {

    /**
     * Build a planning view from recognised text, or null when the picture says nothing either.
     *
     * [restingNodes] are the tree's nodes when it had any (a partial tree still tells the model which controls
     * exist); they are only used to decide quality and to hang text on controls, never to promise a tap target.
     */
    fun build(
        stamp: dev.pocketagent.contracts.ObservationStamp,
        window: dev.pocketagent.contracts.Window?,
        screen: OcrScreen,
        recognized: List<dev.pocketagent.m0c.display.OcrLine>,
        capturedBlack: Boolean = false,
        /**
         * Where the picture's pixels sit on the screen, when it is a crop of one window (VD-1124 E1).
         *
         * A recognised point is a pixel in the *picture*; a tap is a pixel on the *screen*. A whole-screen capture
         * needs nothing; a window screenshot is cropped *and can be scaled*, so the translation is the shared
         * [dev.pocketagent.agent.vision.FrameGeometry.toScreen] — the same rule the vision path uses, so the two
         * routes cannot disagree about the same dialog (VD-1124 J2). Null keeps the old whole-screen behaviour for
         * every replay and test that has no window crop.
         */
        geometry: dev.pocketagent.agent.vision.FrameGeometry? = null,
        /** The window's top-left, for callers that have no geometry (a whole-screen capture: 0,0). */
        originX: Int = 0,
        originY: Int = 0,
    ): OcrResult {
        // A screen that cannot be captured has nothing to read either: that is the protected case, and it is the
        // owner's to take over rather than something to keep retrying.
        if (capturedBlack) return OcrResult.Protected

        // The picture's lines are moved onto the screen *before* any rule looks at them. The nodes they are compared with
        // (a password field, a label the tree already has) are in screen pixels; compared in picture pixels, a dialog's
        // text misses the secret field it sits on and goes to the model.
        val placed = recognized.mapNotNull { line ->
            val bounds = when {
                line.bounds.size != 4 -> null
                geometry != null -> geometry.boundsOnScreen(line.bounds)
                else -> listOf(
                    line.bounds[0] + originX, line.bounds[1] + originY,
                    line.bounds[2] + originX, line.bounds[3] + originY,
                )
            }
            bounds?.let { VisibleTextLine(line.text, it, line.confidence) }
        }
        val legible = VisibleText.legible(placed)
        // `missing` is also what orders the lines: top to bottom, then left to right. Reading order matters
        // because the model picks a line by index, and an unordered list reads as a bag of words.
        val kept = VisibleText.missing(screen, legible)
        val treeCheck = TreeAdequacy.withText(TreeAdequacy.ofTree(screen), kept)
        if (kept.isEmpty()) {
            // No words and no tree: there is genuinely nothing to show the model.
            return OcrResult.Empty(treeCheck)
        }
        val lines = kept.map { OcrLineView(it.text, it.centerX, it.centerY) }
        val links = ScreenMap.links(screen, kept)
        return OcrResult.Readable(
            DisplayPlanningView.fromText(
                stamp = stamp,
                packageName = window?.pkg ?: "",
                windowId = window?.windowId ?: 0,
                windowType = window?.type ?: dev.pocketagent.contracts.WindowType.APPLICATION,
                displayId = stamp.displayId,
                lines = lines,
                quality = treeCheck,
            ),
            lines,
            treeCheck,
        )
    }

    /** What the picture gave us. */
    sealed interface OcrResult {
        /** The model has a view: the words, their points, and how much to trust the tree. */
        data class Readable(
            val view: DisplayPlanningView,
            val lines: List<OcrLineView>,
            val quality: TreeCheck,
        ) : OcrResult

        /** The screen could not be captured (a secure page): the owner takes over. */
        data object Protected : OcrResult

        /** The picture had nothing readable in it either. */
        data class Empty(val quality: TreeCheck) : OcrResult
    }
}

/** Turn our contract elements back into the shape the ported rules expect. Bounds are already pixels. */
fun ocrScreenOf(
    elements: List<dev.pocketagent.contracts.Element>,
    window: dev.pocketagent.contracts.Window?,
    width: Int,
    height: Int,
    protectedScreen: Boolean = false,
): OcrScreen {
    val nodes = elements.map { element ->
        OcrNode(
            bounds = listOf(
                element.bounds.left, element.bounds.top, element.bounds.right, element.bounds.bottom,
            ),
            text = element.label,
            secret = element.sensitiveField || element.sensitive,
            clickable = element.actionable,
            editable = element.role == dev.pocketagent.contracts.ElementRole.EDIT_TEXT,
            checkable = element.role == dev.pocketagent.contracts.ElementRole.CHECKBOX,
            enabled = true,
            depth = 0,
        )
    }
    return OcrScreen(
        nodes = nodes,
        width = width,
        height = height,
        hasWindow = window != null,
        protectedScreen = protectedScreen,
    )
}

/** A tree that is poor enough that the picture should be read even though a view was built. */
fun TreeCheck.wantsPicture(): Boolean =
    quality == TreeQuality.Partial || quality == TreeQuality.Unusable
