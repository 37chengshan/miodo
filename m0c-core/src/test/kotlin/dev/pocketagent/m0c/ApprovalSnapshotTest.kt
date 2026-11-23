package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Stage
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SendProblem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * M08c: the approval snapshot — bound to the card's own screen, refused before the card, and checked against
 * the exact stamp before dispatch.
 *
 * The three cases are the ways the binding could be wrong: no provable conversation (must not reach a card at
 * all), the flag the authenticator consumes (only sends carry it), and a screen that moved between the card and
 * the tap (the route would then be about a different moment, so the run hands back).
 */
class ApprovalSnapshotTest {

    private class Guard(
        private val refuseSnapshot: SendProblem? = null,
        private val seen: MutableList<Approval> = mutableListOf(),
        private val snapshots: MutableList<Observation> = mutableListOf(),
    ) : SendGuard {
        override fun isSend(request: ActionRequest, observation: Observation): Boolean =
            request.target.ref == "send"

        override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? =
            if (ObservationFacts.body(fresh, TARGET_PKG) == DEFAULT_BODY) null else SendProblem.BodyChanged

        override fun onApprovalSnapshot(request: ActionRequest, observation: Observation, approval: Approval?): SendProblem? {
            if (approval != null) seen += approval
            snapshots += observation
            return refuseSnapshot
        }
    }

    @Test
    fun aSnapshotRefusalHappensBeforeTheCardExistsAndBeforeAnyDispatch() {
        val snapshots = mutableListOf<Observation>()
        val world = ScenarioWorld("approval-snapshot").withSendGuard(
            Guard(refuseSnapshot = SendProblem.Unreadable, snapshots = snapshots),
        )
        val flow = world.engine.submit(world.sendTap())

        assertEquals(ActionStatus.NOT_DISPATCHED, flow.action.status, "the send was refused")
        assertEquals("send_unreadable", flow.action.reason)
        assertEquals(0, world.authenticator.approvals.size, "no card was shown for an unproven conversation")
        assertTrue(world.inputBackend.prepared.isEmpty(), "and nothing was prepared")
        assertEquals(1, snapshots.size, "the guard was asked exactly once, on the card's own screen")
        assertTrue(snapshots.single().generation == world.current.generation)
        assertTrue(
            world.engine.journalEvents.none { it.stage == Stage.APPROVAL_REQUESTED },
            "no approval exists for a send whose conversation could not be proven",
        )
        assertTrue(world.engine.journalEvents.any { it.stage == Stage.DENIED }, "the refusal is journaled")
    }

    @Test
    fun aSendCarriesTheHumanConfirmationFlagAndTheSnapshotSeesTheCardsOwnScreen() {
        val seen = mutableListOf<Approval>()
        val snapshots = mutableListOf<Observation>()
        val world = ScenarioWorld("approval-snapshot").withSendGuard(Guard(seen = seen, snapshots = snapshots))
        world.onDispatch = { world.markSent(); dev.pocketagent.contracts.ActionResult(ActionStatus.COMPLETED, "fake_input") }
        val before = world.current
        val flow = world.engine.submit(world.sendTap())

        assertEquals(ActionStatus.COMPLETED, flow.action.status)
        assertEquals(1, world.inputBackend.prepared.size)
        assertEquals(1, seen.size, "exactly one card was offered")
        assertTrue(seen.single().requiresHumanConfirmation, "every send demands the owner's own confirmation")
        // The snapshot is the observation the approval was built from, not a re-read taken later.
        assertEquals(before.generation, snapshots.single().generation)
        assertEquals(before.incarnation, snapshots.single().incarnation)
    }

    /** A guard that does not recognise the tap as a send, optionally widening who must answer. */
    private class Unrecognised(private val ownerOnly: Boolean, val seen: MutableList<Approval> = mutableListOf()) : SendGuard {
        override fun isSend(request: ActionRequest, observation: Observation): Boolean = false
        override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? = null
        override fun onApprovalSnapshot(request: ActionRequest, observation: Observation, approval: Approval?): SendProblem? {
            if (approval != null) seen += approval
            return null
        }
        override fun requiresOwner(request: ActionRequest, observation: Observation): Boolean = ownerOnly
    }

    @Test
    fun aGuardCanMakeASensitiveTapItDoesNotRecogniseTheOwnersOwn() {
        // 11-22 (OCR): hands-off approves a sensitive action whose card does not demand a person. A send control the
        // send rules miss is still sensitive; in a cross-app run the guard says every such card is the owner's.
        for (ownerOnly in listOf(false, true)) {
            val guard = Unrecognised(ownerOnly)
            val world = ScenarioWorld("approval-owner-only").withSendGuard(guard)
            world.onDispatch = { world.markSent(); dev.pocketagent.contracts.ActionResult(ActionStatus.COMPLETED, "fake_input") }
            world.engine.submit(world.sendTap())
            assertEquals(ownerOnly, guard.seen.single().requiresHumanConfirmation, "ownerOnly=$ownerOnly")
        }
    }

