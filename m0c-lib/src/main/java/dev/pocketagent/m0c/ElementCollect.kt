/*
 * The screen-reading rules, ported from Mika's ScreenReader and Portal's AccessibilityTreeBuilder:
 *
 *   Project:  wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Source:   app/src/main/java/com/wangzan101/mika/cap/phone/a11y/ScreenReader.kt:66-113
 *   Licence:  Apache-2.0 (third_party/mika/LICENSE, NOTICE)
 *
 *   Project:  mobilerun/portal — https://github.com/mobilerun/portal
 *   Commit:   49d92110ed9faeaad4c8f65b681c4a3012b1de25
 *   Source:   app/src/main/java/com/mobilerun/portal/core/AccessibilityTreeBuilder.kt:30,121,164
 *   Licence:  AGPL-3.0
 *
 * Changes from both upstreams:
 *  - the walk is a pure function over [ScreenNode], not over `AccessibilityNodeInfo`: the same rules then run in a
 *    JVM test with a synthesized tree, which is the only way the JD failure can stay fixed;
 *  - a node's *reason* for being kept or dropped is part of the result ([RawNode.outcome]) instead of being
 *    invisible, so an observation can be aligned against the raw tree and the model's prompt;
 *  - the ref is the platform view id when there is one, otherwise the node's path, which is this project's existing
 *    identity — Mika mints `@eN` per read and Portal mints an overlay index, and neither survives a re-read here.
 *
 * The two rules that were measured missing on vivo (2026-11-27, JD home on a virtual display): a visible interactive
 * node is in the table even when it has no name of its own (Mika:79), and it speaks for its children by their text,
 * description *and hint*; a node that is neither named nor interactive is a structural wrapper and takes no slot
 * (Mika's thin container, Portal's "keep the children, drop the parent").
 */
package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole

/** One accessibility node, as the rules below read it. Android types never cross this line. */
internal interface ScreenNode {
    /** Positional path inside the window's root, `0.3.1`. The trace and anonymous refs both use it. */
    val path: String
    val pkg: String
    val viewId: String?
    val className: String?
    /** The role the platform's class name implies. */
    val role: ElementRole
    val text: String?
    val contentDescription: String?
    val hint: String?
    val visible: Boolean
    /** Null when the platform turned the rectangle inside out (a row scrolled past its list's edge). */
    val bounds: Bounds?
    val clickable: Boolean
    val editable: Boolean
    val scrollable: Boolean
    val enabled: Boolean
    val focused: Boolean
    val password: Boolean
    /** The credential classification, made by the caller from hints/ids/input types ([dev.pocketagent.engine.CredentialFields]). */
    val credential: Boolean
    /** checkable/checked/selected/state sentence, read once by the caller. */
    val state: ControlState
    /** A stable chat marker from a signed integration, or null. */
    val chatEvidence: String?
    /** True when the node exposes range/progress slider semantics (`RangeInfo` / `SeekBar` / `Slider`). */
    val rangeControl: Boolean get() = false
    val discreteRange: dev.pocketagent.contracts.DiscreteRange? get() = null
    /** The platform's own count, so a record can say how much of a subtree was not read. */
    val childCount: Int

    /** Read fresh each time; an Android adapter caches it so the aggregation does not re-walk the platform tree. */
    val children: Sequence<ScreenNode>

    /** Where the node sits inside its parent: 0 is the window's root. */
    val depth: Int
}

/** Why a node is in the table. */
internal sealed interface Outcome {
    data class Kept(val ref: String, val because: KeptBecause) : Outcome
    data class Dropped(val reason: DropReason) : Outcome
}

/** The reasons the model needs a row at all, kept apart because the answer to "the row is missing" differs per case. */
internal enum class KeptBecause(val wire: String) {
    /** The node says what it is: text, content description, hint, or a platform view id. */
    NAMED("named"),

    /**
     * The node can be acted on and says nothing itself; its label is what its children say (Mika:112
     * `descendantLabel`, Portal:164's parent preservation).
     *
     * This is the JD search box: a `ViewGroup` with `clickable=true`, no id, no text, and a child holding the
     * suggested query.
     */
    ANONYMOUS_INTERACTIVE("anonymous_interactive"),

