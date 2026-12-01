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
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SendProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B6: real Messages tree shapes, not a synthetic title route. */
class SmsEvidenceTest {

    private val pkg = SmsEvidence.PACKAGE
    private val now = 1_700_000_000_000L

    private fun element(
        ref: String,
        role: ElementRole,
        label: String? = null,
        value: String? = null,
        y: Int = 100,
    ) = Element(
        ref = "com.google.android.apps.messaging:id/$ref",
        role = role,
        label = label,
        value = value,
        pkg = pkg,
        windowId = 10,
        bounds = Bounds(0, y, 1000, y + 100),
        displayId = 4,
    )

    private fun compose(body: String? = "周五见", recipient: String? = "5551234", extra: List<Element> = emptyList()) =
        Observation(
            taskId = "run-1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
            incarnation = "inc", displayId = 4,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)),
            elements = buildList {
                if (recipient != null) add(element("recipient_text_view", ElementRole.EDIT_TEXT, value = recipient, y = 100))
                if (body != null) add(element("compose_message_text", ElementRole.EDIT_TEXT, value = body, y = 2200))
                add(element("send_message_button", ElementRole.BUTTON, label = "Send", y = 2300))
                extra.forEach { add(it.copy()) }
            },
        )

    private fun sendTap() = ActionRequest(
        actionId = "a", toolCallId = "c", observationGeneration = 1,
        target = ActionTarget("com.google.android.apps.messaging:id/send_message_button", pkg, 10,
            WindowType.APPLICATION, ElementRole.BUTTON, "Send", displayId = 4),
        params = ActionParams.Tap, deadline = 0L,
    )

    private fun suggestionTap() = ActionRequest(
        actionId = "a", toolCallId = "c", observationGeneration = 1,
        target = ActionTarget("com.google.android.apps.messaging:id/recipient_suggestion", pkg, 10,
            WindowType.APPLICATION, ElementRole.TEXT, "Send to 555-1234", displayId = 4),
        params = ActionParams.Tap, deadline = 0L,
    )

    @Test
    fun aRecipientSuggestionTapIsNotASend() {
        val suggestion = compose(extra = listOf(
            element("recipient_suggestion", ElementRole.TEXT, label = "Send to 555-1234", y = 812),
        ))
        assertFalse(
            "choosing the recipient is not a send",
            SendEvidence.isSendClass(suggestionTap(), suggestion),
        )
        assertTrue("the real Send control is still a send", SendEvidence.isSendClass(sendTap(), compose()))
    }

    @Test fun enterInTheComposerIsASendButChoosingTheRecipientIsNot() {
        fun enter(ref: String) = sendTap().let { it.copy(target = it.target.copy(ref = "$pkg:id/$ref"),
            params = ActionParams.EditorAction("enter")) }
        assertTrue(SendEvidence.isSendClass(enter("compose_message_text"), compose()))
        assertFalse(SendEvidence.isSendClass(enter("recipient_text_view"), compose()))
    }
    private fun approval() = Approval(
        approvalId = "ap-1", taskId = "run-1", epoch = 1L, ttl = now + 60_000, action = sendTap(),
        targetDigest = TargetDigest(pkg, 10, "send", ElementRole.BUTTON, "Send", "digest", 4),
        effectDigest = EffectDigests.compute("5551234", "周五见"), authResult = AuthResult.SUCCESS,
        requiresHumanConfirmation = true,
    )

    private fun approved(recipient: String = "5551234", body: String = "周五见") = ApprovedSend(
        runId = "run-1", approvalId = "ap-1", epoch = 1L, pkg = pkg,
        recipientRef = SmsEvidence.RECIPIENT_REF, recipient = recipient, body = body, screenSourced = true,
        conversation = ConversationRef(pkg, null, "sms:$recipient"),
    )

    @Test
    fun theNumberFieldIsTheRecipientAndTheComposerIsTheBody() {
        val enrich = SmsEvidence.withEvidence(compose())
        assertTrue(enrich.elements.first().ref.endsWith("compose_message_text"))
        assertEquals("周五见", ObservationFacts.body(enrich, pkg))
        assertEquals("5551234", ObservationFacts.recipient(enrich, pkg, SmsEvidence.RECIPIENT_REF))
        val read = SmsEvidence.conversations().of(enrich)
        assertTrue(read is ConversationRead.Found)
        assertEquals("sms:5551234", (read as ConversationRead.Found).ref.route)
    }

    @Test
    fun aTitleAloneIsNotAnSmsConversation() {
        val noNumber = SmsEvidence.withEvidence(compose(recipient = null, extra = listOf(
            element("conversation_title", ElementRole.TEXT, label = "妈妈", y = 80),
        )))
        assertEquals(ConversationRead.Unreadable, SmsEvidence.conversations().of(noNumber))
    }

    @Test
    fun numbersInsideMessagesAndDraftSnippetsCannotBecomeTheRecipient() {
        for ((ref, text) in listOf("message_text" to "Call 5551234 tomorrow",
            "message_text" to "5551234", "snippet_text" to "5551234", "other" to "code 123456")) {
            val page = SmsEvidence.withEvidence(compose(recipient = null,
                extra = listOf(element(ref, ElementRole.TEXT, label = text, y = 500))))
            assertEquals("a message is not a recipient chip", ConversationRead.Unreadable,
                SmsEvidence.conversations().of(page))
        }
    }

    @Test
    fun aProfilePageWithNoComposerCannotBecomeASendCard() {
        val drafts = SendDraftBook().also { it.begin("run-1") }
        val problem = DraftSendGuard(
            approved = { approved() }, conversations = SmsEvidence.conversations(),
            ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
            record = { drafts.recordTicket(it) },
        ).onApprovalSnapshot(sendTap(), compose(body = null), approval())
        assertEquals(SendProblem.Unreadable, problem)
        assertNull(drafts.current())
    }

    @Test
    fun theCardBindsTheNumberRefAndTheBody() {
        val drafts = SendDraftBook().also { it.begin("run-1") }
        val guard = DraftSendGuard(
            approved = { approved() }, conversations = SmsEvidence.conversations(),
            ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
            record = { drafts.recordTicket(it) },
        )
        assertNull(guard.onApprovalSnapshot(sendTap(), SmsEvidence.withEvidence(compose()), approval()))
        assertEquals(SmsEvidence.RECIPIENT_REF, drafts.current()?.recipientRef)
        assertEquals("周五见", drafts.current()?.body)
        assertNull(guard.check(sendTap(), SmsEvidence.withEvidence(compose()), approval()))
        assertEquals(
            SendProblem.WrongConversation,
            guard.check(sendTap(), SmsEvidence.withEvidence(compose(recipient = "5559999")), approval()),
        )
    }

    @Test
    fun anOutgoingSmsBubblePlusAClearedComposerIsDelivery() {
        val before = SmsEvidence.withEvidence(compose())
        val after = compose(body = null, extra = listOf(
            element("outgoing_message_text", ElementRole.TEXT, label = "周五见", y = 700),
        ))
        assertEquals(
            DeliveryResult.Delivered,
            SendEvidence.classifyPostSend(
                before, SmsEvidence.withEvidence(after), approved(),
                bubbles = SmsEvidence.bubbles(),
                conversations = SmsEvidence.conversations(),
            ),
        )
    }

    @Test
    fun aClearedComposerAloneIsStillUnknown() {
        val before = SmsEvidence.withEvidence(compose())
        val after = SmsEvidence.withEvidence(compose(body = null))
        assertEquals(
            DeliveryResult.Unknown,
            SendEvidence.classifyPostSend(
                before, after, approved(),
                bubbles = SmsEvidence.bubbles(),
                conversations = SmsEvidence.conversations(),
            ),
        )
    }

    @Test
    fun theNumberRouteIsNotTheTitleAndANumberlessTitleCannotBind() {
        val titleOnly = SmsEvidence.withEvidence(compose(recipient = null, extra = listOf(
            element("conversation_title", ElementRole.TEXT, label = "5551234", y = 80),
        )))
        // The title has digits, but no To field/composer pair: `withEvidence` finds no recipient field and leaves
        // the observation without a route, so no card can bind a title masquerading as a number.
        assertEquals(ConversationRead.Unreadable, SmsEvidence.conversations().of(titleOnly))
        assertFalse(titleOnly.elements.any { it.chatEvidence?.startsWith("conv:") == true })
    }

    @Test
    fun vivoMmsParameterizedAdapterHandlesChineseDraftAndLongOutgoingBubble() {
        val vivoPkg = "com.android.mms"
        val vivo = SmsEvidence.forPackage(vivoPkg)
        fun vivoEl(ref: String, role: ElementRole, label: String? = null, value: String? = null, bounds: Bounds) =
            Element("$vivoPkg:id/$ref", role, label = label, value = value, pkg = vivoPkg, windowId = 12, bounds = bounds, displayId = 4)

        val beforeScreen = Observation(
            taskId = "run-vivo", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
            incarnation = "inc", displayId = 4,
            windows = listOf(Window(vivoPkg, WindowType.APPLICATION, windowId = 12, displayId = 4)),
            elements = listOf(
                vivoEl("recipients_editor", ElementRole.EDIT_TEXT, value = "13800138000", bounds = Bounds(0, 100, 1080, 200)),
                vivoEl("embedded_text_editor", ElementRole.EDIT_TEXT, value = "下午三点把合同发给你", bounds = Bounds(0, 2100, 820, 2240)),
                vivoEl("send_button", ElementRole.BUTTON, label = "发送", bounds = Bounds(840, 2100, 1040, 2240)),
            ),
        )
        val afterScreen = Observation(
            taskId = "run-vivo", epoch = 1L, capturedAt = now + 1000, generation = 2, contentVersion = 2,
            incarnation = "inc", displayId = 4,
            windows = listOf(Window(vivoPkg, WindowType.APPLICATION, windowId = 12, displayId = 4)),
            elements = listOf(
                vivoEl("recipients_editor", ElementRole.EDIT_TEXT, value = "13800138000", bounds = Bounds(0, 100, 1080, 200)),
                vivoEl("tv_msg", ElementRole.TEXT, label = "下午三点把合同发给你", bounds = Bounds(240, 800, 1020, 920)),
                vivoEl("embedded_text_editor", ElementRole.EDIT_TEXT, value = "", bounds = Bounds(0, 2100, 820, 2240)),
            ),
        )

        val before = vivo.withEvidence(beforeScreen)
        val after = vivo.withEvidence(afterScreen)
        assertEquals("下午三点把合同发给你", vivo.body(before))
        assertEquals("13800138000", vivo.recipient(before))

        val ticket = ApprovedSend(
            runId = "run-vivo", approvalId = "ap-vivo", epoch = 1L, pkg = vivoPkg,
            recipientRef = SmsEvidence.RECIPIENT_REF, recipient = "13800138000", body = "下午三点把合同发给你",
            screenSourced = true, conversation = ConversationRef(vivoPkg, null, "sms:13800138000"),
        )
        assertEquals(
            DeliveryResult.Delivered,
            SendEvidence.classifyPostSend(before, after, ticket, bubbles = vivo.bubbles(), conversations = vivo.conversations()),
        )
    }

    @Test
    fun defaultSmsPackageFallsBackWhenContextProviderThrowsOrReturnsBlank() {
        assertEquals(SmsEvidence.PACKAGE, SmsEvidence.forPackage(null).packageName)
        assertEquals(SmsEvidence.PACKAGE, SmsEvidence.forPackage("   ").packageName)
        assertEquals("com.android.mms", SmsEvidence.forPackage("com.android.mms").packageName)
        val contract = PhoneApprovalContract(SendDraftBook())
        assertEquals(SmsEvidence.RECIPIENT_REF, contract.recipientRef("com.android.mms"))
        assertEquals(SmsEvidence.RECIPIENT_REF, contract.recipientRef(SmsEvidence.PACKAGE))
        assertNull(contract.recipientRef("com.tencent.mm"))

        val vivo = SmsEvidence.forPackage("com.android.mms")
        val nonSms = Observation(
            taskId = "run-other", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
            incarnation = "inc", displayId = 4,
            windows = listOf(Window("com.example.chat", WindowType.APPLICATION, windowId = 99, displayId = 4)),
            elements = listOf(
                Element("com.example.chat:id/msg", ElementRole.TEXT, label = "hi", pkg = "com.example.chat", windowId = 99, bounds = Bounds(0, 0, 500, 100), chatEvidence = "conv:sms:13800138000"),
            ),
        )
        assertEquals(ConversationRead.Unreadable, vivo.conversations().of(nonSms))
        assertEquals(BubbleDirection.Unknown, vivo.bubbles().of(nonSms.elements.single()))
    }
}
