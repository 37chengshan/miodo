package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalTokenStore
import dev.pocketagent.engine.DispatchGate
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.engine.EngineHooks
import dev.pocketagent.engine.JournalWriter
import dev.pocketagent.engine.Mutations
import dev.pocketagent.engine.ServiceFlight
import dev.pocketagent.engine.StopController
import dev.pocketagent.engine.TaskOwnership
import dev.pocketagent.engine.TokenDecision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The gate's own last line of defence.
 *
 * `ApprovalEngine` refuses a credential field before an approval exists, so this check can never
 * be reached through `submit()`. That makes it the kind of guard that rots silently — it is
 * exercised here **directly**, with every earlier check bypassed, so removing it fails a test.
 *
 * The gate is `internal`; this test lives in the same module and package on purpose.
 */
class DispatchGateCredentialTest {

    private val clock = FakeClock()
    private val stopController = StopController(clock)
    private val store = dev.pocketagent.journal.InMemoryJournalStore()

    private fun gate(input: FakeInputBackend = FakeInputBackend()) = DispatchGate(
        config = EngineConfig(
            taskId = TASK_ID,
            ownPackage = OWN_PKG,
            targetPackage = TARGET_PKG,
            epoch = 1L,
            approvalTtlMillis = 30_000L,
            recipientRef = "title",
        ),
        clock = clock,
        journal = JournalWriter(store, clock),
        stopController = stopController,
        tokens = ApprovalTokenStore(),
        mutations = Mutations(),
        hooks = EngineHooks.NONE,
        inputBackend = input,
        serviceFlight = ServiceFlight(),
    ) to input

    private fun observation(sensitiveField: Boolean, ref: String = "com.example:id/password") = Observation(
        taskId = TASK_ID,
        epoch = 1L,
        capturedAt = clock.now(),
        generation = 1L,
        contentVersion = 1L,
        incarnation = "inc",
        windows = listOf(Window(TARGET_PKG, WindowType.APPLICATION, ownedByUs = false)),
        elements = listOf(
            Element(
                ref = ref,
                role = ElementRole.EDIT_TEXT,
                label = if (sensitiveField) "验证码" else null,
                value = null,
                sensitive = false,
                pkg = TARGET_PKG,
                windowId = 10,
                bounds = Bounds(0, 0, 800, 200),
                sensitiveField = sensitiveField,
            ),
        ),
    )

    private fun request(ref: String = "com.example:id/password") = ActionRequest(
        actionId = "act-gate-credential",
        toolCallId = "call-gate-credential",
        observationGeneration = 1,
        target = ActionTarget(
            ref = ref,
            pkg = TARGET_PKG,
            windowId = 10,
            windowType = WindowType.APPLICATION,
            role = ElementRole.EDIT_TEXT,
            label = null,
        ),
        params = ActionParams.SetText("hunter2-SECRET"),
        deadline = clock.now() + 60_000,
    )

    @Test
    fun theGateRefusesCredentialFieldsOnItsOwn() {
        val (gate, input) = gate()
        val observed = observation(sensitiveField = true)
        val outcome = gate.dispatch(
            request = request(),
            approval = null,
            capturedOwner = TaskOwnership(TASK_ID, 1L),
            liveOwner = { TaskOwnership(TASK_ID, 1L) },
            sensitive = false,
            expectedTargetDigest = null,
            expectedEffectDigest = null,
            preBubbleCount = 0,
            observedGeneration = 1L,
            fallbackObservation = observed,
        )
        assertFalse(outcome.dispatched, "nothing may reach the physical layer")
        assertEquals(ActionStatus.NOT_DISPATCHED, outcome.result.status)
        assertEquals("sensitive_field", outcome.result.reason)
        assertEquals(Stage.REJECTED, outcome.refusal?.stage)
        assertEquals(0, input.physicalInjections)
        assertEquals(0, input.prepared.size, "the gate does not even prepare a credential write")
    }

    @Test
    fun theGateStillDispatchesAnOrdinaryField() {
        val (gate, input) = gate()
        // Note the ref: the credential rule reads the resource id, so an ordinary box must not be
        // named "password" or it is *correctly* refused.
        val outcome = gate.dispatch(
            request = request("com.example:id/message"),
            approval = null,
            capturedOwner = TaskOwnership(TASK_ID, 1L),
            liveOwner = { TaskOwnership(TASK_ID, 1L) },
            sensitive = false,
            expectedTargetDigest = null,
            expectedEffectDigest = null,
            preBubbleCount = 0,
            observedGeneration = 1L,
            fallbackObservation = observation(sensitiveField = false, ref = "com.example:id/message"),
            // The gate insists on a commit-time verdict; an unchanged screen is the simple one.
            revalidate = {
                dev.pocketagent.engine.EnqueueRevalidation.Ok(
                    observation(sensitiveField = false, ref = "com.example:id/message"),
                )
            },
            finalCheck = {
                dev.pocketagent.engine.EnqueueRevalidation.Ok(
                    observation(sensitiveField = false, ref = "com.example:id/message"),
                )
            },
        )
        assertTrue(outcome.dispatched, "an ordinary field is not blocked: ${outcome.result.reason}")
        assertEquals(1, input.physicalInjections)
    }
}
