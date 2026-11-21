/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/uistate/LaunchChooser.kt
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: package moved; Mika's `UiElement` replaced by the two facts this needs (a label and
 * whether it is clickable), so the rule can be tested without their accessibility model. The matching rule and
 * the clone classification are upstream's.
 */
package dev.pocketagent.m0c.display

/**
 * The "which one?" box a phone shows when an app exists twice — a clone, a work profile, a second user.
 *
 * It matters because it is indistinguishable from failure if you do not recognise it: the app is behind a
 * system dialog, so "did the target reach the front" answers no, and a loop that does not know about the box
 * relaunches forever and gets asked forever. Recognising it turns an unlaunchable app into one tap.
 *
 * The detection rule is Mika's and is deliberately narrow: the window must belong to another package *and* its
 * clickable options must name the app. A permission dialog also mentions the app's name in its body, but its
 * buttons do not — that is the difference being relied on.
 */
object LaunchChooser {

    /** One row of the box. [clone] is null when it cannot be told from the label alone. */
    data class Option(val label: String, val clone: Boolean?)

    /** What a chooser box looks like once recognised. */
    data class Choice(val options: List<Option>)

    /** The minimum a control has to tell us: what it says, and whether tapping it does anything. */
    data class Control(val label: String, val clickable: Boolean)

    /**
     * Recognises the box, or returns null when this is not one.
     *
     * [appLabel] is the display name of the app that was launched. [profiles] are the names of this phone's other
     * users (`分身`, `工作资料`), used to say which option is the copy: an option carrying one of those names is
     * the other edition, and an option whose name is exactly the app's is the original.
     */
    fun choice(appLabel: String, controls: List<Control>, profiles: List<String> = emptyList()): Choice? {
        val want = key(appLabel)
        if (want.isEmpty()) return null
        // Only clickable controls: a permission dialog's body names the app too, its buttons do not.
        val picked = controls.filter { it.clickable && it.label.isNotBlank() && key(it.label).contains(want) }
        if (picked.isEmpty()) return null
        val others = profiles.map(::key).filter { it.isNotEmpty() }
        val counts = picked.groupingBy { key(it.label) }.eachCount()
        val options = picked.map { control ->
            val name = key(control.label)
            val clone = when {
                others.any { name.contains(it) } -> true
                // Two rows with the identical label: only a badge tells them apart, so the label cannot.
                counts.getValue(name) > 1 -> null
                name == want -> false
                else -> null
            }
            Option(control.label.replace('\n', ' ').trim(), clone)
        }
        return Choice(options)
    }

    /**
     * Which option to tap for "the normal one".
     *
     * Null when it cannot be told — tapping a guess would land the task in a clone with none of the owner's data,
     * which looks like the app working correctly and being empty.
     */
    fun preferred(choice: Choice): Int? {
        val normal = choice.options.indices.filter { choice.options[it].clone == false }
        if (normal.size == 1) return normal.first()
        // Nothing marked as the original: only answer when there is exactly one option to be had.
        return if (choice.options.size == 1) 0 else null
    }

    private fun key(s: String) = s.filterNot(Char::isWhitespace).lowercase()
}
