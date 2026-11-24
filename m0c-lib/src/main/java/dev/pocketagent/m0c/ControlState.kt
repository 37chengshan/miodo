package dev.pocketagent.m0c

/** One accessibility node as [ControlState] reads it; children are read only when asked for. */
internal interface StateNode {
    val checkable: Boolean

    /** The platform's checked value, null for a partial one. False on everything that is not checkable. */
    val checked: Boolean?
    val selected: Boolean
    val description: String?
    val actionable: Boolean
    val credential: Boolean
    fun children(): Sequence<StateNode>
}

/**
 * What a control says about itself: on, off, selected, or its app's own words (b20).
 *
 * `isChecked` answers false for a plain row and for a text, so it means something only on a checkable node; taken at
 * its word it wrote "off" after every line of the screen. A row that can be tapped and says nothing itself speaks for
 * the switch inside it, unless that switch can be tapped on its own, in which case it has its own line.
 */
internal data class ControlState(
    val checkable: Boolean = false,
    val checked: Boolean? = null,
    val selected: Boolean = false,
    val description: String? = null,
) {
    companion object {
        val NONE = ControlState()
        private const val MAX_DEPTH = 6
        private const val MAX_READS = 40
        private const val MAX_WORDS = 40

        fun of(node: StateNode): ControlState {
            if (node.credential) return NONE
            val own = own(node)
            if (own != NONE || !node.actionable) return own
            return inside(node, 0, intArrayOf(MAX_READS)) ?: NONE
        }

        private fun own(node: StateNode): ControlState {
            val checkable = node.checkable
            return ControlState(
                checkable = checkable,
                checked = if (checkable) node.checked else null,
                selected = node.selected,
                // One line, or it could write a line of the screen of its own.
                description = node.description?.replace(Regex("[\\s\\p{Cntrl}]+"), " ")?.trim()?.take(MAX_WORDS)?.takeIf { it.isNotEmpty() },
            )
        }

        private fun inside(node: StateNode, depth: Int, left: IntArray): ControlState? {
            if (depth >= MAX_DEPTH) return null
            for (child in node.children()) {
                if (--left[0] < 0) return null
                if (child.credential || child.actionable) continue
                own(child).takeIf { it != NONE }?.let { return it }
                inside(child, depth + 1, left)?.let { return it }
            }
            return null
        }
    }
}