    /** A scroll container with no name: kept for `scroll`/`swipe`, never for a tap. */
    SCROLL_CONTAINER("scroll_container"),
}

/** Why a node is *not* in the table. Every one of these was a possible cause of the lost row. */
internal enum class DropReason(val wire: String) {
    /** Not visible to the user. Never turned into an action (Portal's visibility threshold, our `isVisibleToUser`). */
    INVISIBLE("invisible"),

    /** Its window is this app's own UI (chat, capsule, approval) and this read is not the inbox's. Pruned. */
    OWN_PACKAGE("own_package"),

    /** The platform reported a rectangle with its right/bottom before its left/top. */
    BAD_BOUNDS("bad_bounds"),

    /** Smaller than the platform's own minimum (Mika's `MIN_SIZE`): nothing can be tapped there. */
    TOO_SMALL("too_small"),

    /**
     * A structural wrapper: no name of its own, nothing to click or type into, not scrollable.
     *
     * Portal:121 keeps such a node *only* when a child survived, and Portal:164 keeps the child tree. This flat table
     * has no parent rows at all, so the wrapper contributes nothing and its children are already in it.
     */
    STRUCTURAL("structural"),

    /**
     * A view id with no label and nothing to do: an id alone used to put `(not actionable) other: ` in the prompt —
     * 15 of 108 rows on the JD screen — and no action can name it, because a ref is only offered for an actionable
     * element.
     */
    NO_LABEL_NOT_ACTIONABLE("no_label_not_actionable"),

    /**
     * The same row as one already in the table (role, label and box), and the earlier one is at least as useful.
     *
     * Mika's `seen` set (ScreenReader.kt:97) is this rule. Because the walk is post-order, the *child* is seen
     * first; an actionable parent replaces a non-actionable child with an identical row, so the tap target is never
     * the one dropped.
     */
    DUPLICATE("duplicate"),
}

/** One visited node, in post-order, with what became of it. */
internal data class RawNode(
    val path: String,
    val depth: Int,
    val childCount: Int,
    val pkg: String,
    val viewId: String?,
    val role: ElementRole,
    val text: String?,
    val description: String?,
    val hint: String?,
    val visible: Boolean,
    val bounds: Bounds?,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val enabled: Boolean,
    val focused: Boolean,
    val outcome: Outcome,
)

/** The collector's answer: the model's table, and the record of everything that is not in it. */
internal data class CollectResult(
    val elements: List<Element>,
    /**
     * Every visited node with its verdict, in post-order.
     *
     * Empty unless the caller asked for a record ([ElementCollect.collect]'s `record`): a debug build pays for the
     * alignment, and a release build pays nothing for a file it will never write.
     */
    val nodes: List<RawNode>,
    /** How many nodes the walk looked at. */
    val visited: Int,
    /** True when the visit budget ran out with nodes unread: a cut tree must say so, not look complete. */
    val truncated: Boolean,
)

/** The screen-reading rules. Pure: no Android type and no service state. */
internal object ElementCollect {

    /**
     * The visit ceiling.
     *
     * Kept at the value this collector always had: the JD home page is 451 nodes and reads whole, and a list that
     * recycles a thousand rows would otherwise cost a main-thread walk per read.
     */
    const val MAX_VISITS = 600

    /** How deep a child's words are borrowed for an unnamed clickable parent (Mika's `AGGREGATE_MAX` walk). */
    private const val AGGREGATE_DEPTH = 8

    /** Mika: stop borrowing at 60 characters, and say that it was cut. */
    private const val AGGREGATE_MAX = 60

    /** Mika's floor: below this nothing can be tapped, and a 0x0 node used to take a ref a real one needed. */
    private const val MIN_SIZE = 5

