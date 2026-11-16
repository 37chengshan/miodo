package dev.pocketagent.engine

import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.Observation

/**
 * Independent post-dispatch check. It never trusts [dev.pocketagent.contracts.InputBackend]:
 * a send only counts as completed when a fresh observation shows the target app
 * in the foreground, the input cleared, and a message bubble carrying the
 * approved body.
 */
object EffectVerifier {
    fun isSent(observation: Observation, pkg: String, effect: EffectDigest): Boolean =
        isSent(observation, pkg, effect.body)

    fun isSent(observation: Observation, pkg: String, body: String): Boolean {
        if (body.isEmpty()) return false
        if (ObservationFacts.foregroundPackage(observation) != pkg) return false
        val input = ObservationFacts.inputElement(observation, pkg)
        if (input != null && !input.value.isNullOrEmpty()) return false
        return observation.elements.any {
            it.pkg == pkg &&
                it.role == ElementRole.TEXT &&
                it.visible &&
                !it.sensitive &&
                it.label == body
        }
    }
}
