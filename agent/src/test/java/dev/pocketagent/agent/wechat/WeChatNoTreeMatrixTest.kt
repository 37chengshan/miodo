package dev.pocketagent.agent.wechat

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.SlotName
import dev.pocketagent.agent.SlotNeed
import dev.pocketagent.agent.SlotShape
import dev.pocketagent.agent.Subtask
import dev.pocketagent.agent.crossapp.ApprovalOrigin
import dev.pocketagent.agent.crossapp.ApprovedSend
import dev.pocketagent.agent.crossapp.BubbleReader
import dev.pocketagent.agent.crossapp.ComposedDraft
import dev.pocketagent.agent.crossapp.ConversationRead
import dev.pocketagent.agent.crossapp.ConversationReader
import dev.pocketagent.agent.crossapp.ConversationRef
import dev.pocketagent.agent.crossapp.CrossAppSendStage
import dev.pocketagent.agent.crossapp.DeliveryResult
import dev.pocketagent.agent.crossapp.DraftSendGuard
import dev.pocketagent.agent.crossapp.OwnerAuth
import dev.pocketagent.agent.crossapp.SendDraftBook
import dev.pocketagent.agent.crossapp.SendEvidence
import dev.pocketagent.agent.crossapp.WeChatConversation
import dev.pocketagent.agent.mika.OcrObservation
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
import dev.pocketagent.engine.SensitivityRules
import dev.pocketagent.m0c.display.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5: the no-tree WeChat matrix through the production OCR, conversation-proof, send-guard and classifier seams.
 *
 * The fake is a picture of a chat page: title, inbound/outbound bubbles, a wrapped draft and a send label. No
 * accessibility nodes exist anywhere in the fixture, so every fact below comes from the pixels.
 */
class WeChatNoTreeMatrixTest {

    private val pkg = "com.tencent.mm"
    private val smsPkg = "com.google.android.apps.messaging"
    private val now = 1_700_000_000_000L

    private data class Msg(val text: String, val outgoing: Boolean, val y: Int = 0)

    private fun page(
        title: String = "妈妈",
        draft: List<String> = listOf("明天见"),
        messages: List<Msg> = emptyList(),
        extraTitle: String? = null,
        width: Int = 1080,
        height: Int = 2400,
        pkgName: String = pkg,
    ): Observation {
        val lines = mutableListOf<OcrLine>()
        val titleLeft = width / 4
        val titleRight = width * 3 / 4
        lines += OcrLine(title, listOf(titleLeft, 80, titleRight, 160))
        extraTitle?.let { lines += OcrLine(it, listOf(titleLeft, 180, titleRight, 260)) }
        messages.forEachIndexed { i, msg ->
            val top = msg.y.takeIf { it > 0 } ?: (300 + i * 180)
            val bounds = if (msg.outgoing) {
                listOf(width * 55 / 100, top, width - 40, top + 100)
            } else {
                listOf(40, top, width / 2, top + 100)
            }
            lines += OcrLine(msg.text, bounds)
        }
        draft.forEachIndexed { i, text ->
            val top = height - 220 + i * 60
            lines += OcrLine(text, listOf(100, top, width - 180, top + 50))
        }
        lines += OcrLine("发送", listOf(width - 150, height - 220, width - 40, height - 160))
        return OcrObservation.from(
            Observation(
                taskId = "run-1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
                incarnation = "inc", displayId = 4,
                windows = listOf(Window(pkgName, WindowType.APPLICATION, windowId = 10, displayId = 4)),
                elements = emptyList(),
            ),
            Window(pkgName, WindowType.APPLICATION, windowId = 10, displayId = 4),
            lines,
        )
    }

    private fun sendTap(pkgName: String = pkg) = ActionRequest(
        actionId = "a", toolCallId = "c", observationGeneration = 1,
        target = ActionTarget("send", pkgName, 10, WindowType.APPLICATION, ElementRole.TEXT, "发送", displayId = 4),
        params = ActionParams.TapAt(1000, 2200), deadline = 0L,
    )