    /**
     * Walks [root] and returns the elements the model may see, in **post-order** (a node after its children).
     *
     * Post-order is Portal:121's shape and Mika's tree assembly: a parent that only speaks for its children is read
     * *after* those children, so the model meets the words before the container that borrowed them.
     */
    fun collect(
        root: ScreenNode,
        windowId: Int,
        /** The service's own package: its windows are the owner's UI unless the read is the inbox's. */
        ownPackage: String,
        allowOwnPackage: Boolean = false,
        /** Whether to keep every visited node and its verdict for the observation trace ([RawNode]). */
        record: Boolean = false,
    ): CollectResult {
        val elements = mutableListOf<Element>()
        val nodes = if (record) mutableListOf<RawNode>() else null
        /** Kept rows by (role, label, box), so a repeated row is dropped instead of duplicated. */
        val seen = HashMap<String, Row>()
        var visited = 0
        var truncated = false

        fun note(node: ScreenNode, outcome: Outcome) {
            if (nodes == null) return
            nodes += RawNode(
                path = node.path,
                depth = node.depth,
                childCount = node.childCount,
                pkg = node.pkg,
                viewId = node.viewId,
                role = node.role,
                text = node.text,
                description = node.contentDescription,
                hint = node.hint,
                visible = node.visible,
                bounds = node.bounds,
                clickable = node.clickable,
                editable = node.editable,
                scrollable = node.scrollable,
                enabled = node.enabled,
                focused = node.focused,
                outcome = outcome,
            )
        }

        fun visit(node: ScreenNode) {
            if (visited >= MAX_VISITS) {
                truncated = true
                return
            }
            visited++
            // Pruned before the subtree is walked, exactly as the old loop's `continue` did: an own window's content
            // is never this run's page, so none of its children are either.
            if (node.pkg == ownPackage && !allowOwnPackage) {
                note(node, Outcome.Dropped(DropReason.OWN_PACKAGE))
                return
            }
            // The children come first: a wrapper that fails every rule still lets its subtree through.
            for (child in node.children) visit(child)

            when (val verdict = judge(node, windowId)) {
                is Verdict.Keep -> {
                    val element = verdict.element
                    val key = "${element.pkg}|${element.role}|${element.label}|${element.bounds}"
                    val previous = seen[key]
                    // A repeated row (Mika's `seen` set). Post-order means the child is seen first; an actionable
                    // parent replaces a non-actionable child with the identical row, so the tap target is the row
                    // that survives.
                    if (previous != null && !(element.actionable && !elements[previous.elementAt].actionable)) {
                        note(node, Outcome.Dropped(DropReason.DUPLICATE))
                    } else {
                        if (previous != null) {
                            elements[previous.elementAt] = element
                            if (nodes != null) {
                                val old = nodes[previous.nodeAt]
                                nodes[previous.nodeAt] = old.copy(outcome = Outcome.Dropped(DropReason.DUPLICATE))
                            }
                            seen[key] = previous.copy(nodeAt = nodes?.size ?: 0)
                        } else {
                            seen[key] = Row(elements.size, nodes?.size ?: 0)
                            elements += element
                        }
                        note(node, Outcome.Kept(element.ref, verdict.because))
                    }
                }
                is Verdict.Drop -> note(node, Outcome.Dropped(verdict.reason))
            }
        }
        visit(root)
        return CollectResult(elements, nodes.orEmpty(), visited, truncated)
    }

    /** Where a kept row lives: in the element list, and (when recording) in the node list. */
    private data class Row(val elementAt: Int, val nodeAt: Int)

    private sealed interface Verdict {
        data class Keep(val element: Element, val because: KeptBecause) : Verdict
        data class Drop(val reason: DropReason) : Verdict
    }

