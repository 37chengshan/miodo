/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/uistate/ActionEffect.kt (InterfaceDiff, EffectKind)
 *             core/src/main/kotlin/com/wangzan101/mika/core/uistate/EffectTuning.kt
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: package moved; Mika's `UiElement` replaced by the facts this needs (role, label, bounds,
 * whether it takes focus, whether it had focus), so the diff is testable without their accessibility model.
 * Frame comparison, web places and the "on the user's screen" case are not ported — this app drives one display
 * and has no frames.
 */
package dev.pocketagent.engine

/**
 * What an action actually did to the screen, judged by comparing the tree before and after.
 *
 * The problem this exists for: an action is fire-and-forget. A tap is delivered, the engine reports success, and
 * the next turn is planned against a screen that may not have moved at all — because the tap missed, because a
 * dialog swallowed it, or because the app ignored it. Telling the model "no effect" is what makes it try
 * something else instead of repeating itself.
 *
 * Pure: the caller reads both trees, this decides.
 */
object ActionEffect {

    /** How an action landed. The names are Mika's, and they are what the model sees. */
    enum class Kind(val wire: String) {
        /** The screen changed enough to match the action. */
        Done("done"),

        /** A small change, or the page may still be loading: look again before concluding anything. */
        SmallChange("small_change"),

        /** Nothing changed: the model must do something different rather than repeat itself. */
        NoEffect("no_effect"),

        /** The screen became a different place (another app, or a different screen of the same one). */
        PlaceChanged("place_changed"),
    }

    /** What the diff needs from one element. */
    data class Node(
        val role: String,
        val label: String,
        val resourceId: String? = null,
        val bounds: Bounds? = null,
        /** The field holds this text (for an editable). */
        val text: String? = null,
        val editable: Boolean = false,
        val focused: Boolean = false,
    )

    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    /**
     * The structural difference between two screens.
     *
     * Elements are aligned by content (role + label + resource id), never by index: two reads of the same screen
     * number their nodes independently, so an index comparison would report every element as changed.
     */
    data class Diff(
        val added: Int,
        val removed: Int,
        val moved: Int,
        val edited: Int,
        val toggled: Int,
        val focusMoved: Boolean,
        val total: Int,
    ) {
        val changes: Int get() = added + removed + moved + edited + toggled
        val none: Boolean get() = changes == 0 && !focusMoved

        /**
         * Enough change to call it a real move.
         *
         * Both a floor and a share: three changed elements on a five-element screen is a page change, while three
         * on a two-hundred-element list is a row updating. Upstream's numbers.
         */
        val major: Boolean
            get() = changes >= maxOf(MAJOR_MIN, kotlin.math.ceil(total * MAJOR_SHARE).toInt())
    }

    fun between(before: List<Node>, after: List<Node>): Diff {
        // Pair off identical first, then same-but-toggled, then moved, then the same field re-edited. Each pass
        // removes what it matched, so a row that only moved is not counted as removed-and-added.
        val leftA = before.toMutableList()
        val leftB = after.toMutableList()
        pairOff(leftA, leftB) { x, y -> key(x) == key(y) && x.bounds == y.bounds && x.text == y.text }
        val toggled = pairOff(leftA, leftB) { x, y -> key(x) == key(y) && x.bounds == y.bounds }
        val moved = pairOff(leftA, leftB) { x, y -> key(x) == key(y) }
        val edited = pairOff(leftA, leftB) { x, y ->
            x.editable && y.editable && x.role == y.role && x.resourceId == y.resourceId && near(x, y)
        }
        val focusA = before.firstOrNull { it.focused }?.let(::place)
        val focusB = after.firstOrNull { it.focused }?.let(::place)
        return Diff(
            added = leftB.size,
            removed = leftA.size,
            moved = moved,
            edited = edited,
            toggled = toggled,
            focusMoved = focusA != focusB,
            total = maxOf(before.size, after.size),
        )
    }

    /**
     * The verdict for one action.
     *
     * [loading] is the caller's observation that the page has not settled; it turns a "nothing changed" into
     * [Kind.SmallChange], because a spinner that has not drawn its content yet is not the same as a tap that did
     * nothing. [placeChanged] is a stronger fact than any tree difference, so it wins over everything.
     */
    fun judge(
        before: List<Node>?,
        after: List<Node>?,
        placeChanged: Boolean = false,
        loading: Boolean = false,
    ): Kind {
        if (placeChanged) return Kind.PlaceChanged
        // A read that failed is never "no effect": that would tell the model to retry an action that may well
        // have worked. Uncomparable is the same answer as "something changed, look again".
        val before = before ?: return Kind.SmallChange
        val after = after ?: return Kind.SmallChange
        val diff = between(before, after)
        return when {
            diff.major -> Kind.Done
            // Any change at all is "look again rather than repeat". `loading` only decides the *nothing changed*
            // case below, which is why it is not consulted here — an earlier version had two identical branches
            // testing it, which is a condition that cannot change the answer.
            !diff.none -> Kind.SmallChange
            // Nothing moved: no effect, unless the page is still working, in which case it is too early to say.
            else -> if (loading) Kind.SmallChange else Kind.NoEffect
        }
    }

    private fun pairOff(a: MutableList<Node>, b: MutableList<Node>, match: (Node, Node) -> Boolean): Int {
        var n = 0
        val it = a.iterator()
        while (it.hasNext()) {
            val x = it.next()
            val j = b.indexOfFirst { y -> match(x, y) }
            if (j >= 0) {
                b.removeAt(j)
                it.remove()
                n++
            }
        }
        return n
    }

    private fun key(e: Node) = listOf(e.role, e.label, e.resourceId.orEmpty())

    private fun place(e: Node) = listOf(e.role, e.resourceId.orEmpty(), e.bounds?.toString().orEmpty())

    private fun near(x: Node, y: Node): Boolean {
        val a = x.bounds ?: return x.resourceId != null
        val b = y.bounds ?: return false
        return kotlin.math.abs(a.centerX - b.centerX) <= NEAR && kotlin.math.abs(a.centerY - b.centerY) <= NEAR
    }

    /** Upstream's thresholds, kept together so they are not scattered through the logic. */
    const val MAJOR_MIN = 3
    const val MAJOR_SHARE = 0.10

    /** The same field, before and after editing. */
    const val NEAR = 50

    /**
     * How the effect is described to the model, so the next turn knows what happened.
     *
     * Taken from Mika's `prompts/feedback/tools.md`, which is why the wording is terse and imperative rather than
     * explanatory: it is read between two actions, not after the task.
     */
    fun feedback(kind: Kind, target: String? = null): String = when (kind) {
        Kind.Done -> "effect.done: the screen changed the way this action was meant to"
        Kind.SmallChange -> "effect.small_change: something changed; look again before deciding whether it worked"
        Kind.NoEffect -> "effect.no_effect: nothing changed — do something different, do not repeat this action"
        Kind.PlaceChanged -> "effect.place_changed: the screen is now a different place" +
            (target?.let { " ($it)" } ?: "")
    }
}