    @Test
    fun theApprovalSaysWhetherTheSendRulesSawASend() {
        // 11-22: a non-send sensitive tap's card names the control, not a recipient and a message it does not have.
        val unrecognised = Unrecognised(ownerOnly = true)
        ScenarioWorld("approval-kind-other").withSendGuard(unrecognised).also { w ->
            w.onDispatch = { w.markSent(); dev.pocketagent.contracts.ActionResult(ActionStatus.COMPLETED, "fake_input") }
            w.engine.submit(w.sendTap())
        }
        assertEquals(false, unrecognised.seen.single().isSend)
        val seen = mutableListOf<Approval>()
        ScenarioWorld("approval-kind-send").withSendGuard(Guard(seen = seen)).also { w ->
            w.onDispatch = { w.markSent(); dev.pocketagent.contracts.ActionResult(ActionStatus.COMPLETED, "fake_input") }
            w.engine.submit(w.sendTap())
        }
        assertEquals(true, seen.single().isSend)
    }

    @Test
    fun twoStageEnginesOfOneTaskNeverMintTheSameApprovalId() {
        // 11-22 (OCR): one engine per stage, one task id, a counter each. The bridge routes a result by id alone.
        val ids = listOf("vd-s0-1", "vd-send-1").map { actionId ->
            val seen = mutableListOf<Approval>()
            val world = ScenarioWorld("approval-ids").withSendGuard(Guard(seen = seen))
            world.onDispatch = { world.markSent(); dev.pocketagent.contracts.ActionResult(ActionStatus.COMPLETED, "fake_input") }
            world.engine.submit(world.sendTap(actionId = actionId))
            seen.single().approvalId
        }
        assertEquals(2, ids.toSet().size, "ids=$ids")
    }

    @Test
    fun aForwardGenerationBetweenCardAndTapStillDispatches() {
        val world = ScenarioWorld("approval-snapshot").withSendGuard(Guard())
        world.onDispatch = { world.markSent(); dev.pocketagent.contracts.ActionResult(ActionStatus.COMPLETED, "fake_input") }
        // Real backends advance the generation on every capture; the owner answers, the app re-captures the same
        // screen. The route bound at card time is still the screen's, and the fresh capture is verified below by
        // target, effect and the display binding — so this dispatches exactly once.
        world.onAuth = {
            world.current = world.inboxObservation(generation = 2)
            AuthResult.SUCCESS
        }
        val flow = world.engine.submit(world.sendTap())

        assertEquals(ActionStatus.COMPLETED, flow.action.status)
        assertEquals(1, world.inputBackend.prepared.size)
    }

    /** A guard that reads a conversation route out of the fresh screen's own evidence element. */
    private class RouteGuard(private val approvedRoute: String) : SendGuard {
        override fun isSend(request: ActionRequest, observation: Observation): Boolean =
            request.target.ref == "send"

        /** The fresh screen must still carry the route the card was bound to. */
        override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? =
            if (fresh.elements.any { it.ref == "conv:$approvedRoute" }) null else SendProblem.WrongConversation
    }

    @Test
    fun aSameNamedConversationUnderAFreshScreenIsRefusedWithoutDispatch() {
        val world = ScenarioWorld("approval-snapshot").withSendGuard(RouteGuard(approvedRoute = "chat-42"))
        world.current = world.inboxObservation(
            extraElements = listOf(dev.pocketagent.contracts.Element("conv:chat-42", dev.pocketagent.contracts.ElementRole.TEXT, "蓝牙耳机", null, false, TARGET_PKG, 10, dev.pocketagent.contracts.Bounds(0, 600, 800, 700))),
        )
        // Same title, same words, same body text — and the app lands on the *other* conversation during the
        // approval. The fresh screen's route is the only thing that says so.
        world.onAuth = {
            world.current = world.inboxObservation(
                extraElements = listOf(dev.pocketagent.contracts.Element("conv:chat-43", dev.pocketagent.contracts.ElementRole.TEXT, "蓝牙耳机", null, false, TARGET_PKG, 10, dev.pocketagent.contracts.Bounds(0, 600, 800, 700))),
            )
            AuthResult.SUCCESS
        }
        val flow = world.engine.submit(world.sendTap())

        assertEquals(ActionStatus.NOT_DISPATCHED, flow.action.status, "the tap was refused")
        assertEquals("send_wrong_conversation", flow.action.reason)
        assertTrue(world.inputBackend.prepared.isEmpty(), "nothing reached the input layer")
        assertEquals(0, world.inputBackend.physicalInjections)
    }
}
