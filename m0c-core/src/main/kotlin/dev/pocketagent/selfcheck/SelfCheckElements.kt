/*
 * W5e: the decisions the device port makes about what it is looking at, kept out of the Android class so they can
 * be tested.
 *
 * `DeviceSelfCheckPort` holds a service, a display and an engine — none of which a JVM test can build — so anything
 * in it that is a *rule* rather than a call lives here instead. Two of those rules are the difference between the
 * self-check reporting a real result and reporting a green tick it did not earn:
 *
 *  - **which element the label names.** The target's input is an `EditText` whose visible name is its *hint* until
 *    something is typed, so "the field called 输入消息" and "the field called Agent self check" are the same element
 *    at different moments. Matching only the label would make the second type check fail for a reason that has
 *    nothing to do with typing.
 *  - **whether the text landed.** The comparison goes through `TextLanded`, the same rule a real type is judged by,
 *    so a self-check that passes cannot be a self-check whose typing rule is laxer than the agent's.
 */
package dev.pocketagent.selfcheck

import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.engine.TextLanded

/** The rules the device port applies to an observation. Pure: no service, no display, no engine. */
object SelfCheckElements {

    /**
     * Whether [element] answers to [label].
     *
     * An exact match on the label, value or ref wins; otherwise a containment match, because accessibility merges a
     * row's title and summary into one string ("输入消息 发送"). A blank label matches nothing: "the element with no
     * name" is not a thing a check can name.
     */
    fun matches(element: Element, label: String): Boolean {
        val wanted = label.trim()
        if (wanted.isEmpty()) return false
        val names = listOfNotNull(element.label, element.value, element.ref)
        if (names.any { it.equals(wanted, ignoreCase = true) }) return true
        return names.any { it.contains(wanted, ignoreCase = true) }
    }

    /**
     * The element a label names among [elements], or null.
     *
     * A blank label means "the text field": that is what the type checks act on, and the target has exactly one. A
     * named label searches actionable elements only — a check must not try to tap something the platform says cannot
     * be tapped, because the gate would refuse it and the failure would look like the check's own.
     */
    fun find(elements: List<Element>, label: String?, displayId: Int): Element? {
        val onDisplay = elements.filter { it.displayId == displayId && it.visible }
        return if (label.isNullOrBlank()) {
            onDisplay.firstOrNull { it.role == ElementRole.EDIT_TEXT }
        } else {
            onDisplay.filter { it.actionable }.firstOrNull { matches(it, label) }
        }
    }

    /**
     * Whether the field's text is the text that was typed.
     *
     * Delegates to `TextLanded` so the self-check and the agent judge a write by one rule. A null read-back is a
     * failure here rather than "nothing typed yet": the caller has just typed, so null means the field could not be
     * read at all — which is exactly a device complaint worth reporting.
     */
    fun textLanded(typed: String, readBack: String?): Boolean =
        readBack != null && TextLanded.landed(typed, readBack)

    /**
     * The editable field on [displayId], whatever it is called now.
     *
     * An `EditText`'s label is its hint until typing replaces it; looking it up by a fixed label would make the
     * second type check fail for a reason that has nothing to do with typing.
     */
    fun input(elements: List<Element>, displayId: Int): Element? =
        elements.firstOrNull {
            it.displayId == displayId && it.visible && it.role == ElementRole.EDIT_TEXT && !it.sensitiveField
        }

    /** The largest visible scrollable control on [displayId], or null. */
    fun scrollable(elements: List<Element>, displayId: Int): Element? =
        elements.filter { it.displayId == displayId && it.visible && it.scrollable && !it.sensitiveField }
            .maxByOrNull { (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top) }

    /** Whether an editable field on [displayId] holds the platform's own focus flag. */
    fun focusedField(elements: List<Element>, displayId: Int): Boolean =
        elements.any { it.displayId == displayId && it.visible && it.role == ElementRole.EDIT_TEXT && it.focused }

    /**
     * The number at the end of the first label starting with [prefix], or null.
     *
     * The self-check page's count and tick are one label each ("点击次数 3", "自检刷新 18"). Reading that number back
     * is what proves a tap or a tick actually changed the page, rather than the tree merely being non-empty.
     */
    fun numberAfter(elements: List<Element>, prefix: String, displayId: Int): Int? =
        elements.asSequence()
            .filter { it.displayId == displayId && it.visible }
            .mapNotNull { element ->
                val label = element.label.orEmpty()
                if (!label.startsWith(prefix)) null
                else Regex("\\d+").findAll(label).lastOrNull()?.value?.toIntOrNull()
            }
            .firstOrNull()

    /**
     * Whether the tree before and after a scroll differ.
     *
     * A separate function because "compare two lists" is where a check quietly becomes a tautology: comparing a list
     * with itself is always equal, and comparing refs would make every scroll look like a move (refs are minted per
     * observation). The comparison is on the strings the port produced, which carry role and label.
     */
    fun scrolled(before: List<String>, after: List<String>): Boolean = before != after
}
