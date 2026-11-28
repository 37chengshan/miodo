package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * F5C (c): `phone_app_after_task` has to work when it is offered.
 *
 * Mika's `AppAfterTask` is offered unconditionally by the phone group and answers `after_task_unavailable` when the
 * port provides no `AfterTaskMarks`. `GateScreenPort` provided none, so on VD01 20261128-152547 the model called it
 * three times (turns 4, 5 and twice at 6) and at turn 7 concluded "The app_after_task tool isn't available" — a
 * correct reading of a tool that could never work, and it spent the turns the run then ran out of.
 *
 * The marks are only recorded (`AfterTaskMarks` is a table); nothing is touched on the phone.
 */
class MikaAfterTaskTest {

    /** The minimum an `ApprovalEngine` needs to exist. Nothing here reaches it. */
    private fun engine() = ApprovalEngine(
        config = EngineConfig(
            taskId = "t", recipientRef = "ok", ownPackage = "dev.pocketagent.appui.proto",
            targetPackage = "com.android.settings", epoch = 1L,
        ),
        observationBackend = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation = error("must not read the screen")
        },
        inputBackend = object : InputBackend {
            override fun prepare(
                request: ActionRequest, sensitive: Boolean, policy: InputPolicy, cancelled: () -> Boolean,
            ): InputPreparationResult = error("must not act")
            override fun commit(
                preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean,
            ): InputCommit = error("must not act")
        },
        authenticator = object : Authenticator {
            override fun requestAuth(approval: Approval) = AuthResult.SUCCESS
        },
        clock = object : Clock {
            override fun now() = 1_000L
            override fun elapsedRealtime() = 1_000L
        },
        store = InMemoryJournalStore(),
    )

    @Test
    fun thePortProvidesTheTableTheToolNeeds() {
        val port = GateScreenPort(
            engine = engine(),
            displayId = 7,
            packageName = "com.android.settings",
            runId = "run-after-task",
            clock = { 1_000L },
            observe = { error("the tool reads the table, not the screen") },
            latestStamp = { null },
        )
        val marks = port.afterTask
        assertNotNull("without this the tool answers after_task_unavailable on every call", marks)
        marks.mark("com.android.settings", null, keep = false, reason = "opened only to check a version")
        assertEquals("a close mark is recorded", listOf("com.android.settings"), marks.closeKeys())
        assertEquals("and nothing else is", emptyList<String>(), marks.keepKeys())
    }
}