    private fun judge(node: ScreenNode, windowId: Int): Verdict {
        if (!node.visible) return Verdict.Drop(DropReason.INVISIBLE)
        val area = node.bounds ?: return Verdict.Drop(DropReason.BAD_BOUNDS)
        val width = area.right - area.left
        val height = area.bottom - area.top
        if (width < MIN_SIZE || height < MIN_SIZE) return Verdict.Drop(DropReason.TOO_SMALL)

        val isEditor = node.role == ElementRole.EDIT_TEXT || node.editable
        val hint = node.hint?.takeIf { it.isNotEmpty() }
        val rawText = node.text?.takeIf { it.isNotEmpty() }
        // A field that is showing its hint reports it as its text; the two are not told apart by the model.
        val actualText = rawText?.takeUnless { it == hint }
        val ownText = rawText ?: node.contentDescription?.takeIf { it.isNotEmpty() }
        val interactive = node.clickable || node.editable || node.rangeControl
        // A name is *words the model can read*: text, a description, a hint. A view id is an identity for the ref, not
        // a label — counted as one, it kept every bare id in the table as a blank row (`- (not actionable) other: `,
        // 15 of 108 rows on the JD screen) and made [DropReason.NO_LABEL_NOT_ACTIONABLE] unreachable, which is the
        // rule that exists to remove exactly those rows.
        val named = ownText != null || hint != null
        val stateOnlyDescription = if (!named && !interactive && !node.scrollable && !node.credential) {
            node.state.description
        } else {
            null
        }
        val label: String? = when {
            node.credential -> hint
            ownText != null -> ownText
            isEditor -> actualText ?: hint
            // The JD search container's case: no name of its own, so it speaks for its children (text, description
            // and hint). Its own hint is the last resort, because a container's hint is a caption, not its content.
            node.clickable -> aggregate(node) ?: hint
            stateOnlyDescription != null -> stateOnlyDescription
            else -> hint
        }
        val because = when {
            named || stateOnlyDescription != null -> KeptBecause.NAMED
            node.clickable || node.editable || node.rangeControl -> KeptBecause.ANONYMOUS_INTERACTIVE
            node.scrollable -> KeptBecause.SCROLL_CONTAINER
            // A bare view id with nothing to say and nothing to do: the row this rule exists to remove.
            node.viewId != null -> return Verdict.Drop(DropReason.NO_LABEL_NOT_ACTIONABLE)
            // Neither named nor interactive nor scrollable: a wrapper. Its children are already in the table.
            else -> return Verdict.Drop(DropReason.STRUCTURAL)
        }
        // The identity `M0cService.resolveNode` parses: `path:<windowId>:<index chain>`. A named node keeps the
        // platform's view id, which is what a semantic click re-checks before it acts.
        val ref = node.viewId ?: "path:$windowId:${node.path}"
        return Verdict.Keep(
            Element(
                ref = ref,
                role = node.role,
                // A credential field keeps its hint as a label but never its content.
                label = label,
                value = if (isEditor && !node.credential) (actualText ?: "") else null,
                sensitive = node.password,
                pkg = node.pkg,
                windowId = windowId,
                bounds = area,
                visible = true,
                actionable = interactive,
                sensitiveField = node.credential,
                chatEvidence = node.chatEvidence.takeIf { !node.credential && !node.password },
                scrollable = node.scrollable,
                checkable = node.state.checkable,
                checked = node.state.checked,
                selected = node.state.selected,
                enabled = node.enabled,
                focused = node.focused,
                stateDescription = node.state.description,
                hint = hint,
                // Mika reads the platform's own search control by class name (ScreenReader.kt:104).
                searchField = isEditor && node.className?.contains("Search", ignoreCase = true) == true,
                rangeControl = node.rangeControl,
                discreteRange = node.discreteRange.takeUnless { node.credential || node.password },
            ),
            because,
        )
    }

    /**
     * What an unnamed clickable container says, from its children: their text, their description and — the part the
     * old aggregation missed — their hint.
     *
     * A credential child is skipped for the same reason it is masked everywhere: an OTP's digits are as secret as a
     * password's dots. Duplicates are dropped and the result is cut at [AGGREGATE_MAX] the way Mika cuts it, because
     * a container around a whole feed would otherwise put the page in one row.
     */
    internal fun aggregate(node: ScreenNode): String? {
        val parts = mutableListOf<String>()
        fun walk(current: ScreenNode, depth: Int) {
            if (depth > AGGREGATE_DEPTH) return
            if (parts.sumOf { it.length } > AGGREGATE_MAX) return
            for (child in current.children) {
                if (child.credential) continue
                val word = child.text?.takeIf { it.isNotBlank() }
                    ?: child.contentDescription?.takeIf { it.isNotBlank() }
                    ?: child.hint?.takeIf { it.isNotBlank() }
                if (word != null && word !in parts) parts += word
                walk(child, depth + 1)
            }
        }
        walk(node, 0)
        val joined = parts.joinToString(" ")
        if (joined.isEmpty()) return null
        return if (joined.length > AGGREGATE_MAX) joined.take(AGGREGATE_MAX) + "…" else joined
    }
}
