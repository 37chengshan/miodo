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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The WeChat evidence path, on a recorded-shape chat page: title at the top, input and Send at the bottom.
 *
 * The proof is the production `DraftSendGuard` and the production `ConversationReader`; a fixture that only the
 * test agrees with would not tell us whether a real WeChat page could send.
 */
class WeChatConversationTest {

    private val pkg = WeChatConversation.PACKAGE
    private val now = 1_700_000_000_000L

    private fun element(ref: String, role: ElementRole, label: String? = null, value: String? = null, bounds: Bounds) =
        Element(
            ref = ref, role = role, label = label, value = value, pkg = pkg, windowId = 10, bounds = bounds,
            displayId = 4,
        )

    /** A chat page whose title and draft are readable; `empty` is the vivo tree-empty shape. */
    private fun chat(
        title: String = "妈妈",
        body: String? = "明天见",
        titleRef: String = "title",
        empty: Boolean = false,
        extraTitle: String? = null,
    ): Observation {
        val elements = if (empty) buildList {
            add(element("send", ElementRole.BUTTON, "发送", bounds = Bounds(900, 2200, 1000, 2300)))
        } else buildList {
            add(element(titleRef, ElementRole.TEXT, title, bounds = Bounds(300, 80, 800, 160)))
            extraTitle?.let { add(element("title-2", ElementRole.TEXT, it, bounds = Bounds(300, 180, 800, 260))) }
            body?.let { add(element("box", ElementRole.EDIT_TEXT, value = it, bounds = Bounds(100, 2200, 800, 2300))) }
            add(element("send", ElementRole.BUTTON, "发送", bounds = Bounds(900, 2200, 1000, 2300)))
        }
        return Observation(
            taskId = "run-1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
            incarnation = "inc", displayId = 4,
            windows = listOf(
                Window(pkg, WindowType.APPLICATION, activity = "com.tencent.mm.ui.chatting.ChattingUI",
                    windowId = 10, displayId = 4),
            ),
            elements = elements,
        )
    }

    private fun sendTap() = ActionRequest(
        actionId = "a-send", toolCallId = "c-send", observationGeneration = 1,
        target = ActionTarget("send", pkg, 10, WindowType.APPLICATION, ElementRole.BUTTON, "发送", displayId = 4),
        params = ActionParams.Tap, deadline = 0L,
    )

    private fun approval(recipient: String = "妈妈", body: String = "明天见") = Approval(
        approvalId = "ap-1", taskId = "run-1", epoch = 1L, ttl = now + 60_000, action = sendTap(),
        targetDigest = TargetDigest(pkg, 10, "send", ElementRole.BUTTON, "发送", "digest-of-send", 4),
        effectDigest = EffectDigests.compute(recipient, body), authResult = AuthResult.SUCCESS,
        requiresHumanConfirmation = true, observedGeneration = 1,
    )

    private fun guard(drafts: SendDraftBook) = SendWiring.guard(
        drafts,
        SendWiring.SendGuardOptions(
            handsOff = { false },
            conversations = ConversationReader { WeChatConversation.read(it) },
            ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
            requireProvenConversation = true,
        ),
    )

    @Test
    fun aChatPageProvesItsTitleAndDraft() {
        val read = WeChatConversation.read(chat())
        assertTrue("a title + input page is a readable conversation", read is ConversationRead.Found)
        assertEquals(
            ConversationRef(pkg, "com.tencent.mm.ui.chatting.ChattingUI", "wechat-title:妈妈"),
            (read as ConversationRead.Found).ref,
        )
        assertEquals("the title element is the card's ref", "title", WeChatConversation.titleElement(chat())?.ref)
    }

