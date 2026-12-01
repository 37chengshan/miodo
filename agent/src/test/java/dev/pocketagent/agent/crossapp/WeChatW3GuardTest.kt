package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.mika.OcrObservation
import dev.pocketagent.agent.mika.ScreenObservationMedia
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
import dev.pocketagent.contracts.TargetDigests
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.m0c.display.OcrLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** W2/W3 tests: profile parsing, titleHint drift invalidation, OCR frameDigest binding, and W3 guard non-downgrade. */
class WeChatW3GuardTest {

    private val pkg = WeChatConversation.PACKAGE
    private val now = 1_700_000_000_000L

    private fun wechatScreen(
        title: String = "妈妈",
        body: String = "明天见",
        windowId: Int = 10,
        displayId: Int = 4,
    ) = Observation(
        taskId = "run-w3",
        epoch = 1L,
        capturedAt = now,
        generation = 1L,
        contentVersion = 1L,
        incarnation = "lease-w3",
        displayId = displayId,
        channel = OcrObservation.CHANNEL,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = windowId, displayId = displayId)),
        elements = listOf(
            Element("ocr:title", ElementRole.TEXT, label = title, pkg = pkg, windowId = windowId, bounds = Bounds(300, 80, 700, 150), displayId = displayId),
            Element("ocr:send", ElementRole.TEXT, label = "发送", pkg = pkg, windowId = windowId, bounds = Bounds(880, 2180, 1040, 2280), displayId = displayId),
        ),
        ocrInput = Element("ocr:input:1", ElementRole.EDIT_TEXT, value = body, pkg = pkg, windowId = windowId, bounds = Bounds(120, 2180, 840, 2280), displayId = displayId),
    )

    private fun hostFact(frame: WeChatIdentityFrame, titleHint: String? = "妈妈", keyRef: String = "wxid_mom_1") =
        WeChatHostIdentityFact(
            accountRef = "acc-self",
            kind = WeChatConversationKind.CONTACT,
            keyRef = keyRef,
            source = WeChatIdentitySource.HOST_NAVIGATION,
            binding = frame,
            capturedAtMs = now,
            titleHint = titleHint,
        )

    @Test
    fun profileParserExtractsContactAndGroupIdentifiersAndFailsClosedOnAmbiguity() {
        val contact = WeChatProfileParser.parseContactProfile(
            listOf("妈妈", "微信号: alice_wx_99", "地区：上海"),
            titleHint = "(2) 妈妈",
        )
        assertNotNull(contact)
        assertEquals(WeChatConversationKind.CONTACT, contact!!.kind)
        assertEquals("alice_wx_99", contact.keyRef)
        assertEquals("妈妈", contact.displayTitle)

        val englishContact = WeChatProfileParser.parseContactProfile(listOf("WeChat ID: bob-01"))
        assertEquals("bob-01", englishContact?.keyRef)

        // Two conflicting IDs on screen -> fail closed.
        assertNull(WeChatProfileParser.parseContactProfile(listOf("微信号: alice_1", "微信号: alice_2")))
        assertNull(WeChatProfileParser.parseContactProfile(listOf("备注名：妈妈")))

        val group = WeChatProfileParser.parseGroupProfile(
            listOf("群聊名称: 周末家庭群", "群二维码"),
            titleHint = "周末家庭群(6)",
        )
        assertNotNull(group)
        assertEquals(WeChatConversationKind.GROUP, group!!.kind)
        assertEquals("group:周末家庭群", group.keyRef)

        val countedGroup = WeChatProfileParser.parseGroupProfile(
            listOf("群公告"),
            titleHint = "产品群(12)",
        )
        assertEquals("group:产品群#12", countedGroup?.keyRef)
        assertEquals(12, countedGroup?.memberCount)

        assertNull(WeChatProfileParser.parseGroupProfile(listOf("普通页面"), titleHint = "妈妈"))
    }

    @Test
    fun binderInvalidatesWhenTitleHintDriftsAndMediaInvalidatesOnFrameDigestChange() = runBlocking {
        val screen = wechatScreen(title = "妈妈")
        val frame = WeChatIdentityFrame.of(screen, leaseId = "lease-w3", frameId = "f-1", navigationId = "nav-1")
        val binder = WeChatIdentityBinder()
        assertNotNull(binder.bind(hostFact(frame, titleHint = "妈妈"), nowMs = 1_000L))
        assertNotNull(binder.proofFor(screen, frame, nowMs = 2_000L))

        // Same window & frameId, but visible title changed to another person -> invalidated!
        val switchedScreen = wechatScreen(title = "妈妈2号")
        assertNull(binder.proofFor(switchedScreen, frame, nowMs = 2_500L))
        assertNull(binder.proofFor(screen, frame, nowMs = 2_600L))

        // ScreenObservationMedia binds proof during probe, keeps it for matching digest, and invalidates on digest shift.
        val media = ScreenObservationMedia(
            leaseIdProvider = { "lease-w3" },
            weChatIdentityProducer = WeChatIdentityProducer { _, f -> hostFact(f, titleHint = "妈妈") },
        )
        val lineSet1 = listOf(OcrLine("妈妈", listOf(300, 80, 700, 150)))
        val lineSet2 = listOf(OcrLine("妈妈", listOf(300, 80, 700, 150)), OcrLine("新消息", listOf(40, 500, 300, 560)))
        val d1 = OcrObservation.frameDigest(lineSet1, screen.windows.single(), screen.generation, screen.contentVersion)
        val d2 = OcrObservation.frameDigest(lineSet2, screen.windows.single(), screen.generation, screen.contentVersion)

        media.bindWeChatFrame(screen, d1)
        assertNotNull(media.probeWeChatIdentity(screen, frameId = "f-1", navigationId = "nav-1"))
        assertNotNull(media.latestWeChatIdentity(screen))

        // Same OCR frame digest preserves bound identity.
        media.bindWeChatFrame(screen, d1)
        assertNotNull(media.latestWeChatIdentity(screen))

        // Different OCR frame digest invalidates bound identity.
        media.bindWeChatFrame(screen, d2)
        assertNull(media.latestWeChatIdentity(screen))
    }

    @Test
    fun verifyDraftAndSendWiringEnforceStrongIdentityAndRejectDowngradeOrUpgrade() {
        val screen = wechatScreen(title = "妈妈", body = "明天见")
        val frame = WeChatIdentityFrame.of(screen, leaseId = "lease-w3", frameId = "f-1", navigationId = "nav-1")
        val proof = hostFact(frame, titleHint = "妈妈", keyRef = "wxid_real_mom").toProof()
        val bound = WeChatBoundIdentity(proof, frame)
        val strongRoute = proof.strongRoute(titlePresent = true, currentFrame = frame)!!
        val strongRef = ConversationRef(pkg, null, strongRoute)
        val weakRef = ConversationRef(pkg, null, "${WeChatConversation.ROUTE_PREFIX}妈妈")

        assertTrue(WeChatConversation.isStrongRoute(strongRef))
        assertTrue(WeChatConversation.isWeakRoute(weakRef))
        assertFalse(WeChatConversation.sameIdentity(strongRef, weakRef))

        val strongApproved = ApprovedSend(
            runId = "run-w3",
            approvalId = "ap-1",
            epoch = 1L,
            pkg = pkg,
            recipientRef = "ocr:title",
            recipient = "妈妈",
            body = "明天见",
            screenSourced = true,
            conversation = strongRef,
        )

        // Matching strong identity passes.
        assertEquals(
            SendCheck.Passed,
            SendEvidence.verifyDraft(
                strongApproved,
                screen,
                WeChatConversation.conversationReader(identityProvider = { bound }, requireStrongProof = true),
                identity = bound,
                requireStrongWeChat = true,
            ),
        )

        // Strong ticket against weak-only screen must refuse (never downgrade).
        val downgradeCheck = SendEvidence.verifyDraft(
            strongApproved,
            screen,
            WeChatConversation.conversationReader(identityProvider = { null }, requireStrongProof = false),
            identity = null,
            requireStrongWeChat = false,
        )
        assertEquals(SendCheck.Refused(SendProblem.Unreadable), downgradeCheck)

        // Weak ticket against strong screen must refuse (never silently upgrade).
        val weakApproved = strongApproved.copy(conversation = weakRef)
        val upgradeCheck = SendEvidence.verifyDraft(
            weakApproved,
            screen,
            WeChatConversation.conversationReader(identityProvider = { bound }, requireStrongProof = false),
            identity = bound,
            requireStrongWeChat = false,
        )
        assertEquals(SendCheck.Refused(SendProblem.WrongConversation), upgradeCheck)

        // SendDraftBook & SendWiring.guard wire strong proof end-to-end.
        val drafts = SendDraftBook()
        drafts.begin("run-w3")
        drafts.compose(ComposedDraft("妈妈", "明天见"), "run-w3")
        drafts.confirmConversation(strongRef, "run-w3", weChatProof = proof)
        assertEquals(proof, drafts.confirmedWeChatProof())
        assertTrue(drafts.conversationMatches(strongRef))
        assertFalse(drafts.conversationMatches(weakRef))

        var liveIdentity: WeChatBoundIdentity? = bound
        val guard = SendWiring.guard(
            drafts,
            SendWiring.SendGuardOptions(
                handsOff = { false },
                ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
                requireProvenConversation = true,
                conversationMatches = drafts::conversationMatches,
                weChatIdentity = { liveIdentity },
                requireStrongWeChatIdentity = true,
            ),
        )
        val req = ActionRequest(
            actionId = "act-send",
            toolCallId = "call-send",
            observationGeneration = 1L,
            target = ActionTarget("ocr:send", pkg, 10, WindowType.APPLICATION, ElementRole.TEXT, "发送", displayId = 4),
            params = ActionParams.TapAt(960, 2230),
            deadline = Long.MAX_VALUE,
        )
        val sendEl = screen.elements.first { it.ref == "ocr:send" }
        val approval = Approval(
            approvalId = "ap-1",
            taskId = "run-w3",
            epoch = 1L,
            ttl = now + 60_000L,
            action = req,
            targetDigest = TargetDigests.compute(sendEl),
            effectDigest = EffectDigests.compute("妈妈", "明天见"),
            authResult = AuthResult.SUCCESS,
            requiresHumanConfirmation = true,
        )
        assertNull(guard.onApprovalSnapshot(req, screen, approval))
        assertNull(guard.check(req, screen, approval))

        // If live strong identity disappears before dispatch, guard refuses fail-closed.
        liveIdentity = null
        assertEquals(SendProblem.WeChatUnreadable, guard.check(req, screen, approval))
    }
}