    private fun approval(recipient: String = "妈妈", body: String = "明天见", pkgName: String = pkg) = Approval(
        approvalId = "ap-1", taskId = "run-1", epoch = 1L, ttl = now + 60_000, action = sendTap(pkgName),
        targetDigest = TargetDigest(pkgName, 10, "send", ElementRole.TEXT, "发送", "digest", 4),
        effectDigest = EffectDigests.compute(recipient, body), authResult = AuthResult.SUCCESS,
        requiresHumanConfirmation = true,
    )

    private fun approved(body: String = "明天见", recipient: String = "妈妈", pkgName: String = pkg) = ApprovedSend(
        runId = "run-1", approvalId = "ap-1", epoch = 1L, pkg = pkgName,
        recipientRef = "ocr:title", recipient = recipient, body = body, screenSourced = true,
        conversation = ConversationRef(pkgName, null, "wechat-title:$recipient"),
    )

    private fun guard(drafts: SendDraftBook, ledger: dev.pocketagent.agent.crossapp.SendLedger? = null) = DraftSendGuard(
        approved = { drafts.current() },
        conversations = ConversationReader { WeChatConversation.read(it) },
        bubbles = BubbleReader.byEvidence { it.chatEvidence },
        ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
        ledger = ledger,
        record = { drafts.recordTicket(it) },
    )

    @Test
    fun aClearedBoxAloneIsNotASendReceipt() {
        val before = page(messages = listOf(Msg("在吗", false)))
        val after = page(draft = emptyList(), messages = listOf(Msg("在吗", false)))
        assertEquals(
            "an empty box proves nothing without a new outgoing bubble",
            DeliveryResult.Unknown,
            SendEvidence.classifyPostSend(
                before, after, approved(),
                bubbles = BubbleReader.byEvidence { it.chatEvidence },
                conversations = ConversationReader { WeChatConversation.read(it) },
            ),
        )
        assertFalse(SendEvidence.classifyPostSend(before, after, approved(), bubbles = BubbleReader.byEvidence { it.chatEvidence }) == DeliveryResult.Delivered)
    }

    @Test
    fun aNewOutgoingBubblePlusAClearedBoxIsDelivery() {
        val before = page(messages = listOf(Msg("在吗", false)))
        val after = page(draft = emptyList(), messages = listOf(Msg("在吗", false), Msg("明天见", true, 700)))
        assertEquals(
            DeliveryResult.Delivered,
            SendEvidence.classifyPostSend(
                before, after, approved(),
                bubbles = BubbleReader.byEvidence { it.chatEvidence },
                conversations = ConversationReader { WeChatConversation.read(it) },
            ),
        )
    }

    @Test
    fun aDuplicateMessageDoesNotTurnIntoAnExtraReceipt() {
        val before = page(messages = listOf(Msg("在吗", false)))
        val after = page(draft = emptyList(), messages = listOf(
            Msg("在吗", false), Msg("明天见", true, 700), Msg("明天见", true, 880),
        ))
        val result = SendEvidence.classifyPostSend(
            before, after, approved(),
            bubbles = BubbleReader.byEvidence { it.chatEvidence },
            conversations = ConversationReader { WeChatConversation.read(it) },
        )
        assertEquals("delivery is a set of one, not a replay count", DeliveryResult.Delivered, result)
        assertFalse("two copies must never become a second send", result == DeliveryResult.NotSent)
    }

    @Test
    fun aLongWrappedDraftIsOneBodyAndSurvivesAKeyboardMove() {
        val page = page(draft = listOf("这是很长的一段", "跨了两行的草稿"))
        assertEquals("这是很长的一段跨了两行的草稿", dev.pocketagent.engine.ObservationFacts.body(page, pkg))
        assertTrue(WeChatConversation.read(page) is ConversationRead.Found)
        assertTrue(WeChatConversation.sendable(page))
        val moved = page.copy(elements = page.elements.map { e ->
            if (e.role == ElementRole.EDIT_TEXT || e.ref.startsWith("ocr:") && e.bounds.top > 2100) {
                e.copy(bounds = Bounds(e.bounds.left, e.bounds.top - 200, e.bounds.right, e.bounds.bottom - 200))
            } else e
        })
        assertEquals("这是很长的一段跨了两行的草稿", dev.pocketagent.engine.ObservationFacts.body(moved, pkg))
        assertTrue(WeChatConversation.read(moved) is ConversationRead.Found)
    }

