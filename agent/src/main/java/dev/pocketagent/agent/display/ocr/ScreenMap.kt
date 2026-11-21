/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Sources: core/src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenMap.kt
 *            core/src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenPort.kt (VisibleTextLine, normalize)
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.display.ocr
 *  - [OcrNode] is a flattened tree we build from our own `Element` list plus the accessibility hierarchy; Mika's
 *    `UiTreeNode` comes from its own reader, which we do not port
 *  - bounds are **pixels**, not Mika's 0–999 grid: our `TapAt` and `dispatchGestureAt` take pixels, so converting
 *    into a grid and back would add a rounding step for nothing. The containment/overlap rules are unchanged
 *  - [ScreenMap] keeps Mika's rule that a line belongs to the *smallest* control containing it, and that two
 *    unrelated controls of similar size covering the same line means "do not guess"
 *  - the JSON emitter is gone; the planning view takes Kotlin objects
 */
package dev.pocketagent.agent.display.ocr

/**
 * One line of recognised text, in pixels: `[left, top, right, bottom]`.
 *
 * A line is evidence about *what is written somewhere*, never about what is clickable — that is why the model is
 * offered its centre as a coordinate, not as an element ref.
 */
data class VisibleTextLine(val text: String, val bounds: List<Int>, val confidence: Float? = null) {
    /** The point a tap on this line should land on. */
    val centerX: Int get() = if (bounds.size == 4) (bounds[0] + bounds[2]) / 2 else 0
    val centerY: Int get() = if (bounds.size == 4) (bounds[1] + bounds[3]) / 2 else 0
}

/** A node of the accessibility tree, in the shape the ported rules need. Bounds are pixels. */
data class OcrNode(
    val bounds: List<Int>,
    val text: String? = null,
    val description: String? = null,
    val hintText: String? = null,
    val placeholder: String? = null,
    val secret: Boolean = false,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val checkable: Boolean = false,
    val enabled: Boolean = true,
    /** Depth from the window root; used to prefer the smaller, deeper control when several contain a line. */
    val depth: Int = 0,
    val children: List<OcrNode> = emptyList(),
) {
    /** What the model reads as this node's label: its text, else its description, else its hint. */
    val name: String get() = text?.takeIf { it.isNotBlank() } ?: description.orEmpty()
}

/** One screen as the ported rules see it. Bounds are pixels. */
data class OcrScreen(
    val nodes: List<OcrNode>,
    val width: Int,
    val height: Int,
    val hasWindow: Boolean,
    /** True when the screen cannot be captured either, so the picture is no help. */
    val protectedScreen: Boolean = false,
) {
    /** Fraction of the screen a node's bounds cover (0–1). */
    fun areaFraction(bounds: List<Int>): Double {
        if (bounds.size != 4 || width <= 0 || height <= 0) return 0.0
        val w = (bounds[2] - bounds[0]).coerceAtLeast(0).toDouble()
        val h = (bounds[3] - bounds[1]).coerceAtLeast(0).toDouble()
        return w * h / (width.toDouble() * height)
    }

    fun area(bounds: List<Int>): Long =
        if (bounds.size != 4) 0 else
            (bounds[2] - bounds[0]).coerceAtLeast(0).toLong() * (bounds[3] - bounds[1]).coerceAtLeast(0)

    /** True when the centre of [inner] is inside [outer]. */
    fun contains(outer: List<Int>, inner: List<Int>): Boolean {
        if (outer.size != 4 || inner.size != 4) return false
        val x = (inner[0] + inner[2]) / 2
        val y = (inner[1] + inner[3]) / 2
        return x in outer[0]..outer[2] && y in outer[1]..outer[3]
    }
}

/** One recognised line hung on the control that contains it. */
data class OcrControlLink(
    /** The control's bounds, so a caller can point at it without holding the node. */
    val controlBounds: List<Int>,
    /** Indexes into the line list this link was built from. */
    val lines: List<Int>,
)

/**
 * The spatial join between OCR and the accessibility tree.
 *
 * The tree and the recognised text stay the evidence; this only records which words sit inside which control.
 * It never invents meaning for an icon, and it stays silent when the owner of a line is ambiguous.
 */
object ScreenMap {

    /**
     * Links each line to the smallest enabled control that contains most of it.
     *
     * Ambiguity is resolved the way Mika resolves it: the smallest area wins, deeper wins ties, and when two
     * unrelated controls of similar size both cover the line, that line is dropped rather than guessed.
     */
    fun links(screen: OcrScreen, lines: List<VisibleTextLine>): List<OcrControlLink> {
        if (screen.nodes.isEmpty() || lines.isEmpty()) return emptyList()
        val positioned = mutableListOf<Triple<List<Int>, OcrNode, Int>>()
        fun visit(node: OcrNode) {
            if (screen.area(node.bounds) > 0) positioned += Triple(node.bounds, node, node.depth)
            node.children.forEach(::visit)
        }
        screen.nodes.forEach(::visit)
        val controls = positioned.filter { (bounds, node, _) ->
            !node.secret && node.enabled && (node.clickable || node.editable || node.checkable) &&
                screen.area(bounds) > 0
        }
        if (controls.isEmpty()) return emptyList()

        val linked = linkedMapOf<List<Int>, MutableList<Int>>()
        lines.forEachIndexed { index, line ->
            val covering = controls.filter { (bounds, _, _) -> containsMost(bounds, line.bounds) }
            if (covering.isEmpty()) return@forEachIndexed
            val best = covering.sortedWith(
                compareBy<Triple<List<Int>, OcrNode, Int>> { screen.area(it.first) }
                    .thenByDescending { it.second.depth },
            ).first()
            val bestArea = screen.area(best.first)
            // Two unrelated controls of similar size both covering the line: do not pick one.
            val ambiguous = covering.drop(1).any { other ->
                screen.area(other.first) <= bestArea * 12 / 10 && !isInside(other.first, best.first) &&
                    !isInside(best.first, other.first)
            }
            if (ambiguous) return@forEachIndexed
            linked.getOrPut(best.first) { mutableListOf() } += index
        }
        return linked.map { (bounds, indexes) -> OcrControlLink(bounds, indexes) }
    }

    /** True when [line] is at least 90% inside [box]. */
    private fun containsMost(box: List<Int>, line: List<Int>): Boolean {
        if (box.size != 4 || line.size != 4) return false
        val boxArea = (box[2] - box[0]).coerceAtLeast(0).toLong() * (box[3] - box[1]).coerceAtLeast(0)
        val lineArea = (line[2] - line[0]).coerceAtLeast(0).toLong() * (line[3] - line[1]).coerceAtLeast(0)
        if (boxArea == 0L || lineArea == 0L) return false
        val width = (minOf(box[2], line[2]) - maxOf(box[0], line[0])).coerceAtLeast(0)
        val height = (minOf(box[3], line[3]) - maxOf(box[1], line[1])).coerceAtLeast(0)
        return width.toLong() * height * 10 >= lineArea * 9
    }

    private fun isInside(outer: List<Int>, inner: List<Int>): Boolean {
        if (outer.size != 4 || inner.size != 4) return false
        return inner[0] >= outer[0] && inner[1] >= outer[1] && inner[2] <= outer[2] && inner[3] <= outer[3]
    }
}
