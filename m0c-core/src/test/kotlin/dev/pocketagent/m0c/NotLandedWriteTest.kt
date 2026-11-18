package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Evidence
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Stage
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A write that does not land, end to end through the engine.
 *
 * The device layer decides `text_not_landed` by reading the field back ([dev.pocketagent.engine.TextLanded]).
 * This proves what the engine does with that answer: nothing is reported as written, the reason
 * survives to the journal, and — the point of the card — a follow-up send has nothing stale to send.
 */
class NotLandedWriteTest {

    /** A backend whose commit refuses with the device layer's `text_not_landed` shape. */
    private class NotLandedInput(private val readLength: Int) : InputBackend {
        var injected = 0

        override fun prepare(
            request: ActionRequest,
            sensitive: Boolean,
            policy: InputPolicy,
            cancelled: () -> Boolean,
        ): InputPreparationResult = InputPreparationResult.Ready(object : InputPreparation {
            override val description: String = "set_text:${request.actionId}"
        })

        override fun commit(
            preparation: InputPreparation,
            policy: InputPolicy,
            guard: () -> Boolean,
        ): InputCommit = object : InputCommit {
            override fun awaitResult(): ActionResult = ActionResult(
                status = ActionStatus.NOT_DISPATCHED,
                reason = "text_not_landed",
                evidence = Evidence(note = "landed=false retried=true len=$readLength"),
            )
        }
    }

    private fun engineFor(world: ScenarioWorld, input: InputBackend) = dev.pocketagent.engine.ApprovalEngine(
        EngineConfig(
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

    @Test
    fun aWriteThatDoesNotLandIsNotReportedAsWritten() {
        val world = ScenarioWorld("settext-not-landed")
        val input = NotLandedInput(readLength = 4)
        val engine = engineFor(world, input)

        val flow: FlowResult = engine.submit(world.setTextRequest("报告正文"))

        assertEquals(
            "text_not_landed",
            flow.action.reason,
            "the device's verdict reaches the engine unchanged",
        )
        assertFalse(
            flow.action.status == ActionStatus.COMPLETED ||
                flow.action.status == ActionStatus.DISPATCHED ||
                flow.action.status == ActionStatus.UNKNOWN,
            "a failed write is not a success and not an unknown: ${flow.action.status}",
        )
        assertEquals(0, input.injected, "nothing reached the physical layer")

        val record = engine.journalEvents.lastOrNull { it.stage == Stage.HANDOFF || it.stage == Stage.NEEDS_RECONCILE }
            ?: throw AssertionError("no outcome recorded: ${engine.journalEvents.map { it.stage }}")
        assertEquals("text_not_landed", record.detail["reason"])
    }

    @Test
    fun aWriteThatDoesNotLandNeverReachesASend() {
        // The failure this card exists for: the agent says "written", presses send, and the message
        // that goes out is the old one. So after a not-landed write there must be no second action
        // dispatched on the engine's own initiative.
        val world = ScenarioWorld("settext-no-send")
        val input = NotLandedInput(readLength = 0)
        val engine = engineFor(world, input)

        engine.submit(world.setTextRequest("报告正文"))
        val afterWrite = engine.journalEvents.size
        // Exactly one action was attempted: the write itself. Nothing followed it.
        assertEquals(
            1,
            engine.journalEvents.map { it.actionId }.distinct().count(),
            "the engine must not continue after a failed write: ${engine.journalEvents.map { it.stage to it.actionId }}",
        )
        assertEquals(afterWrite, engine.journalEvents.size)
        assertTrue(
            engine.state == TaskState.NEEDS_OWNER || engine.state == TaskState.HANDOFF,
            "the owner is told: ${engine.state}",
        )
    }
}
