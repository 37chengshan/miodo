/*
 * Why the tree could not be acted on, and which fallback that earns — as a value, so it can be tested.
 *
 * The measured failure (loop/evidence/2026-11-27-jd-m6mini, vivo): the model was handed a screen whose only row near
 * the search bar was `- (not actionable) other: 搜索栏`, and it answered "the search bar has no ref, so I can't tap
 * it". Two different facts produce that same useless table, and they have different answers:
 *
 *  1. the tree has *no* actionable node although it has rows — the merchant's view hierarchy is there and nothing in
 *     it is clickable (a WebView, a canvas page, a list that drew its rows as labels);
 *  2. the tree has no rows at all — the window withheld its content (`accessibilityDataSensitive`), which is the case
 *     Mika answers with a picture.
 *
 * Neither is "I cannot read the screen". The order of what to try is therefore a decision worth stating once:
 * tree (with children's words merged) → OCR of this display → vision of this display → hand back with the reason.
 * F2 keeps the *decision* here and the mechanisms in `TextScreenFallback` (OCR) and `VisionFallback` (a picture),
 * which are already typed refusals; this file only says which one is tried and why.
 */
package dev.pocketagent.agent.display

/** Which channel produced the screen the model is reading. */
enum class ScreenSource(val wire: String) {
    /** The accessibility tree described it with at least one ref. */
    TREE("tree"),

    /** The tree had nothing to act on; recognised text of the display did. */
    OCR("ocr"),

    /** Neither had anything; a picture of the display is the only evidence left. */
    VISION("vision"),

    /** Nothing worked, and [ScreenFallbackDecision.reason] says what to tell the owner. */
    NONE("none"),
}

/** What made a view unusable for acting, or null when it can be acted on. */
enum class NoTarget(val wire: String) {
    /** The tree had rows, none of them actionable: nothing to tap, nothing to type into. */
    ROWS_NONE_ACTIONABLE("rows_none_actionable"),

    /** The tree had no rows at all: the window withheld its content. */
    NO_ROWS("no_rows"),
}

/**
 * The degradation's decision for one observation.
 *
 * [step] is what to do next; [reason] is what a log or an owner's card may say, and is one of [NoTarget]'s words when
 * there is one, so the sentence is a value rather than prose assembled at the call site.
 */
internal data class ScreenFallbackDecision(
    val step: ScreenSource,
    val reason: String?,
)

/**
 * The rule, as one function.
 *
 * [treeView] is the tree's view, or null when the tree produced none; [hasActionable] says whether any of its rows
 * carries a ref. The two capability flags say whether the *mechanism* exists in this build (a `TextScreenPlanner` and
 * a wired OCR fallback; a vision provider that is switched on and configured), never whether it will succeed — a
 * mechanism that refuses does so with its own typed reason, and that refusal must not be pre-empted here.
 */
internal object ScreenFallback {

    fun decide(
        treeView: DisplayPlanningView?,
        treeRows: Int,
        hasActionable: Boolean,
        ocrWired: Boolean,
        visionWired: Boolean,
        attempted: ScreenSource = ScreenSource.TREE,
    ): ScreenFallbackDecision = when {
        treeView != null && (hasActionable || treeView.visionOnly || treeView.textLines.isNotEmpty()) ->
            ScreenFallbackDecision(ScreenSource.TREE, null)

        // The tree refused the screen outright. Its own reason (other app in front, blocked page, a gone window)
        // belongs to the caller's refusal handling, not here: a picture cannot make another app ours either.
        treeView == null -> ScreenFallbackDecision(ScreenSource.NONE, NoTarget.NO_ROWS.wire)

        // From here the tree described *something* and nothing in it can be acted on. Same shape as the JD page:
        // `搜索栏` and the merchant rows were all there, and none of them could be tapped.
        attempted == ScreenSource.TREE -> {
            val why = if (treeRows == 0) NoTarget.NO_ROWS.wire else NoTarget.ROWS_NONE_ACTIONABLE.wire
            if (ocrWired) ScreenFallbackDecision(ScreenSource.OCR, why)
            else if (visionWired) ScreenFallbackDecision(ScreenSource.VISION, why)
            else ScreenFallbackDecision(ScreenSource.NONE, why)
        }

        // OCR ran and still left nothing tappable: the picture is the last evidence there is.
        attempted == ScreenSource.OCR ->
            if (visionWired) ScreenFallbackDecision(ScreenSource.VISION, NoTarget.ROWS_NONE_ACTIONABLE.wire)
            else ScreenFallbackDecision(ScreenSource.NONE, NoTarget.ROWS_NONE_ACTIONABLE.wire)

        else -> ScreenFallbackDecision(ScreenSource.NONE, NoTarget.ROWS_NONE_ACTIONABLE.wire)
    }
}
