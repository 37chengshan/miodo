package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.SlotName
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts

/**
 * M07b: the draft a staged fill step leaves on screen, with its provenance.
 *
 * The loop types the body; it does not invent the "screen-sourced" mark. That mark comes from the slots this step
 * was *given* (values read off another app's screen), so [composed] takes the step input itself. Only the body and
 * recipient are read from the fresh observation; a body the screen does not show produces null rather than a draft
 * whose words nobody can attribute.
 *
 * The session hands this to [SendDraftBook.compose]; the M08 approval path later compares the approved body with
 * it, so `ScreenSourced` survives into the gate.
 */
object CrossAppDrafts {

    fun composed(
        plan: AgentPlan,
        input: StagedCrossAppRun.StepInput,
        screen: Observation?,
    ): ComposedDraft? {
        // A step that produces a slot is a *read* step; its answer is evidence, not a draft.
        if (input.subtask.produces != null) return null
        if (screen == null || ObservationFacts.foregroundPackage(screen) != input.pkg) return null
        val body = ObservationFacts.body(SmsEvidence.withEvidence(screen), input.pkg)?.takeIf { it.isNotBlank() } ?: return null
        if (input.slots.values.any { it.isBlank() || it !in body }) return null
        val recipient = plan.to.takeIf { it.isNotBlank() } ?: return null
        val used = input.slots.keys.mapNotNull(SlotName::of).toSet()
        return ComposedDraft(recipient = recipient, body = body, slots = used)
    }
}
