package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation

/**
 * CAP-2: what a non-send IME submit proved, when it cannot be a message bubble.
 *
 * A recipient confirmation (Enter/Next on Messages' "New conversation" field) has no bubble to count: it puts the
 * words on the screen in a different shape — the recipient becomes a chip or the conversation title, the field the
 * action ran on is consumed or cleared, or the editor moves focus to the message body. The owner's approval is
 * built from the field's own text ([ObservationFacts.effectFor]); this decides whether the screen afterwards
 * shows that the press did something **attributable to it**.
 *
 * Fail-closed by construction: a send-shaped effect (non-empty body) is never judged here — that is
 * [EffectVerifier]'s bubble rule — and an unchanged screen proves nothing. Each positive rule needs a fact that
 * was not true before the press.
 */
object SubmitEffect {

    /**
     * @param before the observation the press was admitted against.
     * @param after the first observation after the input was accepted.
     * @param request the editor action; its target names the field that was submitted.
     * @param effect the digest the owner approved; its body must be empty for this check to apply.
     */
    fun proved(before: Observation, after: Observation, request: ActionRequest, effect: EffectDigest): Boolean {
        if (effect.body.isNotEmpty()) return false
        val want = TextLanded.normalize(effect.recipient)
        if (want.isEmpty()) return false
        val pkg = request.target.pkg
        if (ObservationFacts.foregroundPackage(after) != pkg) return false

        // 1. The words became a new element: a recipient chip, a conversation title, a suggestion that was not there.
        fun occurrences(o: Observation): Int = o.elements.count { element ->
            element.pkg == pkg && element.visible &&
                ((element.label?.let { TextLanded.normalize(it) == want } == true) ||
                    (element.value?.let { TextLanded.normalize(it) == want } == true))
        }
        if (occurrences(after) > occurrences(before)) return true

        // 2/3. The field itself changed, or focus moved off it. Without the before-target there is nothing to
        // compare, and a guess is not evidence.
        val beforeTarget = ObservationFacts.observedTarget(request, before) ?: return false
        val afterTarget = ObservationFacts.observedTarget(request, after)
        // The app consumed the field (its node is gone): the press replaced the screen.
        if (afterTarget == null) return true
        if (TextLanded.normalize(afterTarget.value.orEmpty()) !=
            TextLanded.normalize(beforeTarget.value.orEmpty())
        ) {
            return true
        }

        // Focus moved to another editor that was not focused before: the recipient was accepted and the body is
        // now the field taking input.
        fun otherFocusedAgent(o: Observation): Boolean = o.elements.any {
            it.pkg == pkg && it.visible && it.role == ElementRole.EDIT_TEXT && it.focused &&
                it.ref != beforeTarget.ref
        }
        return otherFocusedAgent(after) && !otherFocusedAgent(before)
    }
}
