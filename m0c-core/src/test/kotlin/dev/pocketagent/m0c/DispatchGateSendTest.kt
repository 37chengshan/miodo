package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigest
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalTokenStore
import dev.pocketagent.engine.DispatchGate
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.engine.EngineHooks
import dev.pocketagent.engine.EnqueueRevalidation
import dev.pocketagent.engine.Mutations
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.engine.ServiceFlight
import dev.pocketagent.engine.StopController
import dev.pocketagent.engine.TaskOwnership
import dev.pocketagent.engine.JournalWriter
import dev.pocketagent.journal.InMemoryJournalStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * M08a: the gate asks the send guard **before** the approval token is spent.
 *
 * What this pins is the ordering, which is the whole point of the sentence: a draft that no longer matches the
 * screen is a new card, and a new card needs the approval that a refused attempt would otherwise have consumed.
 */
class DispatchGateSendTest {

    private val clock = FakeClock()
    private val stops = StopController(clock)
    private val store = InMemoryJournalStore()
    private val tokens = ApprovalTokenStore()
    private val pkg = TARGET_PKG

    private fun observation(body: String?) = Observation(
        taskId = TASK_ID,
        epoch = 1L,
        capturedAt = clock.now(),
        generation = 1L,
        contentVersion = 1L,
        incarnation = "inc",
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10)),
        elements = buildList {
            add(Element("title", ElementRole.TEXT, label = "妈妈", pkg = pkg, windowId = 10, bounds = Bounds(0, 0, 700, 80)))
            if (body != null) {
                add(Element("box", ElementRole.EDIT_TEXT, value = body, pkg = pkg, windowId = 10, bounds = Bounds(0, 80, 700, 160)))
            }
            add(Element("send", ElementRole.BUTTON, label = "发送", pkg = pkg, windowId = 10, bounds = Bounds(700, 160, 900, 220)))
        },
    )

    private fun request() = ActionRequest(
        actionId = "act-send",
        toolCallId = "call-send",
        observationGeneration = 1,
        target = ActionTarget("send", pkg, 10, WindowType.APPLICATION, ElementRole.BUTTON, null),
        params = ActionParams.Tap,
        deadline = clock.now() + 60_000,
    )

    private fun approval() = Approval(
        approvalId = "ap-send",
        taskId = TASK_ID,
        epoch = 1L,
        ttl = clock.now() + 60_000,
        action = request(),
        targetDigest = TargetDigest(pkg, 10, "send", ElementRole.BUTTON, null, EffectDigests.sha256("send")),
        effectDigest = EffectDigests.compute("妈妈", "原文"),
        authResult = AuthResult.SUCCESS,
        ttlElapsed = Long.MAX_VALUE,
    )

    /** A guard that calls every action a send and compares the fresh body with the one on the approved card. */
    private fun guard(approvedBody: String) = object : SendGuard {
        override fun isSend(request: ActionRequest, observation: Observation): Boolean =
            request.params is ActionParams.Tap && request.target.ref == "send"

        override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? =
            if (ObservationFacts.body(fresh, pkg) == approvedBody) null else SendProblem.BodyChanged
    }

    private fun gate(input: InputBackend, guard: SendGuard, tokenStore: ApprovalTokenStore = tokens) = DispatchGate(
        config = EngineConfig(taskId = TASK_ID, ownPackage = OWN_PKG, targetPackage = pkg, epoch = 1L, sendGuard = guard),
        clock = clock,
        journal = JournalWriter(store, clock),
        stopController = stops,
        tokens = tokenStore,
        mutations = Mutations(),
        hooks = EngineHooks.NONE,
        inputBackend = input,
        serviceFlight = ServiceFlight(),
    )

    private fun DispatchGate.send(fresh: Observation): dev.pocketagent.engine.GateOutcome = dispatch(
        request = request(),
        approval = approval(),
        capturedOwner = TaskOwnership(TASK_ID, 1L),
        liveOwner = { TaskOwnership(TASK_ID, 1L) },
        sensitive = true,
        expectedTargetDigest = null,
        expectedEffectDigest = null,
        preBubbleCount = 0,
        observedGeneration = 1L,
        fallbackObservation = observation("原文"),
        revalidate = { EnqueueRevalidation.Ok(fresh) },
    )

    @Test
    fun anApprovalGivenLateInTheWindowIsNotRefusedAsExpired() {
        // 11-22: the deadline is set before planning, and the authenticator waits up to 90 s for the owner. An Allow
        // late in that window must still send; staleness is the approval's TTL plus the revalidation, not this.
        val gate = gate(FakeInputBackend(), guard(approvedBody = "原文"))
        val decided = request()
        val ticket = approval()
        clock.advance(85_000)
        fun attempt(approval: Approval?) = gate.dispatch(
            request = decided,
            approval = approval,
            capturedOwner = TaskOwnership(TASK_ID, 1L),
            liveOwner = { TaskOwnership(TASK_ID, 1L) },
            sensitive = approval != null,
            expectedTargetDigest = null,
            expectedEffectDigest = null,
            preBubbleCount = 0,
            observedGeneration = 1L,
            fallbackObservation = observation("原文"),
            revalidate = { EnqueueRevalidation.Ok(observation("原文")) },
        )
        assertTrue(attempt(ticket).refusal?.result?.reason != "deadline_exceeded", "an approved action is held to its approval")
        assertEquals("deadline_exceeded", attempt(null).refusal?.result?.reason, "an unapproved one still expires")
    }

    @Test
    fun anExpiredTicketIsNotReportedAsTheOwnersNo() {
        // B3: the ticket's own TTL ran out before the commit. It is not the owner's refusal: the gate says so by
        // name, keeps the EXPIRED stage, and nothing reaches the input layer.
        val input = FakeInputBackend()
        val gate = gate(input, guard(approvedBody = "原文"))
        val decided = request()
        val expired = approval().copy(ttlElapsed = 1_000L)
        clock.advance(1_000)
        val refused = gate.dispatch(
            request = decided,
            approval = expired,
            capturedOwner = TaskOwnership(TASK_ID, 1L),
            liveOwner = { TaskOwnership(TASK_ID, 1L) },
            sensitive = true,
            expectedTargetDigest = null,
            expectedEffectDigest = null,
            preBubbleCount = 0,
            observedGeneration = 1L,
            fallbackObservation = observation("原文"),
            revalidate = { EnqueueRevalidation.Ok(observation("原文")) },
        )
        assertFalse(refused.dispatched, "an expired ticket dispatches nothing")
        assertEquals("approval_expired", refused.result.reason)
        assertEquals(Stage.EXPIRED, refused.refusal?.stage)
        assertTrue(input.prepared.isEmpty(), "nothing was prepared for it")
    }

    @Test
    fun precommitBlocksMismatchedDraft() {
        val input = FakeInputBackend()
        val gate = gate(input, guard(approvedBody = "原文"))

        // The screen now holds different words than the approved draft: the tap must not reach the input layer.
        val refused = gate.send(observation("改过的"))
        assertFalse(refused.dispatched, "a mismatched draft is not dispatched")
        assertEquals("send_body_changed", refused.result.reason)
        assertTrue(input.prepared.isEmpty(), "nothing was prepared for it")

        // And the approval was not spent: the very same ticket still works once the screen matches again. That
        // is the difference between "a new card" and "approve again from scratch".
        val second = gate.send(observation("原文"))
        assertTrue(
            second.dispatched || second.refusal?.result?.reason !in setOf("consumed", "approval_expired"),
            "the refused attempt consumed no approval; got ${second.refusal?.result?.reason}",
        )
        assertTrue(input.prepared.isNotEmpty(), "the matching attempt did reach prepare")
    }

    /** The M08c hook: how many times the gate told it "this send is authorised and about to become physical". */
    private class RecordingGuard(private val approvedBody: String) : SendGuard {
        var authorised = 0
        var notPerformed = 0
        var authorisedScreen: Observation? = null
        val authorisedBeforePrepare = mutableListOf<Int>()

        override fun isSend(request: ActionRequest, observation: Observation): Boolean =
            request.params is ActionParams.Tap && request.target.ref == "send"

        override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? =
            if (ObservationFacts.body(fresh, pkg = TARGET_PKG) == approvedBody) null else SendProblem.BodyChanged

        override fun onDispatchAuthorized(request: ActionRequest, approval: Approval?, fresh: Observation): SendProblem? {
            authorised++
            authorisedScreen = fresh
            return null
        }

        override fun onDispatchNotPerformed(approval: Approval?) {
            notPerformed++
        }
    }

    @Test
    fun onlyAProvenPreInputRefusalSettlesAReservation() {
        val outcomes = listOf(
            Triple(ActionStatus.NOT_DISPATCHED, true, 1),
            Triple(ActionStatus.NOT_DISPATCHED, false, 0),
            Triple(ActionStatus.UNKNOWN, false, 0),
            Triple(ActionStatus.COMPLETED, false, 0),
        )
        for ((status, proof, expected) in outcomes) {
            val guard = RecordingGuard("原文")
            val input = object : InputBackend by FakeInputBackend() {
                override fun commit(preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean): InputCommit {
                    assertTrue(guard())
                    return object : InputCommit {
                        override val confirmedNoInput = proof
                        override fun awaitResult() = ActionResult(status, "test")
                    }
                }
            }
            val outcome = gate(input, guard, ApprovalTokenStore()).send(observation("原文"))
            assertEquals(status, outcome.result.status)
            assertEquals(1, guard.authorised)
            assertEquals(expected, guard.notPerformed)
        }
    }

    @Test
    fun theWriteAheadRunsOnceAuthorisedAndNeverForARefusedSend() {
        // The "may have executed" record is written after preparation and the final checks, before commit,
        // exactly once per authorised tap. A refused send leaves no record — otherwise the owner's next
        // confirmation would be blocked by a send that never happened.
        val input = FakeInputBackend()
        val guard = RecordingGuard(approvedBody = "原文")
        val gate = gate(input, guard)
        input.onPrepare = { guard.authorisedBeforePrepare += guard.authorised }

        val refused = gate.send(observation("改过的"))
        assertFalse(refused.dispatched, "a mismatched draft is not dispatched")
        assertEquals(0, guard.authorised, "nothing is written for a refused send")

        val finalScreen = observation("原文").copy(capturedAt = clock.now() + 1)
        val outcome = gate.send(finalScreen)
        assertTrue(outcome.dispatched, "a matching draft dispatches")
        assertEquals(finalScreen, guard.authorisedScreen, "the write-ahead receives the final revalidated screen, not the old fallback")
        assertEquals(1, guard.authorised, "exactly one write-ahead for one dispatch")
        assertEquals(listOf(0), guard.authorisedBeforePrepare, "preparation cannot leave a phantom send reservation")
        assertEquals(1, input.prepared.size, "and exactly one action reached the input layer")

        // A second tap with the same ticket is refused at the token: the write-ahead is not repeated for it.
        val second = gate.send(observation("原文"))
        assertFalse(second.dispatched, "the one-shot ticket cannot be spent twice")
        assertEquals(1, guard.authorised, "no second write-ahead for a repeat tap")
        assertEquals(1, input.prepared.size, "and no second prepare")
    }

    @Test
    fun theGateExecutesTheWriteAheadsRefusal() {
        // M08c: the answer of `onDispatchAuthorized` is not a hint. A guard that could not make the record durable
        // refuses the barrier, and the gate reports it instead of dispatching without one.
        val input = FakeInputBackend()
        val guard = object : SendGuard {
            override fun isSend(request: ActionRequest, observation: Observation): Boolean =
                request.params is ActionParams.Tap && request.target.ref == "send"

            override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? = null

            override fun onDispatchAuthorized(request: ActionRequest, approval: Approval?): SendProblem? =
                SendProblem.LedgerUnavailable
        }
        val gate = gate(input, guard)
        val outcome = gate.send(observation("原文"))
        assertFalse(outcome.dispatched, "the barrier refused")
        assertEquals("send_ledger_unavailable", outcome.result.reason)
        assertEquals(1, input.prepared.size, "preparation is complete before the durable reservation")
        assertEquals(0, input.physicalInjections, "a refused reservation never reaches physical input")
    }

    @Test
    fun preparationOrRebindFailureNeverReservesASend() {
        for (failRebind in listOf(false, true)) {
            val input = FakeInputBackend()
            val guard = RecordingGuard("原文")
            if (failRebind) {
                input.onRebind = { _, _ -> dev.pocketagent.contracts.InputPreparationResult.Failed(
                    dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.NOT_DISPATCHED, "node_missing"),
                ) }
            } else {
                input.prepareFailure = { dev.pocketagent.contracts.ActionResult(
                    dev.pocketagent.contracts.ActionStatus.NOT_DISPATCHED, "node_missing",
                ) }
            }
            val outcome = gate(input, guard, ApprovalTokenStore()).send(observation("原文"))
            assertFalse(outcome.dispatched)
            assertEquals(0, guard.authorised, "no physical attempt, so a new owner approval may try again")
            assertEquals(0, input.physicalInjections)
        }
    }

    @Test
    fun aGuardThatAllowsSendsKeepsTheOrdinaryPath() {
        // The seam's other half: with a guard that agrees, a send dispatches exactly as before (so the test
        // above is not passing because every send is refused).
        val input = FakeInputBackend()
        val gate = gate(input, guard(approvedBody = "原文"))
        val outcome = gate.send(observation("原文"))
        assertTrue(outcome.dispatched, "a matching draft dispatches")
        assertEquals("fake", outcome.result.reason)
        assertEquals(1, input.prepared.size)
    }
}
