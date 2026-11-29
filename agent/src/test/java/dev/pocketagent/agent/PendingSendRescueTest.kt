package dev.pocketagent.agent

import dev.pocketagent.agent.crossapp.ApprovedSend
import dev.pocketagent.agent.crossapp.BubbleReader
import dev.pocketagent.agent.crossapp.ConversationRef
import dev.pocketagent.agent.crossapp.DeliveryResult
import dev.pocketagent.agent.crossapp.PendingSendRecovery
import dev.pocketagent.agent.crossapp.SendLedger
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 through the object the session actually holds: a reserved tap the screen could not settle, then the returning
 * screen. The ledger is real and the observations are this app's own shapes; `PendingSendRescue` has no send method,
 * which is the rule the class exists to make checkable.
 */
class PendingSendRescueTest {
    private val pkg = "com.tencent.mm"
    private val now = 1_700_000_000_000L
    private val store = MemoryKeyValueStore()

    private fun ledger() = SendLedger(store, { now })

    private fun element(ref: String, role: ElementRole, label: String? = null, value: String? = null) =
        Element(ref = ref, role = role, label = label, value = value, pkg = pkg, windowId = 10, bounds = Bounds(0, 0, 700, 100))

    private fun chat(
        body: String? = "你好",
        bubbles: List<Pair<String, String>> = emptyList(),
        route: String = "chat-42",
    ) = Observation(
        taskId = "run-1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1, incarnation = "inc",
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10)),
        elements = buildList {
            add(element("conv:$route", ElementRole.TEXT, label = "妈妈"))
            if (body != null) add(element("box", ElementRole.EDIT_TEXT, value = body))
            bubbles.forEach { (ref, text) -> add(element(ref, ElementRole.TEXT, label = text)) }
            add(element("send", ElementRole.BUTTON, label = "发送"))
        },
    )

    private fun draft(body: String = "你好", approval: String = "ap-1") = ApprovedSend(
        runId = "run-1", approvalId = approval, epoch = 1L, pkg = pkg,
        recipientRef = null, recipient = "妈妈", body = body,
        conversation = ConversationRef(pkg, null, "chat-42"),
    )

    private fun rescue() = PendingSendRescue(PendingSendRecovery(ledger()), BubbleReader.ByRef)

    @Test
    fun anOutgoingBubbleOnTheReturningScreenSettlesTheReservation() {
        val send = draft()
        ledger().beginDispatch(send)
        val watch = rescue()
        watch.noteUnknown(send.ledgerKey, chat(bubbles = listOf("out:1" to "你好")), send)
        assertNotNull("the attempt is remembered", watch.attempt)

        val result = watch.settleFromReturningScreen(
            chat(body = "", bubbles = listOf("out:1" to "你好", "out:2" to "你好")),
        )
        assertEquals(DeliveryResult.Delivered, result)
        assertNull("a settled attempt is no longer watched", watch.attempt)
        assertEquals(DeliveryResult.Delivered, ledger().outcome(send.ledgerKey))
    }

    @Test
    fun theSameWordsStillInTheBoxProveNotSent() {
        val send = draft(body = "晚安", approval = "ap-2")
        ledger().beginDispatch(send)
        val watch = rescue()
        watch.noteUnknown(send.ledgerKey, chat(body = "晚安"), send)
        val result = watch.settleFromReturningScreen(chat(body = "晚安"))
        assertEquals(DeliveryResult.NotSent, result)
        assertTrue("the one outcome a retry may use", ledger().mayRetry(send.ledgerKey))
    }

    @Test
    fun aScreenThatProvesNothingLeavesTheReservationBlocking() {
        val send = draft(body = "晚安", approval = "ap-3")
        ledger().beginDispatch(send)
        val watch = rescue()
        watch.noteUnknown(send.ledgerKey, chat(body = "晚安"), send)
        val result = watch.settleFromReturningScreen(chat(body = ""))
        assertEquals(DeliveryResult.Unknown, result)
        assertTrue("the reservation stays watched for the next read", watch.attempt != null)
        assertEquals(DeliveryResult.Unknown, ledger().outcome(send.ledgerKey))
        assertFalse("Unknown is not a retry", ledger().mayRetry(send.ledgerKey))
    }

    @Test
    fun withNothingRememberedTheReturningScreenChangesNothing() {
        assertNull(rescue().settleFromReturningScreen(chat()))
    }
}
