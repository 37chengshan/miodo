package dev.pocketagent.engine

import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.Observation

/**
 * Attribution-based effect check. Completion requires the approved conversation,
 * a cleared editor, and a *new* bubble beyond the pre-dispatch baseline. An old
 * identical bubble must never be mistaken for this action's effect.
 */
object EffectVerifier {
    fun hasAttributableEffect(
        observation: Observation,
        pkg: String,
        recipientRef: String?,
        effect: EffectDigest,
        preBubbleCount: Int,
    ): Boolean {
        if (effect.body.isEmpty()) return false
        if (ObservationFacts.foregroundPackage(observation) != pkg) return false
        val recipient = ObservationFacts.recipient(observation, pkg, recipientRef) ?: return false
        if (recipient != effect.recipient) return false
        val editor = ObservationFacts.inputElement(observation, pkg) ?: return false
        if (!editor.value.isNullOrEmpty()) return false
        return ObservationFacts.bubbleCount(observation, pkg, effect.body) > preBubbleCount
    }

    /** Test-only legacy check used by the `lenientReconcile` mutation. */
    fun hasAnyMatchingBubble(
        observation: Observation,
        pkg: String,
        effect: EffectDigest,
    ): Boolean {
        if (effect.body.isEmpty()) return false
        if (ObservationFacts.foregroundPackage(observation) != pkg) return false
        return ObservationFacts.bubbleCount(observation, pkg, effect.body) > 0
    }
}
