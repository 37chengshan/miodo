package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.UiTreeNode
import com.wangzan101.mika.core.uistate.UiWindowTree
import com.wangzan101.mika.core.uistate.normalize
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType

/**
 * Builds Mika's [UiWindowTree] hierarchy from our host [Observation] so `phone_extract` (text/list/form),
 * `phone_dialog`, `phone_query`, and `phone_find` can inspect structured window/container/row relationships.
 *
 * Kept separate from `GateScreenPort.toElement` (owned by CAP-2): this builder reconstructs parent-child nesting
 * from the flat collected [Observation.elements] using bounding-box containment within each window (preserving
 * observation pre-order so scrollable containers wrap their rows and clickable rows wrap their text children).
 */
internal object ObservationWindowTree {

    fun build(
        obs: Observation,
        aliasOf: (Element) -> String?,
        frameWidth: Int,
        frameHeight: Int,
    ): List<UiWindowTree> {
        if (obs.blockedApp || obs.windows.isEmpty()) return emptyList()
        val foreground = obs.windows.lastOrNull { it.type == WindowType.APPLICATION } ?: obs.windows.lastOrNull()
        val byWindow = obs.elements.filter { it.visible }.groupBy { it.windowId }
        return obs.windows.mapIndexed { layer, window ->
            val elements = byWindow[window.windowId].orEmpty()
            val isTop = window === foreground || layer == obs.windows.lastIndex
            UiWindowTree(
                id = window.windowId,
                type = windowType(window.type),
                layer = layer,
                title = window.activity?.substringAfterLast('/'),
                packageName = window.pkg,
                active = isTop,
                focused = isTop,
                nodes = nest(elements, aliasOf, frameWidth, frameHeight),
            )
        }
    }

    /**
     * Reconstructs a parent-child tree from flat elements within one window using tightest enclosing bounds.
     *
     * `ElementCollect` walks pre-order (containers before children). For each element `i`, its parent is the
     * smallest earlier element `j < i` whose bounds enclose `i`'s bounds (strictly larger area, or equal area
     * when `j` is scrollable/clickable and `i` is not). Roots are elements with no enclosing parent.
     */
    private fun nest(
        elements: List<Element>,
        aliasOf: (Element) -> String?,
        frameWidth: Int,
        frameHeight: Int,
    ): List<UiTreeNode> {
        if (elements.isEmpty()) return emptyList()
        val areas = LongArray(elements.size) { i -> area(elements[i].bounds) }
        val childrenOf = Array(elements.size) { mutableListOf<Int>() }
        val roots = mutableListOf<Int>()

        for (i in elements.indices) {
            val child = elements[i]
            val childArea = areas[i]
            var bestParent = -1
            var bestArea = Long.MAX_VALUE
            for (j in 0 until i) {
                val parent = elements[j]
                if (!contains(parent.bounds, child.bounds)) continue
                val parentArea = areas[j]
                val strictlyLarger = parentArea > childArea
                val sameAreaContainer = parentArea == childArea &&
                    ((parent.scrollable && !child.scrollable) || (parent.actionable && !child.actionable))
                if (!strictlyLarger && !sameAreaContainer) continue
                if (parentArea < bestArea || (parentArea == bestArea && parent.scrollable)) {
                    bestParent = j
                    bestArea = parentArea
                }
            }
            if (bestParent >= 0) {
                childrenOf[bestParent] += i
            } else {
                roots += i
            }
        }

        fun toTreeNode(index: Int): UiTreeNode {
            val e = elements[index]
            val secret = e.sensitiveField || e.sensitive
            val editable = e.role == ElementRole.EDIT_TEXT
            val text = when {
                secret -> null
                editable -> e.value?.takeIf { it.isNotEmpty() } ?: e.label?.takeIf { it != e.hint }
                else -> e.label?.takeIf { it.isNotEmpty() } ?: e.value?.takeIf { it.isNotEmpty() }
            }
            return UiTreeNode(
                role = roleName(e.role),
                bounds = listOf(
                    normalize(e.bounds.left, frameWidth),
                    normalize(e.bounds.top, frameHeight),
                    normalize(e.bounds.right, frameWidth),
                    normalize(e.bounds.bottom, frameHeight),
                ),
                ref = aliasOf(e),
                text = text,
                description = null,
                hintText = if (secret) null else e.hint?.takeIf { it.isNotEmpty() },
                resourceId = e.ref.takeUnless { it.startsWith("path:") },
                clickable = e.actionable,
                editable = editable,
                scrollable = e.scrollable,
                checkable = e.checkable,
                checked = e.checked == true,
                selected = e.selected,
                enabled = e.enabled,
                focused = e.focused,
                secret = secret,
                children = childrenOf[index].map(::toTreeNode),
            )
        }

        return roots.map(::toTreeNode)
    }

    private fun windowType(type: WindowType): String = when (type) {
        WindowType.APPLICATION -> "application"
        WindowType.INPUT_METHOD -> "input_method"
        WindowType.SYSTEM -> "system"
        WindowType.ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
    }

    private fun roleName(role: ElementRole): String = when (role) {
        ElementRole.TEXT -> "text"
        ElementRole.EDIT_TEXT -> "edittext"
        ElementRole.BUTTON -> "button"
        ElementRole.IMAGE -> "image"
        ElementRole.LIST_ITEM -> "listitem"
        ElementRole.CHECKBOX -> "checkbox"
        ElementRole.OTHER -> "other"
    }

    private fun area(b: Bounds): Long = (b.right - b.left).toLong() * (b.bottom - b.top).toLong()

    private fun contains(outer: Bounds, inner: Bounds): Boolean =
        inner.left >= outer.left && inner.right <= outer.right &&
            inner.top >= outer.top && inner.bottom <= outer.bottom
}