    @Test
    fun multilineChineseAndMixedCjkAsciiDraftsDeliverCleanlyWithoutUnknownLock() {
        // C6a: 2-line Chinese draft vs 2-line outgoing bubble must match as Delivered.
        val before2LineChinese = page(draft = listOf("请帮我把明天上午九点的", "会议改到十点半"))
        val after2LineChinese = OcrObservation.from(
            Observation(
                taskId = "run-1", epoch = 1L, capturedAt = now, generation = 2, contentVersion = 2,
                incarnation = "inc", displayId = 4,
                windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)),
                elements = emptyList(),
            ),
            Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4),
            listOf(
                OcrLine("妈妈", listOf(270, 80, 810, 160)),
                OcrLine("请帮我把明天上午九点的", listOf(320, 600, 1040, 650)),
                OcrLine("会议改到十点半", listOf(320, 665, 860, 715)),
                OcrLine("发送", listOf(930, 2180, 1040, 2240)),
            ),
        )
        assertEquals(
            DeliveryResult.Delivered,
            SendEvidence.classifyPostSend(
                before2LineChinese,
                after2LineChinese,
                approved(body = "请帮我把明天上午九点的会议改到十点半"),
                bubbles = BubbleReader.byEvidence { it.chatEvidence },
                conversations = ConversationReader { WeChatConversation.read(it) },
            ),
        )

        // C6b: CJK + ASCII mixed wrap with different line-break positions must match as Delivered.
        val beforeMixed = page(draft = listOf("请帮我把明天上午九点的API", "评审改到3点"))
        val afterMixed = OcrObservation.from(
            Observation(
                taskId = "run-1", epoch = 1L, capturedAt = now, generation = 2, contentVersion = 2,
                incarnation = "inc", displayId = 4,
                windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)),
                elements = emptyList(),
            ),
            Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4),
            listOf(
                OcrLine("妈妈", listOf(270, 80, 810, 160)),
                OcrLine("请帮我把明天上午九点的", listOf(320, 600, 1040, 650)),
                OcrLine("API评审改到3点", listOf(320, 665, 920, 715)),
                OcrLine("发送", listOf(930, 2180, 1040, 2240)),
            ),
        )
        assertEquals(
            DeliveryResult.Delivered,
            SendEvidence.classifyPostSend(
                beforeMixed,
                afterMixed,
                approved(body = "请帮我把明天上午九点的API评审改到3点"),
                bubbles = BubbleReader.byEvidence { it.chatEvidence },
                conversations = ConversationReader { WeChatConversation.read(it) },
            ),
        )
    }

    @Test
    fun twoTitleRowsEvenWithTheSameWordsAreAmbiguous() {
        val observation = page(extraTitle = "妈妈")
        assertEquals(ConversationRead.Ambiguous, WeChatConversation.read(observation))
        val drafts = SendDraftBook().also { it.begin("run-1") }
        assertEquals(
            SendProblem.AmbiguousConversation,
            guard(drafts).onApprovalSnapshot(sendTap(), observation, approval()),
        )
        assertNull(drafts.current())
    }

    @Test
    fun aTitleOnlySmsPageNeverBecomesACard() {
        // The same shape without the app's route: title alone is not an identity, and SMS has no WeChat adapter.
        val sms = page(title = "妈妈", pkgName = smsPkg)
        val drafts = SendDraftBook().also { it.begin("run-1") }
        assertEquals(
            SendProblem.Unreadable,
            DraftSendGuard(
                approved = { approved(pkgName = smsPkg) },
                conversations = ConversationReader.ByRef,
                ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
            ).onApprovalSnapshot(sendTap(smsPkg), sms, approval(pkgName = smsPkg)),
        )
        assertNull(drafts.current())
    }

    @Test
    fun theCardBindsTheOcrTitleAndRefusesADifferentOne() {
        val drafts = SendDraftBook().also { it.begin("run-1") }
        assertNull(guard(drafts).onApprovalSnapshot(sendTap(), page(), approval()))
        assertEquals("ocr:title", drafts.current()?.recipientRef)
        assertEquals(
            SendProblem.WrongConversation,
            guard(drafts).check(sendTap(), page(title = "爸爸"), approval()),
        )
    }

    @Test
    fun aCoordinateTapOnTheSendRowIsStillASendNotADirectCoordinate() {
        val observation = page()
        val send = observation.elements.single { it.label == "发送" }
        val request = ActionRequest(
            actionId = "a", toolCallId = "c", observationGeneration = observation.generation,
            target = ActionTarget(send.ref, pkg, 10, WindowType.APPLICATION, ElementRole.TEXT, "发送", displayId = 4),
            params = ActionParams.TapAt(send.bounds.right - 20, send.bounds.bottom - 20), deadline = 0L,
        )
        assertTrue("the coordinate is classified as the send word it landed on", SendEvidence.isSendClass(request, observation))
        assertEquals(
            "and it still asks for the owner's card",
            dev.pocketagent.engine.SensitivityReason.TERM,
            SensitivityRules.classify(request, observation),
        )
    }

    @Test
    fun aScaledFrameKeepsItsOwnPixelCoordinates() {
        val wide = page(width = 1440, height = 3200)
        val send = wide.elements.single { it.label == "发送" }
        assertEquals("the send row is at the right edge of this frame", 1400, send.bounds.right)
        val request = ActionRequest(
            actionId = "a", toolCallId = "c", observationGeneration = wide.generation,
            target = ActionTarget(send.ref, pkg, 10, WindowType.APPLICATION, ElementRole.TEXT, "发送", displayId = 4),
            params = ActionParams.TapAt(send.bounds.right - 20, send.bounds.bottom - 20), deadline = 0L,
        )
        assertTrue("a point tap is resolved in this frame's pixels", SendEvidence.isSendClass(request, wide))
    }

    @Test
    fun theCrossAppStageReadsTheOcrTitleAndBody() {
        val plan = AgentPlan(
            title = "t", app = "微信", pkg = pkg, to = "妈妈", body = "", steps = emptyList(),
            subtasks = listOf(
                Subtask("read", "A", "com.example.other", produces = SlotName("text")),
                Subtask("write", "微信", pkg, needs = listOf(SlotNeed(SlotName("text"), SlotShape.TEXT))),
            ),
        )
        val composed = ComposedDraft("妈妈", "明天见", setOf(SlotName("text")))
        val reader = ConversationReader { WeChatConversation.read(it, requireInput = true) }
        val good = CrossAppSendStage.decide(plan, composed, page(), conversations = reader)
        assertEquals(CrossAppSendStage.Decision.Go(pkg, (WeChatConversation.read(page()) as ConversationRead.Found).ref), good)
        val bad = CrossAppSendStage.decide(plan, composed, page(title = "爸爸"), conversations = reader)
        assertEquals("recipient_on_screen", (bad as CrossAppSendStage.Decision.Refuse).why)
    }

    @Test
    fun atomicallyReservedUnknownSendIsReadByTheSameLedgerAcrossAFreshObject() {
        val store = dev.pocketagent.secrets.MemoryKeyValueStore()
        val first = approved()
        val ledger = dev.pocketagent.agent.crossapp.SendLedger(store, { now })
        assertTrue(ledger.beginDispatch(first) is dev.pocketagent.agent.crossapp.SendLedger.DispatchBegin.Recorded)
        val recovery = dev.pocketagent.agent.crossapp.PendingSendRecovery(dev.pocketagent.agent.crossapp.SendLedger(store, { now }))
        assertTrue(recovery.pending().contains(first.ledgerKey))
        assertTrue(recovery.blocks(approved().copy(runId = "run-9", approvalId = "ap-9")))
    }

    @Test
    fun multilineChineseAndMixedEnglishOutgoingBubblesClusterToDelivered() {
        val chineseMsg = "请帮我把明天上午九点半的季度评审会议改到下午两点半并同步给参会同事"
        val beforeChinese = page(draft = listOf(chineseMsg))
        val afterChineseLines = listOf(
            OcrLine("妈妈", listOf(270, 80, 810, 160)),
            OcrLine("请帮我把明天上午九点半的季度评审", listOf(320, 600, 1040, 650)),
            OcrLine("会议改到下午两点半并同步给参会同事", listOf(320, 665, 1040, 715)),
            OcrLine("发送", listOf(930, 2180, 1040, 2240)),
        )
        val afterChinese = OcrObservation.from(
            Observation(
                taskId = "run-1", epoch = 1L, capturedAt = now, generation = 2, contentVersion = 2,
                incarnation = "inc", displayId = 4,
                windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)),
                elements = emptyList(),
            ),
            Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4),
            afterChineseLines,
        )
        assertEquals(
            DeliveryResult.Delivered,
            SendEvidence.classifyPostSend(
                beforeChinese, afterChinese, approved(body = chineseMsg),
                bubbles = BubbleReader.byEvidence { it.chatEvidence },
                conversations = ConversationReader { WeChatConversation.read(it) },
            ),
        )

        val englishMsg = "Please move tomorrow's design review to 2pm"
        val beforeEnglish = page(draft = listOf("Please move tomorrow's", "design review to 2pm"))
        val afterEnglish = OcrObservation.from(
            Observation(
                taskId = "run-1", epoch = 1L, capturedAt = now, generation = 2, contentVersion = 2,
                incarnation = "inc", displayId = 4,
                windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)),
                elements = emptyList(),
            ),
            Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4),
            listOf(
                OcrLine("妈妈", listOf(270, 80, 810, 160)),
                OcrLine("Please move tomorrow's", listOf(340, 600, 1040, 650)),
                OcrLine("design review to 2pm", listOf(340, 665, 960, 715)),
                OcrLine("发送", listOf(930, 2180, 1040, 2240)),
            ),
        )
        assertEquals(
            DeliveryResult.Delivered,
            SendEvidence.classifyPostSend(
                beforeEnglish, afterEnglish, approved(body = englishMsg),
                bubbles = BubbleReader.byEvidence { it.chatEvidence },
                conversations = ConversationReader { WeChatConversation.read(it) },
            ),
        )
    }

    @Test
    fun chineseGeneralAndAsciiPunctuationWrapsDeliverCleanlyWithoutUnknownLock() {
        val cases = listOf(
            listOf("请确认“", "明天见”") to "请确认“明天见”",
            listOf("项目——", "评审开始") to "项目——评审开始",
            listOf("请准时…", "不要迟到") to "请准时…不要迟到",
            listOf("张三·", "李四通知") to "张三·李四通知",
            listOf("请看(", "附件)") to "请看(附件)",
            listOf("ID:", "12345") to "ID:12345",
            listOf("11-", "30号开会") to "11-30号开会",
        )
        for ((draftLines, singleLineBubble) in cases) {
            val before = page(draft = draftLines)
            val after = OcrObservation.from(
                Observation(
                    taskId = "run-1", epoch = 1L, capturedAt = now, generation = 2, contentVersion = 2,
                    incarnation = "inc", displayId = 4,
                    windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)),
                    elements = emptyList(),
                ),
                Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4),
                listOf(
                    OcrLine("妈妈", listOf(270, 80, 810, 160)),
                    OcrLine(singleLineBubble, listOf(320, 600, 1040, 650)),
                    OcrLine("发送", listOf(930, 2180, 1040, 2240)),
                ),
            )
            assertEquals(
                "wrapped draft $draftLines must match single-line bubble '$singleLineBubble' as Delivered",
                DeliveryResult.Delivered,
                SendEvidence.classifyPostSend(
                    before,
                    after,
                    approved(body = singleLineBubble),
                    bubbles = BubbleReader.byEvidence { it.chatEvidence },
                    conversations = ConversationReader { WeChatConversation.read(it) },
                ),
            )
        }
    }
}
