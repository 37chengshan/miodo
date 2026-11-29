package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.TargetDigest
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4: the reservation made before the tap, the Unknown a link drop leaves behind, and what a new process must not
 * do with either. All observations are fake; the only thing under test is the durable book and the guard over it.
 */
class PendingSendRecoveryTest {

    private val pkg = "com.tencent.mm"
    private val now = 1_700_000_000_000L
    private val store = MemoryKeyValueStore()

    private fun ledger() = SendLedger(store, { now })

    private fun element(ref: String, role: ElementRole, label: String? = null, value: String? = null) =
        Element(ref = ref, role = role, label = label, value = value, pkg = pkg, windowId = 10, bounds = Bounds(0, 0, 700, 100))

    private fun chat(body: String? = "你好", route: String = "chat-42", task: String = "run-1") = Observation(
        taskId = task, epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1, incarnation = "inc",
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10)),
        elements = buildList {
            add(element("conv:$route", ElementRole.TEXT, label = "妈妈"))
            if (body != null) add(element("box", ElementRole.EDIT_TEXT, value = body))
            add(element("send", ElementRole.BUTTON, label = "发送"))
        },
    )

    private fun draft(run: String = "run-1", approval: String = "ap-1", body: String = "你好") = ApprovedSend(
        runId = run, approvalId = approval, epoch = 1L, pkg = pkg,
        recipientRef = null, recipient = "妈妈", body = body,
        conversation = ConversationRef(pkg, null, "chat-42"),
    )

    private fun tap() = ActionRequest(
        actionId = "a", toolCallId = "c", observationGeneration = 1,
        target = ActionTarget("send", pkg, 10, WindowType.APPLICATION, ElementRole.BUTTON, "发送"),
        params = ActionParams.Tap, deadline = 0L,
    )

    private fun approval(draft: ApprovedSend) = Approval(
        approvalId = draft.approvalId ?: "ap", taskId = draft.runId, epoch = 1L, ttl = now + 60_000, action = tap(),
        targetDigest = TargetDigest(pkg, 10, "send", ElementRole.BUTTON, "发送", "digest"),
        effectDigest = EffectDigests.compute(draft.recipient, draft.body), authResult = AuthResult.SUCCESS,
        requiresHumanConfirmation = true,
    )

    @Test
    fun aPendingReservationSurvivesProcessDeathAndBlocksTheNextRun() {
        val first = draft()
        assertTrue(ledger().beginDispatch(first) is SendLedger.DispatchBegin.Recorded)

        // A new process, same prefs: the state is on disk, not in the old object.
        val next = PendingSendRecovery(ledger())
        assertEquals(listOf(first.ledgerKey), next.pending())
        assertTrue("the next run's same words hit the reservation", next.blocks(draft(run = "run-9", approval = "ap-9")))
        assertFalse(ledger().mayRetry(first.ledgerKey))

        val guard = DraftSendGuard(
            approved = { draft(run = "run-9", approval = "ap-9") },
            ledger = ledger(),
            ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
        )
        assertEquals(
            SendProblem.AlreadyPending,
            guard.check(tap(), chat(task = "run-9"), approval(draft(run = "run-9", approval = "ap-9"))),
        )
    }

    @Test
    fun aLinkDropTurnsTheReservationUnknownAndNeverAutoResends() {
        val first = draft()
        ledger().beginDispatch(first)
        assertTrue("a lost reply is recorded as Unknown", PendingSendRecovery(ledger()).linkDropped(first))

        val next = PendingSendRecovery(ledger())
        assertTrue(next.pending().contains(first.ledgerKey))
        assertEquals(DeliveryResult.Unknown, ledger().outcome(first.ledgerKey))
        assertFalse("Unknown is not a retryable outcome", ledger().mayRetry(first.ledgerKey))
        assertEquals(
            SendProblem.AlreadyPending,
            (ledger().beginDispatch(draft(run = "run-9", approval = "ap-9")) as SendLedger.DispatchBegin.Refused).problem,
        )
    }

    @Test
    fun onlyAFreshReadCanSettleTheLinkDropAndItNeverSends() {
        val first = draft()
        ledger().beginDispatch(first)
        PendingSendRecovery(ledger()).linkDropped(first)
        val recovery = PendingSendRecovery(ledger())

        // The box still holds the words and there is no new outgoing bubble: this screen proves NotSent, the only
        // outcome a retry may use.
        val notSent = recovery.settleFromScreen(
            first.ledgerKey,
            before = chat(),
            after = chat(body = "你好"),
            approved = first,
        )
        assertEquals(DeliveryResult.NotSent, notSent)
        assertTrue(ledger().mayRetry(first.ledgerKey))

        // The same reservation with the box cleared but no new bubble proves nothing; it stays Unknown, not Delivered.
        val second = draft(approval = "ap-2", body = "晚安")
        ledger().beginDispatch(second)
        PendingSendRecovery(ledger()).linkDropped(second)
        assertEquals(
            DeliveryResult.Unknown,
            PendingSendRecovery(ledger()).settleFromScreen(
                second.ledgerKey,
                before = chat(body = "晚安"),
                after = chat(body = ""),
                approved = second,
            ),
        )
        assertEquals(DeliveryResult.Unknown, ledger().outcome(second.ledgerKey))
        assertFalse(ledger().mayRetry(second.ledgerKey))
    }

    @Test
    fun aReservationKeepsItsOriginAcrossProcessDeath() {
        val first = draft()
        assertTrue(ledger().approvalSnapshot(first, ApprovalOrigin.Owner))
        assertEquals(ApprovalOrigin.Owner, ledger().originOf(first.ledgerKey))
        // The approving record is not a physical reservation: it is still safe to ask the owner again.
        assertTrue(ledger().beginDispatch(first, ApprovalOrigin.Owner) is SendLedger.DispatchBegin.Recorded)
        assertEquals(ApprovalOrigin.Owner, ledger().originOf(first.ledgerKey))
    }
}