    @Test
    fun aTitleOnlyReadRemainsTheWeakPathAndNeverGetsAVersionedRoute() {
        val read = WeChatConversation.readWeakTitle(chat())
        assertTrue(read is ConversationRead.Found)
        assertEquals(
            "the visible title keeps the weak route for display only",
            "wechat-title:妈妈",
            (read as ConversationRead.Found).ref.route,
        )
        assertTrue(
            "a visible title is not a strong identity",
            WeChatConversation.read(chat()) is ConversationRead.Found,
        )
        assertFalse((WeChatConversation.read(chat()) as ConversationRead.Found).ref.route.startsWith("wechat-id:v1:"))
    }

    @Test
    fun theProductionGuardPassesTheSameTitleAndDraft() {
        val drafts = SendDraftBook().also { it.begin("run-1") }
        val screen = chat().copy(channel = "ocr")
        assertNull(guard(drafts).onApprovalSnapshot(sendTap(), screen, approval()))
        val ticket = drafts.current()
        assertNotNull(ticket)
        assertEquals("the title element is bound for the dispatch re-read", "title", ticket?.recipientRef)
        assertEquals("wechat-title:妈妈", ticket?.conversation?.route)
        assertNull("the same page still proves the approved words", guard(drafts).check(sendTap(), screen, approval()))
    }

    @Test
    fun anotherTitleBeforeTheTapIsRefusedAsAnotherConversation() {
        val drafts = SendDraftBook().also { it.begin("run-1") }
        assertNull(guard(drafts).onApprovalSnapshot(sendTap(), chat(), approval()))
        val problem = guard(drafts).check(sendTap(), chat(title = "爸爸").copy(channel = "ocr"), approval())
        assertEquals(SendProblem.WrongConversation, problem)
    }

    @Test
    fun aTitleThatIsNotTheCardRecipientNeverBecomesACard() {
        val drafts = SendDraftBook().also { it.begin("run-1") }
        val problem = guard(drafts).onApprovalSnapshot(sendTap(), chat(title = "爸爸").copy(channel = "ocr"), approval(recipient = "妈妈"))
        assertEquals(SendProblem.WrongConversation, problem)
        assertNull("nothing was approved", drafts.current())
    }

    @Test
    fun anEmptyWeChatTreeRefusesWithItsOwnSetting() {
        val drafts = SendDraftBook().also { it.begin("run-1") }
        val problem = guard(drafts).onApprovalSnapshot(sendTap(), chat(empty = true).copy(channel = "ocr"), approval())
        assertEquals(SendProblem.WeChatUnreadable, problem)
        assertNull("an empty page never becomes a send", drafts.current())
    }

    @Test
    fun twoTitlesOnOnePageAreAmbiguous() {
        val read = WeChatConversation.read(chat(extraTitle = "文件传输助手"))
        assertEquals(ConversationRead.Ambiguous, read)
    }

    @Test
    fun theCrossAppStageRequiresThePlannedPersonAsTheTitle() {
        val plan = dev.pocketagent.agent.AgentPlan(
            title = "t", app = "微信", pkg = pkg, to = "妈妈", body = "", steps = emptyList(),
            subtasks = listOf(
                dev.pocketagent.agent.Subtask("read", "A", "com.example.other", produces = dev.pocketagent.agent.SlotName("text")),
                dev.pocketagent.agent.Subtask(
                    "write", "微信", pkg,
                    needs = listOf(dev.pocketagent.agent.SlotNeed(dev.pocketagent.agent.SlotName("text"), dev.pocketagent.agent.SlotShape.TEXT)),
                ),
            ),
        )
        val composed = ComposedDraft("妈妈", "明天见", setOf(dev.pocketagent.agent.SlotName("text")))
        val reader = ConversationReader { WeChatConversation.read(it) }
        val good = CrossAppSendStage.decide(plan, composed, chat(), conversations = reader)
        assertEquals(CrossAppSendStage.Decision.Go(pkg, (WeChatConversation.read(chat()) as ConversationRead.Found).ref), good)
        val bad = CrossAppSendStage.decide(plan, composed, chat(title = "爸爸"), conversations = reader)
        assertEquals("recipient_on_screen", (bad as CrossAppSendStage.Decision.Refuse).why)
    }
}
