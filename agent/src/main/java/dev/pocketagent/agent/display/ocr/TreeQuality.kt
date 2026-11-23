/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Source:  core/src/main/kotlin/com/wangzan101/mika/core/uistate/TreeQuality.kt
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Updated to Mika 3f83a39b (2026-11-22): a rich-named tree is not downgraded by a few unnamed controls.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.display.ocr
 *  - the snapshot/元素 types are ours ([OcrScreen], [OcrNode]) and carry **pixel** bounds rather than Mika's
 *    0–999 grid, because that is what our gesture path and our `TapAt` already take; the algorithm itself is
 *    unchanged
 *  - the wire strings and thresholds are the upstream ones, deliberately: the point of the port is Mika's
 *    measured judgement about when an accessibility tree is worth trusting
 */
package dev.pocketagent.agent.display.ocr

/**
 * How much of the screen the accessibility tree actually shows.
 *
 * [Partial]: the tree is missing a piece (most controls unnamed, or a lot of on-screen text is not in it).
 * [Unusable]: almost nothing is readable from the tree.
 * [Protected]: a screen that also cannot be captured, so the picture is no help either.
 */
enum class TreeQuality(val wire: String) {
    Adequate("adequate"),
    Partial("partial"),
    Unusable("unusable"),
    Protected("protected"),
}

/**
 * One verdict. [quality] is null when the tree alone cannot decide and the screen's text has to be read;
 * [reason] is why the tree is poor, and travels with the picture as `imageReason`.
 */
data class TreeCheck(val quality: TreeQuality?, val reason: String? = null) {
    /** The tree is missing things or unusable: the model needs the picture or the on-screen text. */
    val poor: Boolean
        get() = quality == TreeQuality.Partial || quality == TreeQuality.Unusable
}

/**
 * Judge the tree cheaply first, and read the screen's text only when the tree cannot decide.
 *
 * Only a tree that is *plainly* adequate skips OCR: enough named elements, most controls named, and no large
 * unnamed region inside the app's window (a canvas, a map, an image, a web view whose content is unreadable).
 * Everything else reads the text once — a wasted read is cheaper than planning against a tree that is missing
 * the row the owner means.
 */
object TreeAdequacy {
    /** Fewer named elements than this is undecidable: a simple page with a few words looks like a tree that lost a piece. */
    private const val ENOUGH_NAMED = 6

    /** This many named elements is plainly enough text: a few unnamed controls do not make it "missing a piece". */
    private const val RICH_NAMED = 20

    /** ...as long as the unnamed controls stay this few: 30 nameless buttons beside the text still say nothing. */
    private const val RICH_UNNAMED_CONTROLS = 3

    /** A subtree with no text at all covering this much of the screen (0–1) is a blind area. */
    private const val BLIND_AREA = 0.2

    /** A node with this many named elements inside it is a backdrop (background image, container), not a blind area. */
    private const val NAMED_INSIDE = 3

    /** This many lines OCR finds that the tree does not have means the tree is missing a piece. */
    private const val MISSING_LINES = 3

    /** The reason on an adequate verdict the rich-text exemption granted. */
    private const val RICH_EXEMPT = "rich_named"

    fun ofTree(s: OcrScreen): TreeCheck {
        if (s.protectedScreen) return TreeCheck(TreeQuality.Protected)
        if (!s.hasWindow) return TreeCheck(TreeQuality.Adequate)
        if (s.nodes.isEmpty()) return TreeCheck(TreeQuality.Unusable, "empty_elements")
        val named = s.nodes.filter { it.name.isNotBlank() }
        val controls = s.nodes.filter { it.clickable || it.editable }
        // A resource id is a developer's handle, not a name a person would recognise.
        val namedControls = controls.count { it.name.isNotBlank() || !it.placeholder.isNullOrBlank() }
        // A page rich in named text (a product list: titles, prices) is readable by ref even when a few of its
        // controls have no name; downgrading it only paid for an OCR pass the model did not need.
        val unlabeled = controls.isNotEmpty() && (namedControls == 0 || (controls.size >= 4 && namedControls * 3 <= controls.size))
        val richNamed = named.size >= RICH_NAMED && controls.size - namedControls <= RICH_UNNAMED_CONTROLS
        if (unlabeled && !richNamed) {
            return TreeCheck(if (named.isEmpty()) TreeQuality.Unusable else TreeQuality.Partial, "unlabeled_controls")
        }
        if (named.isEmpty()) return TreeCheck(TreeQuality.Unusable, "no_text")
        if (named.size < ENOUGH_NAMED || blindArea(s, named)) return TreeCheck(null)
        // Adequate *because* of the exemption: text OCR finds outside the tree can still overturn it (11-22, OCR).
        return TreeCheck(TreeQuality.Adequate, if (unlabeled) RICH_EXEMPT else null)
    }

    /**
     * Settle a tree that [ofTree] could not judge, using the text OCR found that the tree lacks.
     *
     * A null [missing] (the text could not be read) leaves the verdict undecided rather than guessing adequate.
     */
    fun withText(tree: TreeCheck, missing: List<VisibleTextLine>?): TreeCheck {
        if (tree.reason == RICH_EXEMPT && missing != null && missing.size >= MISSING_LINES) {
            return TreeCheck(TreeQuality.Partial, "text_outside_tree")
        }
        if (tree.quality != null || missing == null) return tree
        return if (missing.size >= MISSING_LINES) {
            TreeCheck(TreeQuality.Partial, "text_outside_tree")
        } else {
            TreeCheck(TreeQuality.Adequate)
        }
    }

    /** Inside the app's window: a subtree with no text that is big enough and not a backdrop under named elements. */
    private fun blindArea(s: OcrScreen, named: List<OcrNode>): Boolean {
        var found = false
        // Returns whether this subtree has any text; one pass, each node visited once.
        fun visit(node: OcrNode): Boolean {
            var text = !node.text.isNullOrBlank() || !node.description.isNullOrBlank() || !node.hintText.isNullOrBlank()
            for (child in node.children) if (visit(child)) text = true
            if (!text && !found && s.areaFraction(node.bounds) >= BLIND_AREA &&
                named.count { s.contains(node.bounds, it.bounds) } < NAMED_INSIDE
            ) {
                found = true
            }
            return text
        }
        s.nodes.forEach { visit(it) }
        return found
    }
}
