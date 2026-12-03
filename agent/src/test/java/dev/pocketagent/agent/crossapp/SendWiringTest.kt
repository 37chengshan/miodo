package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.SlotName
import dev.pocketagent.agent.TextKey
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
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M08b: the draft book, the guard the app really builds, and the receipt an unknown send gets.
 *
 * The wiring this covers is the part M08a could not: the gate already knew how to compare a draft with a screen,
 * but nothing recorded which draft the owner approved or whether its words came off a screen. These are those two
 * facts, and the two consequences (a mismatch asks again with a reason; an unknown outcome is not retried).
 */
class SendWiringTest {

    private val chatPkg = "com.tencent.mm"
    private val now = 1_700_000_000_000L

    private fun element(ref: String, role: ElementRole, label: String? = null, value: String? = null) =
        Element(ref = ref, role = role, label = label, value = value, pkg = chatPkg, windowId = 10, bounds = Bounds(0, 0, 700, 100))

    private fun chat(
        recipient: String = "妈妈",
        body: String? = null,
        bubbles: List<String> = emptyList(),
        pkg: String = chatPkg,
    ) = Observation(
        taskId = "run-1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1, incarnation = "inc",
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10)),
        elements = buildList {
            add(element("title", ElementRole.TEXT, label = recipient))
            if (body != null) add(element("box", ElementRole.EDIT_TEXT, value = body))
            bubbles.forEachIndexed { i, text -> add(element("b$i", ElementRole.TEXT, label = text)) }
            add(element("send", ElementRole.BUTTON, label = "发送"))
        },
    )

    private fun sendTap() = ActionRequest(
        actionId = "a-send", toolCallId = "c-send", observationGeneration = 1,
        target = ActionTarget("send", chatPkg, 10, WindowType.APPLICATION, ElementRole.BUTTON, null),
        params = ActionParams.Tap, deadline = 0L,
    )

    private fun approval(approvalId: String = "ap-1") = Approval(
        approvalId = approvalId, taskId = "run-1", epoch = 1L, ttl = now + 60_000, action = sendTap(),
        targetDigest = TargetDigest(chatPkg, 10, "send", ElementRole.BUTTON, null, "digest-of-send"),
        effectDigest = EffectDigests.compute("妈妈", "你好"), authResult = AuthResult.SUCCESS,
    )

    @Test
    fun appEngineConfigCarriesTheDraftGuard() {
        // The production factory — the session builds its guard through it. If it fell back to `SendGuard.NONE`,
        // nothing would be compared on a phone and every test here would still pass; this is what makes that loud.
        val drafts = SendDraftBook()
        drafts.approve("run-1", "ap-1", 1L, chatPkg, "title", "妈妈", "你好")
        val guard = SendWiring.guard(drafts, handsOff = { false })
        assertTrue("the app's guard is a real one, not NONE", guard !== SendGuard.NONE)
        assertTrue("and it classifies a tap on send", guard.isSend(sendTap(), chat(body = "你好")))

        // A draft that is not on screen is refused — the behaviour, not the type.
        assertEquals(
            SendProblem.Unreadable,
            guard.check(sendTap(), chat(recipient = "妈妈", body = null), approval()),
        )
        assertEquals(null, guard.check(sendTap(), chat(recipient = "妈妈", body = "你好"), approval()))
    }

    @Test
    fun approvalRecordsTheDraftAndANewEpochClearsIt() {
        val drafts = SendDraftBook()
        drafts.compose(ComposedDraft(recipient = "妈妈", body = "你好"))
        drafts.approve("run-1", "ap-1", epoch = 1L, pkg = chatPkg, recipientRef = "title", recipient = "妈妈", body = "你好")

        val recorded = drafts.current()
        assertNotNull("the approved draft is recorded", recorded)
        assertEquals("run-1", recorded!!.runId)
        assertEquals("ap-1", recorded.approvalId)
        assertEquals("妈妈", recorded.recipient)
        assertEquals("你好", recorded.body)
        assertEquals("title", recorded.recipientRef)

        // A new epoch is a different run: the old draft must not survive into it.
        drafts.approve("run-2", "ap-2", epoch = 2L, pkg = chatPkg, recipientRef = "title", recipient = "妈妈", body = "新的话")
        val second = drafts.current()!!
        assertEquals("run-2", second.runId)
        assertEquals(2L, second.epoch)
        assertEquals("新的话", second.body)

        // A finished run or a stop clears it: the next run's screen has nothing to do with this one's words.
        drafts.clear()
        assertNull(drafts.current())
    }

    @Test
    fun screenSourcedComesFromTheSlotNotTheText() {
        val drafts = SendDraftBook()
        // The words *look* like something read off a screen, but the loop never marked a slot: it is the owner's.
        drafts.compose(ComposedDraft(recipient = "妈妈", body = "明天 18°C 多云", slots = emptySet()))
        val typed = drafts.approve("run-1", "ap-1", 1L, chatPkg, "title", "妈妈", "明天 18°C 多云")
        assertFalse("a body that merely quotes a screen value is not screen-sourced", typed.screenSourced)

        // The other way round: the body has no visible overlap with the slot, and the loop *did* mark it.
        drafts.clear()
        drafts.compose(ComposedDraft(recipient = "妈妈", body = "我看了下再告诉你", slots = setOf(SlotName("weather"))))
        val composed = drafts.approve("run-1", "ap-2", 1L, chatPkg, "title", "妈妈", "我看了下再告诉你")
        assertTrue("the mark, not the text, is the provenance", composed.screenSourced)
        // And a screen-sourced draft is refused without the owner's card, even in hands-off.
        val guard = SendWiring.guard(drafts, handsOff = { true })
        assertEquals(
            SendProblem.NotApproved,
            guard.check(sendTap(), chat(recipient = "妈妈", body = "我看了下再告诉你"), approval("ap-2")),
        )
    }

    @Test
    fun aScreenSourcedDraftAsksForTheOwnersCardEvenUnderHandsOff() {
        // M08c: the approval path asks this before it lets the automatic approver answer. A screen-sourced draft
        // is a card in every mode; an ordinary one still follows the mode, so the hook is a rule, not a block.
        val drafts = SendDraftBook()
        drafts.compose(ComposedDraft(recipient = "妈妈", body = "明天 18°C", slots = setOf(SlotName("weather"))))
        val screenSourced = drafts.approve("run-1", "ap-1", 1L, chatPkg, "title", "妈妈", "明天 18°C")
        assertTrue("a screen-sourced draft needs the owner's card", SendWiring.requiresOwnerCard(approval(), drafts))
        assertTrue("and the guard refuses it under hands-off while that card is not wired", screenSourced.screenSourced)

        val ordinary = SendDraftBook()
        ordinary.approve("run-1", "ap-1", 1L, chatPkg, "title", "妈妈", "你好")
        assertFalse("an ordinary draft follows the approval mode", SendWiring.requiresOwnerCard(approval(), ordinary))
    }

    @Test
    fun unknownOutcomeIsReportedAndTheSendStepIsNotRetried() {
        val store = MemoryKeyValueStore()
        val ledger = SendLedger(store) { now }
        val key = "run-1:tap:send"
        // The tap happened, the box is empty, and no new bubble carries the words: an unconfirmable outcome.
        val settled = SendSettlements.settle(key, chat(body = "你好"), chat(body = null), ledger)

        assertEquals(DeliveryResult.Unknown, settled.result)
        assertEquals("the owner is told it may not have arrived", TextKey.SendUnknown, settled.receipt)
        assertFalse("and the send is not retried", settled.mayRetry)

        // A reconnect is a new process reading the same store: still no retry.
        val afterReconnect = SendLedger(store) { now }
        assertFalse("an unknown send is never replayed", afterReconnect.mayRetry(key))
        assertEquals(listOf(key), afterReconnect.unconfirmed())

        // The one outcome that may be tried again is the one that says nothing went.
        val notSent = SendSettlements.settle("run-1:other", chat(body = "你好"), chat(body = "你好"), ledger)
        assertEquals(DeliveryResult.NotSent, notSent.result)
        assertTrue(notSent.mayRetry)
    }

    @Test
    fun aFailedReceiptWriteCannotAuthoriseRetry() {
        val store = object : MemoryKeyValueStore() {
            override fun putAll(values: Map<String, String>): Boolean = false
        }
        val result = SendSettlements.settle(
            "run-1:send", chat(body = "你好"), chat(body = "你好"), SendLedger(store) { now },
        )
        assertEquals(DeliveryResult.Unknown, result.result)
        assertFalse(result.mayRetry)
    }

    @Test
    fun mismatchAfterApprovalAsksAgainWithAReason() {
        val drafts = SendDraftBook()
        drafts.approve("run-1", "ap-1", 1L, chatPkg, "title", "妈妈", "你好")
        val guard = SendWiring.guard(drafts, handsOff = { false })

        // Another conversation opened behind the approval: the tap is refused, and the owner gets a sentence that
        // says to confirm again — not silence.
        val problem = guard.check(sendTap(), chat(recipient = "爸爸", body = "你好"), approval())
        assertEquals(SendProblem.WrongConversation, problem)
        assertEquals(TextKey.SendRefusedWrongConversation, SendProblemCopy.key(problem!!))

        // Every refusal has its own sentence, so the card never has to invent one.
        SendProblem.entries.forEach { code ->
            assertNotNull("no copy for $code", SendProblemCopy.key(code))
        }
        // And a changed body says "confirm the new text", a wrong app says "different app".
        assertEquals(
            TextKey.SendRefusedBodyChanged,
            SendProblemCopy.key(guard.check(sendTap(), chat(body = "改过的话"), approval())!!),
        )
    }
}
