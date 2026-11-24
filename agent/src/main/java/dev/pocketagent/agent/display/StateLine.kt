package dev.pocketagent.agent.display

/**
 * b20: how a control's state is written for the model — short, English, and only when it says something.
 *
 * The failure this closes: two runs of one task answered "Clock" once and "Alarm" once, because the node list never
 * said which tab was selected — and "is this switch on" / "is this button greyed out" were guesses too. Mika reads
 * these four fields at the source (`ScreenReader.kt:125`) but never renders them; PhoneGo gives the model the raw
 * `checked`/`selected`/`enabled` attributes. This is the rendering half.
 *
 * Rules, all of them because a model prompt is where a subtle word costs tokens and misleading words cost a run:
 *  - **only when informative**: `enabled` is the norm, so a `true` is silent; a `false` is `disabled`.
 *  - **only a checkable control is on or off**: the platform answers "not checked" for a plain row and for a text.
 *  - **tri-state**: checkable with no answer is `partial`, which is the platform's mixed state.
 *  - **never for a secret**: a password or OTP field's state sentence is dropped and its checked flag with it; its
 *    `enabled`/`focused` still print, because those are about the field being reachable, not about what it holds.
 */
object StateLine {

    /**
     * The state words for one node, space-separated, or null when there is nothing to say.
     *
     * [stateDescription] is the app's own short sentence and is appended last; the capture made it one short line.
     */
    fun of(
        checkable: Boolean,
        checked: Boolean?,
        selected: Boolean,
        enabled: Boolean,
        focused: Boolean,
        stateDescription: String? = null,
        secret: Boolean = false,
    ): String? {
        val words = mutableListOf<String>()
        // A checked value is only meaningful where the platform allows one; a partial state is checkable with no answer.
        if (!secret) {
            when {
                !checkable -> Unit
                checked == true -> words += "on"
                checked == null -> words += "partial"
                else -> words += "off"
            }
        }
        if (selected) words += "selected"
        if (focused) words += "focused"
        if (!enabled) words += "disabled"
        // A switch's own words are usually "ON" again.
        val description = stateDescription?.takeIf { it.isNotBlank() && words.none { w -> w.equals(it.trim(), ignoreCase = true) } }
        if (!secret && description != null) words += description
        return words.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }
}
