package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SmsObservationEvidence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** F04 pure-JVM tests for parameterized [SmsObservationEvidence.forPackage] and vivo `com.android.mms`. */
class SmsObservationEvidenceTest {

    private val vivoPkg = SmsObservationEvidence.VIVO_PACKAGE
    private val googlePkg = SmsObservationEvidence.PACKAGE

    private fun element(
        pkg: String,
        ref: String,
        role: ElementRole,
        label: String? = null,
        value: String? = null,
        hint: String? = null,
        bounds: Bounds = Bounds(0, 100, 1000, 200),
    ) = Element(
        ref = "$pkg:id/$ref",
        role = role,
        label = label,
        value = value,
        hint = hint,
        pkg = pkg,
        windowId = 10,
        bounds = bounds,
        displayId = 4,
    )

    private fun screen(pkg: String, elements: List<Element>) = Observation(
        taskId = "run-sms",
        epoch = 1L,
        capturedAt = 1_000L,
        generation = 1L,
        displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)),
        elements = elements,
    )

    @Test
    fun vivoMmsRecognizesRecipientsEditorEmbeddedComposerChineseChoiceAndRightAlignedLongBubble() {
        val adapter = SmsObservationEvidence.forPackage(vivoPkg)
        val compose = screen(
            vivoPkg,
            listOf(
                element(vivoPkg, "recipients_editor", ElementRole.EDIT_TEXT, value = "13800138000", bounds = Bounds(0, 100, 1000, 200)),
                element(vivoPkg, "embedded_text_editor", ElementRole.EDIT_TEXT, value = "明天上午十点开会", bounds = Bounds(0, 2100, 820, 2240)),
                element(vivoPkg, "send_button", ElementRole.BUTTON, label = "发送", bounds = Bounds(840, 2100, 1000, 2240)),
            ),
        )
        assertTrue(adapter.isSms(compose))
        val enriched = adapter.withEvidence(compose)
        assertTrue(enriched.elements.first().ref.endsWith("embedded_text_editor"))
        assertEquals("明天上午十点开会", ObservationFacts.body(enriched, vivoPkg))
        assertEquals("13800138000", ObservationFacts.recipient(enriched, vivoPkg, SmsObservationEvidence.RECIPIENT_REF))
        assertEquals(
            "conv:sms:13800138000",
            enriched.elements.first { it.ref == SmsObservationEvidence.RECIPIENT_REF }.chatEvidence,
        )

        // Chinese recipient suggestion row without composer is safe navigation choice.
        val choice = element(vivoPkg, "suggestion", ElementRole.TEXT, label = "发送给 13800138000", bounds = Bounds(0, 300, 1000, 400))
        assertTrue(adapter.isRecipientChoice(choice, screen(vivoPkg, listOf(choice))))

        // Right-aligned long outgoing bubble (left=220, right=1020 out of width=1080 -> right>=0.78*w && left>0.12*w)
        val postSend = screen(
            vivoPkg,
            listOf(
                element(vivoPkg, "recipients_editor", ElementRole.EDIT_TEXT, value = "13800138000", bounds = Bounds(0, 100, 1080, 200)),
                element(vivoPkg, "tv_bubble", ElementRole.TEXT, label = "这是一条很长的右对齐短信气泡内容", bounds = Bounds(220, 700, 1020, 820)),
                element(vivoPkg, "tv_bubble_in", ElementRole.TEXT, label = "收到", bounds = Bounds(40, 500, 300, 600)),
            ),
        )
        val postEnriched = adapter.withEvidence(postSend)
        val outBubble = postEnriched.elements.first { it.label == "这是一条很长的右对齐短信气泡内容" }
        assertEquals("out:${vivoPkg}:id/tv_bubble", outBubble.chatEvidence)
        val inBubble = postEnriched.elements.first { it.label == "收到" }
        assertEquals("in:${vivoPkg}:id/tv_bubble_in", inBubble.chatEvidence)
    }

    @Test
    fun vivoMmsRejectsTitlesAndMessageNumbersAsRecipientsAndDoesNotCrossMatchGoogleMessages() {
        val vivoAdapter = SmsObservationEvidence.forPackage(vivoPkg)
        val googleAdapter = SmsObservationEvidence.forPackage(googlePkg)

        val titleOnly = screen(
            vivoPkg,
            listOf(
                element(vivoPkg, "conversation_title", ElementRole.TEXT, label = "13800138000", bounds = Bounds(0, 80, 1000, 150)),
                element(vivoPkg, "message_text", ElementRole.TEXT, label = "验证码 123456", bounds = Bounds(40, 400, 600, 500)),
                element(vivoPkg, "embedded_text_editor", ElementRole.EDIT_TEXT, value = "你好", bounds = Bounds(0, 2100, 800, 2240)),
            ),
        )
        val enriched = vivoAdapter.withEvidence(titleOnly)
        assertNull(vivoAdapter.recipient(enriched))
        assertFalse(enriched.elements.any { it.chatEvidence?.startsWith("conv:") == true })

        // Cross-package isolation: Google adapter ignores com.android.mms and vice versa.
        assertFalse(googleAdapter.isSms(titleOnly))
        assertEquals(titleOnly, googleAdapter.withEvidence(titleOnly))
    }

    @Test
    fun centeredNoticeLongInboundWithAvatarBodyNumbersDatesAndNumericContactNamesAreNotMisclassified() {
        val vivoAdapter = SmsObservationEvidence.forPackage(vivoPkg)
        val s = screen(
            vivoPkg,
            listOf(
                element(vivoPkg, "conversation_title", ElementRole.TEXT, label = "张三", bounds = Bounds(120, 80, 600, 150)),
                element(vivoPkg, "tv_notice", ElementRole.TEXT, label = "对方开启了信息加密", bounds = Bounds(140, 240, 940, 300)),
                element(vivoPkg, "date_view", ElementRole.TEXT, label = "2026-11-30", bounds = Bounds(400, 320, 680, 370)),
                element(vivoPkg, "msg_bubble_text", ElementRole.TEXT, label = "明天记得联系13800138000或者查看2026-11-30日程安排", bounds = Bounds(150, 420, 860, 560)),
                element(vivoPkg, "tv_receive_content", ElementRole.TEXT, label = "13800138000", bounds = Bounds(150, 600, 520, 680)),
                Element("$vivoPkg:id/plain_body_line", ElementRole.TEXT, label = "13800138000", pkg = vivoPkg, windowId = 10, bounds = Bounds(150, 720, 520, 800), displayId = 4),
                element(vivoPkg, "embedded_text_editor", ElementRole.EDIT_TEXT, value = "好的", bounds = Bounds(0, 2100, 820, 2240)),
                element(vivoPkg, "send_btn", ElementRole.BUTTON, label = null, hint = "发送", bounds = Bounds(840, 2100, 1040, 2240)),
            ),
        )
        val enriched = vivoAdapter.withEvidence(s)
        // None of notice, date, inbound bubble with avatar, or body phone number may become recipient or outgoing bubble.
        assertNull(vivoAdapter.recipient(enriched))
        assertFalse(enriched.elements.any { it.ref == SmsObservationEvidence.RECIPIENT_REF })
        assertEquals(null, enriched.elements.first { it.label == "对方开启了信息加密" }.chatEvidence)
        assertEquals(null, enriched.elements.first { it.label == "2026-11-30" }.chatEvidence)
        assertFalse(
            enriched.elements.first { it.label?.startsWith("明天记得联系") == true }.chatEvidence?.startsWith("out:") == true,
        )

        // Contact names containing digits and dates must not collide under recipientKey.
        assertEquals("name:张三 20261", SmsObservationEvidence.recipientKey("张三 20261"))
        assertEquals("name:李四 20261", SmsObservationEvidence.recipientKey("李四 20261"))
        assertEquals("name:2026-11-30", SmsObservationEvidence.recipientKey("2026-11-30"))
        assertEquals("13800138000", SmsObservationEvidence.recipientKey("13800138000"))
        assertEquals("8613800138000", SmsObservationEvidence.recipientKey("+86 138-0013-8000"))
    }

    @Test
    fun forPackageNullMatchesAllKnownSmsAppsAndExcludesSearchBoxSendButtonAndClockFromBodyAndBubbles() {
        val anySms = SmsObservationEvidence.forPackage(null)
        val s = screen(
            vivoPkg,
            listOf(
                element(vivoPkg, "conversation_title", ElementRole.TEXT, label = "13800138000", bounds = Bounds(120, 80, 600, 150)),
                element(vivoPkg, "search_src_text", ElementRole.EDIT_TEXT, value = "查账单", bounds = Bounds(40, 180, 960, 260)).copy(searchField = true),
                element(vivoPkg, "send_button", ElementRole.BUTTON, label = "发送", bounds = Bounds(840, 2100, 1040, 2240)),
                element(vivoPkg, "msg_time", ElementRole.TEXT, label = "12:34", bounds = Bounds(780, 500, 1020, 550)),
                element(vivoPkg, "msg_status", ElementRole.TEXT, label = "已读", bounds = Bounds(800, 560, 1020, 610)),
                element(vivoPkg, "embedded_text_editor", ElementRole.EDIT_TEXT, value = "真正的正文", bounds = Bounds(40, 2100, 820, 2240)),
            ),
        )
        assertTrue(anySms.isSms(s))
        assertTrue(SmsObservationEvidence.isSmsPackage(vivoPkg))
        assertTrue(SmsObservationEvidence.isSmsPackage(googlePkg))
        assertEquals("真正的正文", anySms.body(s))
        val enriched = anySms.withEvidence(s)
        assertNull(enriched.elements.first { it.ref.endsWith("send_button") }.chatEvidence)
        assertNull(enriched.elements.first { it.ref.endsWith("msg_time") }.chatEvidence)
        assertNull(enriched.elements.first { it.ref.endsWith("msg_status") }.chatEvidence)
        assertNull(enriched.elements.first { it.ref.endsWith("search_src_text") }.chatEvidence)
    }
}
