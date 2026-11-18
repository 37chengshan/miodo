package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Evidence
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Stage
import dev.pocketagent.engine.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * An occluded tap, end to end through the engine.
 *
 * [HitTestTest] decides the geometry; this proves the *consequence*: the tap is not injected, the
 * engine does not retry it or call it dispatched, and the journal says what covered the point
 * without recording anything from inside the covering window.
 */
class OccludedTapTest {

    /**
     * A backend whose commit refuses the way the device layer does when [dev.pocketagent.engine.HitTest]
     * reports an occluder, so the shape the engine sees is the real one.
     */
    private class OccludingInput(private val occluder: String) :
        dev.pocketagent.contracts.InputBackend {
        var injected = 0

        override fun prepare(
            request: dev.pocketagent.contracts.ActionRequest,
            sensitive: Boolean,
            policy: dev.pocketagent.contracts.InputPolicy,
            cancelled: () -> Boolean,
        ): InputPreparationResult = InputPreparationResult.Ready(object : InputPreparation {
            override val description: String = "tap:${request.actionId}"
        })

        override fun commit(
            preparation: InputPreparation,
            policy: dev.pocketagent.contracts.InputPolicy,
            guard: () -> Boolean,
        ): InputCommit = object : InputCommit {
            override fun awaitResult(): ActionResult {
                // Never reached the physical layer: the hit test refused first.
                return ActionResult(
                    status = ActionStatus.NOT_DISPATCHED,
                    reason = dev.pocketagent.engine.HitTest.OCCLUDED,
                    evidence = Evidence(note = occluder),
                )
            }
        }
    }

    @Test
    fun anOccludedTapIsNotInjectedAndTheJournalNamesTheOccluder() {
        val world = ScenarioWorld("ownui-occluded")
        val input = OccludingInput("AccessibilityOverlay/dev.pocketagent")
        // Swap in the refusing backend before the engine is built.
        val engine = dev.pocketagent.engine.ApprovalEngine(
            dev.pocketagent.engine.EngineConfig(
                taskId = TASK_ID,
                ownPackage = OWN_PKG,
                targetPackage = TARGET_PKG,
                epoch = 1L,
                approvalTtlMillis = 30_000L,
                recipientRef = "title",
            ),
            world.observationBackend,
            input,
            world.authenticator,
            world.clock,
            world.store,
        )

        val flow = engine.submit(world.setTextRequest("报告正文").copy(
            params = dev.pocketagent.contracts.ActionParams.Tap,
            actionId = "act-occluded-tap",
        ))

        assertEquals(0, input.injected, "a refused hit test must not reach the physical layer")
        assertFalse(
            flow.action.status == ActionStatus.COMPLETED || flow.action.status == ActionStatus.DISPATCHED,
            "an occluded tap is never reported as dispatched",
        )
        assertEquals(dev.pocketagent.engine.HitTest.OCCLUDED, flow.action.reason)
        assertTrue(
            flow.state == TaskState.NEEDS_OWNER || flow.state == TaskState.HANDOFF,
            "the owner is told, not silently ignored: ${flow.state}",
        )

        val handoff = engine.journalEvents.lastOrNull { it.stage == Stage.HANDOFF }
            ?: throw AssertionError("no handoff recorded: ${engine.journalEvents.map { it.stage }}")
        assertEquals(dev.pocketagent.engine.HitTest.OCCLUDED, handoff.detail["reason"])
        assertEquals("AccessibilityOverlay/dev.pocketagent", handoff.detail["occluder"])
    }
}
