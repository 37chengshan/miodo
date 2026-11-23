package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.SlotName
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G3a safety: a planner that now sees the conversation must not make "再试一次" send twice.
 *
 * The whole point of the duplicate-send guard is that it does not depend on the model's memory of the conversation.
 * With history in the prompt, "现在再试一次" is finally *understood* — it names the message the owner already had
 * approved — and the model can produce exactly the same draft again in 完全放手 (hands-off) mode. That must still be
 * refused by the durable ledger rather than by the model's restraint.
 *
 * This is the existing guard replayed against the shape the new history makes likely, not a second guard.
 */
class HistoryDoesNotResendTest {

    private val pkg = "com.tencent.mm"
    private val now = 1_700_000_000_000L
    private val store = MemoryKeyValueStore()

    private fun ledger() = SendLedger(store, { now })

    private fun approved(runId: String = "run-1", approvalId: String? = "ap-1", body: String = "今晚晚点回家"): ApprovedSend =
        ApprovedSend(
            runId = runId, approvalId = approvalId, epoch = 1L, pkg = pkg, recipientRef = null,
            recipient = "妈妈", body = body, screenSourced = false,
            conversation = ConversationRef(pkg, null, "chat-42"),
        )

    private fun sendTap() = ActionRequest(
        actionId = "a-send", toolCallId = "c-send", observationGeneration = 1,
        target = ActionTarget("send", pkg, 10, WindowType.APPLICATION, ElementRole.BUTTON, null),
        params = ActionParams.Tap, deadline = 0L,
    )

    private fun approval(approvalId: String = "ap-1") = Approval(
        approvalId = approvalId, taskId = "run-1", epoch = 1L, ttl = now + 60_000, action = sendTap(),
        targetDigest = TargetDigest(pkg, 10, "send", ElementRole.BUTTON, null, "digest-of-send"),
        effectDigest = EffectDigests.compute("妈妈", "今晚晚点回家"), authResult = AuthResult.SUCCESS,
        requiresHumanConfirmation = false,
    )

    private fun screen(taskId: String = "run-1") = Observation(
        taskId = taskId, epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1, incarnation = "inc",
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10)),
        elements = listOf(
            // The app's own route marker, read by the default (ref-based) ConversationReader — the same shape
            // SendLedgerTest uses, so this test proves the guard, not the reader.
            Element("conv:chat-42", ElementRole.TEXT, label = "妈妈", pkg = pkg, windowId = 10, bounds = Bounds(0, 0, 700, 80)),
            Element("input", ElementRole.EDIT_TEXT, label = null, value = "今晚晚点回家", pkg = pkg, windowId = 10, bounds = Bounds(0, 90, 700, 160)),
            Element("send", ElementRole.BUTTON, label = "发送", pkg = pkg, windowId = 10, bounds = Bounds(0, 170, 700, 230), actionable = true),
        ),
    )

    @Test
    fun aSecondTryAfterAnUnconfirmedSendIsRefusedByTheLedger() {
        // The first attempt was approved and dispatched; its outcome never came back (the ledger keeps it pending).
        val first = approved()
        assertTrue(ledger().beginDispatch(first) is SendLedger.DispatchBegin.Recorded)

        // "现在再试一次", now with a conversation the model can read, produces the same draft under a new approval.
        val draft = approved(runId = "run-2", approvalId = "ap-2")
        val guard = DraftSendGuard(approved = { draft }, ledger = ledger(), ownerAuth = OwnerAuth { ApprovalOrigin.Owner })

        assertEquals(
            "the guard, not the model, is what stops the repeat",
            SendProblem.AlreadyPending,
            guard.check(sendTap(), screen(taskId = "run-2"), approval("ap-2")),
        )
    }

    @Test
    fun historyDoesNotChangeWhatTheGuardReads() {
        // The guard's inputs are the draft and the *current* screen; nothing about a replayed conversation takes
        // part. Proving that keeps a future edit from threading history into the send decision.
        val draft = approved(body = "别的内容")
        val guard = DraftSendGuard(approved = { draft }, ledger = ledger(), ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        assertEquals(
            "a different body is a different message, so the old record is not what stops it",
            SendProblem.BodyChanged,
            guard.check(sendTap(), screen(), approval()),
        )
    }
}
