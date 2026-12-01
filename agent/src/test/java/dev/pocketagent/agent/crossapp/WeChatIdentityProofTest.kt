package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import java.io.InputStreamReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1 fixture policy: synthetic only. These files do not claim or encode a real WeChat internal ID format; they
 * exercise the strength rules that W0's captured fields will later populate.
 */
class WeChatIdentityProofTest {

    private val pkg = WeChatIdentityProof.PACKAGE

    @Test
    fun aStrongProofUsesTheVersionedAccountAndConversationRoute() {
        val proof = fixture("contact-a.synthetic.tsv")
        val read = WeChatConversation.read(chat("妈妈"), proof = proof, frame = proof.binding)
        assertTrue(read is ConversationRead.Found)
        val route = (read as ConversationRead.Found).ref.route
        assertTrue(route.startsWith("wechat-id:v1:"))
        assertTrue("route is not the weak title route", route != "wechat-title:妈妈")
        assertEquals(WeChatIdentityStrength.STRONG, proof.assess(true, proof.binding))
        assertFalse("raw account never appears in the route", route.contains("synthetic-account-a"))
        assertFalse("raw key never appears in the route", route.contains("synthetic-conversation-a"))
    }

    @Test
    fun sameTitleWithDifferentStrongKeysAreDifferentConversations() {
        val a = fixture("contact-a.synthetic.tsv")
        val b = fixture("contact-b.synthetic.tsv")
        val readA = WeChatConversation.read(chat("妈妈"), proof = a, frame = a.binding)
        val readB = WeChatConversation.read(chat("妈妈"), proof = b, frame = b.binding)
        assertTrue(readA is ConversationRead.Found)
        assertTrue(readB is ConversationRead.Found)
        assertNotEquals(
            "the same visible title must not collapse two independent keys",
            (readA as ConversationRead.Found).ref.route,
            (readB as ConversationRead.Found).ref.route,
        )
    }

    @Test
    fun contactAndGroupAreDifferentKindsEvenWithTheSameTitle() {
        val contact = fixture("contact-a.synthetic.tsv")
        val group = fixture("group-a.synthetic.tsv")
        val contactRoute = WeChatConversation.read(chat("妈妈"), proof = contact, frame = contact.binding)
        val groupRoute = WeChatConversation.read(chat("妈妈"), proof = group, frame = group.binding)
        assertTrue(contactRoute is ConversationRead.Found)
        assertTrue(groupRoute is ConversationRead.Found)
        assertNotEquals(
            (contactRoute as ConversationRead.Found).ref.route,
            (groupRoute as ConversationRead.Found).ref.route,
        )
        assertEquals(WeChatConversationKind.CONTACT, contact.conversation?.kind)
        assertEquals(WeChatConversationKind.GROUP, group.conversation?.kind)
    }

    @Test
    fun missingAccountOrKeyCannotBecomeStrong() {
        val noAccount = fixture("missing-account.synthetic.tsv")
        assertEquals(WeChatIdentityStrength.WEAK, noAccount.assess(true, noAccount.binding))
        val noKey = fixture("contact-a.synthetic.tsv").copy(conversation = null)
        assertEquals(WeChatIdentityStrength.WEAK, noKey.assess(true, noKey.binding))
        val read = WeChatConversation.read(chat("妈妈"), proof = noAccount, frame = noAccount.binding)
        assertTrue(read is ConversationRead.Found)
        assertTrue((read as ConversationRead.Found).ref.route.startsWith("wechat-title:"))
    }

    @Test
    fun candidateCollisionIsAmbiguous() {
        val proof = fixture("contact-a.synthetic.tsv")
            .copy(candidates = setOf("synthetic-candidate-a", "synthetic-candidate-b"))
        assertEquals(WeChatIdentityStrength.AMBIGUOUS, proof.assess(true, proof.binding))
        assertNull(proof.strongRoute(true, proof.binding))
        assertEquals(ConversationRead.Ambiguous, WeChatConversation.read(chat("妈妈"), proof = proof, frame = proof.binding))
    }

    @Test
    fun crossFrameOrCrossWindowIsRefused() {
        val proof = fixture("contact-a.synthetic.tsv")
        val otherFrame = WeChatIdentityFrame.of(
            chat("妈妈"), leaseId = proof.binding.leaseId, frameId = "synthetic-frame-b",
            navigationId = proof.binding.navigationId,
        )
        assertEquals(WeChatIdentityStrength.REFUSE, proof.assess(true, otherFrame))
        assertNull(proof.strongRoute(true, otherFrame))

        val otherWindow = proof.copy(binding = proof.binding.copy(windowId = 11))
        val frame = WeChatIdentityFrame.of(
            chat("妈妈"), leaseId = proof.binding.leaseId, frameId = proof.binding.frameId,
            navigationId = proof.binding.navigationId,
        )
        assertEquals(WeChatIdentityStrength.REFUSE, otherWindow.assess(true, frame))
        assertNull(otherWindow.strongRoute(true, frame))

        val otherDisplay = proof.copy(binding = proof.binding.copy(displayId = 5))
        assertEquals(WeChatIdentityStrength.REFUSE, otherDisplay.assess(true, frame))
        assertNull(otherDisplay.strongRoute(true, frame))

        val otherLease = proof.copy(binding = proof.binding.copy(leaseId = "synthetic-lease-b"))
        assertEquals(WeChatIdentityStrength.REFUSE, otherLease.assess(true, frame))
        assertNull(otherLease.strongRoute(true, frame))

        val otherPackage = proof.copy(binding = proof.binding.copy(pkg = "com.example.other"))
        assertEquals(WeChatIdentityStrength.REFUSE, otherPackage.assess(true, frame))
        assertNull(otherPackage.strongRoute(true, frame))
    }

    @Test
    fun twoUnknownWindowFramesCannotMatch() {
        val proof = fixture("contact-a.synthetic.tsv")
        val noWindow = chat("妈妈").copy(windows = emptyList())
        val unknownA = WeChatIdentityFrame.of(noWindow)
        val unknownB = WeChatIdentityFrame.of(noWindow)
        assertEquals("no foreground window means no package", "", unknownA.pkg)
        assertEquals("no foreground window means the sentinel window", -1, unknownA.windowId)
        val unknownProof = proof.copy(binding = unknownA)
        assertEquals(WeChatIdentityStrength.REFUSE, unknownProof.assess(true, unknownB))
        assertNull(unknownProof.strongRoute(true, unknownB))
    }

    @Test
    fun everyNonHostSourceIsAtMostWeak() {
        val proof = fixture("contact-a.synthetic.tsv")
        for (source in listOf(
            WeChatIdentitySource.OCR,
            WeChatIdentitySource.MODEL_TEXT,
            WeChatIdentitySource.TITLE_ONLY,
        )) {
            val copy = proof.copy(source = source)
            assertEquals("$source must not make a strong proof", WeChatIdentityStrength.WEAK, copy.assess(true, copy.binding))
            assertNull(copy.strongRoute(true, copy.binding))
        }
    }

    @Test
    fun templateModelTextMemberCountAndChatBubbleCannotCreateStrongIdentity() {
        val model = fixture("contact-a.synthetic.tsv").copy(source = WeChatIdentitySource.MODEL_TEXT)
        assertEquals(WeChatIdentityStrength.WEAK, model.assess(true, model.binding))
        assertNull(model.strongRoute(true, model.binding))

        val titleOnly = fixture("contact-a.synthetic.tsv").copy(source = WeChatIdentitySource.TITLE_ONLY)
        assertEquals(WeChatIdentityStrength.WEAK, titleOnly.assess(true, titleOnly.binding))

        val untrustedAccount = fixture("contact-a.synthetic.tsv").let { proof ->
            proof.copy(account = proof.account?.copy(source = WeChatIdentitySource.MODEL_TEXT))
        }
        assertEquals(WeChatIdentityStrength.WEAK, untrustedAccount.assess(true, untrustedAccount.binding))
        assertNull(untrustedAccount.strongRoute(true, untrustedAccount.binding))

        val template = chat("微信号: synthetic-account-a", body = "成员数 3")
        val read = WeChatConversation.read(template, proof = model, frame = model.binding)
        assertTrue(read is ConversationRead.Found)
        val route = (read as ConversationRead.Found).ref.route
        assertEquals("wechat-title:微信号: synthetic-account-a", route)
        assertFalse(route.startsWith("wechat-id:v1:"))

        val chatBubble = chat("妈妈", body = "微信号: synthetic-account-a")
        val bubbleRead = WeChatConversation.read(chatBubble, proof = model, frame = model.binding)
        assertTrue(bubbleRead is ConversationRead.Found)
        assertTrue((bubbleRead as ConversationRead.Found).ref.route.startsWith("wechat-title:"))
    }

    @Test
    fun theOldTitleRouteIsNeverAStrongRoute() {
        val read = WeChatConversation.read(chat("妈妈"))
        assertTrue(read is ConversationRead.Found)
        val route = (read as ConversationRead.Found).ref.route
        assertEquals("wechat-title:妈妈", route)
        assertFalse(route.startsWith("wechat-id:v1:"))
        assertEquals(
            "the separate weak reader keeps the title-only route",
            "wechat-title:妈妈",
            (WeChatConversation.readWeakTitle(chat("妈妈")) as ConversationRead.Found).ref.route,
        )
    }

    @Test
    fun noTitleOrUntrustedPageRefusesStrong() {
        val proof = fixture("contact-a.synthetic.tsv")
        assertEquals(WeChatIdentityStrength.REFUSE, proof.assess(false, proof.binding))
        val noTitle = WeChatConversation.read(chat("", body = "x"), proof = proof, frame = proof.binding)
        assertEquals(ConversationRead.Unreadable, noTitle)
    }

    @Test
    fun logsRedactTheAccountAndConversationKey() {
        val proof = fixture("contact-a.synthetic.tsv")
        val line = proof.redactedLog(true, proof.binding)
        assertFalse("raw account leaked: $line", line.contains("synthetic-account-a"))
        assertFalse("raw key leaked: $line", line.contains("synthetic-conversation-a"))
        assertTrue(line.contains("strength=strong"))
        assertTrue(line.contains("kind=contact"))
    }

    @Test
    fun binderAndMediaProducerCloseW2LoopAndRejectForgeriesAndReplays() = kotlinx.coroutines.runBlocking {
        val screen = chat("妈妈")
        val frame = WeChatIdentityFrame.of(screen, leaseId = "lease-a", frameId = "f-1", navigationId = "nav-1")
        val fact = WeChatHostIdentityFact(
            accountRef = "synthetic-account-a",
            kind = WeChatConversationKind.CONTACT,
            keyRef = "synthetic-conversation-a",
            source = WeChatIdentitySource.HOST_NAVIGATION,
            binding = frame,
            capturedAtMs = 1_700_000_000_000L,
        )
        val media = dev.pocketagent.agent.mika.ScreenObservationMedia(
            leaseIdProvider = { "lease-a" },
            weChatIdentityProducer = WeChatIdentityProducer { _, f -> fact.copy(binding = f) },
        )
        val probed = media.probeWeChatIdentity(screen, frameId = "f-1", navigationId = "nav-1")
        assertTrue(probed != null)
        val binder = WeChatIdentityBinder()
        val bound = binder.bind(fact, nowMs = 1_000L)
        assertTrue(bound != null)
        val read = WeChatConversation.read(screen, proof = binder.proofFor(screen, frame, nowMs = 2_000L), frame = frame)
        assertTrue(read is ConversationRead.Found)
        val route = (read as ConversationRead.Found).ref.route
        assertTrue(route.startsWith("wechat-id:v1:"))
        assertFalse(route.contains("synthetic-account-a"))
        assertFalse(route.contains("synthetic-conversation-a"))

        // Reject OCR / MODEL_TEXT / TITLE_ONLY sources in both Binder and ScreenObservationMedia.
        for (badSource in listOf(WeChatIdentitySource.OCR, WeChatIdentitySource.MODEL_TEXT, WeChatIdentitySource.TITLE_ONLY)) {
            assertNull("binder must reject $badSource", binder.bind(fact.copy(source = badSource), nowMs = 1_000L))
            val spoofMedia = dev.pocketagent.agent.mika.ScreenObservationMedia(
                leaseIdProvider = { "lease-a" },
                weChatIdentityProducer = WeChatIdentityProducer { _, f -> fact.copy(source = badSource, binding = f) },
            )
            assertNull("media probe must reject $badSource", spoofMedia.probeWeChatIdentity(screen, frameId = "f-1", navigationId = "nav-1"))
        }

        // Re-bind valid fact, then test cross-frame / cross-window / cross-lease / cross-display / TTL expiry rejections.
        assertTrue(binder.bind(fact, ttlMs = 5_000L, nowMs = 1_000L) != null)
        assertNull(binder.proofFor(screen, frame.copy(frameId = "f-2"), nowMs = 2_000L))
        assertTrue(binder.bind(fact, ttlMs = 5_000L, nowMs = 1_000L) != null)
        assertNull(binder.proofFor(screen, frame.copy(windowId = 99), nowMs = 2_000L))
        assertTrue(binder.bind(fact, ttlMs = 5_000L, nowMs = 1_000L) != null)
        assertNull(binder.proofFor(screen, frame.copy(leaseId = "lease-b"), nowMs = 2_000L))
        assertTrue(binder.bind(fact, ttlMs = 5_000L, nowMs = 1_000L) != null)
        assertNull(binder.proofFor(screen, frame.copy(displayId = 0), nowMs = 2_000L))
        assertTrue(binder.bind(fact, ttlMs = 5_000L, nowMs = 1_000L) != null)
        assertNull(binder.proofFor(screen, frame, nowMs = 6_001L))

        // Unknown window (windowId = -1) & multiple candidates rejected.
        val noWindow = screen.copy(windows = emptyList())
        assertNull(media.probeWeChatIdentity(noWindow, frameId = "f-1", navigationId = "nav-1"))
        assertNull(binder.bind(fact.copy(candidates = setOf("cand-a", "cand-b")), nowMs = 1_000L))
    }

    @Test
    fun binderAndProbeRejectMissingFrameNavigationLeaseIdsBlockedAppAndObservationMismatch() = kotlinx.coroutines.runBlocking {
        val screen = chat("妈妈")
        val validFrame = WeChatIdentityFrame.of(screen, leaseId = "lease-a", frameId = "f-1", navigationId = "nav-1")
        val validFact = WeChatHostIdentityFact(
            accountRef = "synthetic-account-a",
            kind = WeChatConversationKind.CONTACT,
            keyRef = "synthetic-conversation-a",
            source = WeChatIdentitySource.HOST_NAVIGATION,
            binding = validFrame,
            capturedAtMs = 1_700_000_000_000L,
        )
        val media = dev.pocketagent.agent.mika.ScreenObservationMedia(
            leaseIdProvider = { "lease-a" },
            weChatIdentityProducer = WeChatIdentityProducer { _, f -> validFact.copy(binding = f) },
        )
        val binder = WeChatIdentityBinder()

        // C7a: null/blank frameId, navigationId, or virtual-display leaseId must be refused.
        assertNull(media.probeWeChatIdentity(screen, frameId = null, navigationId = "nav-1"))
        assertNull(media.probeWeChatIdentity(screen, frameId = " ", navigationId = "nav-1"))
        assertNull(media.probeWeChatIdentity(screen, frameId = "f-1", navigationId = null))
        assertNull(media.probeWeChatIdentity(screen, frameId = "f-1", navigationId = " "))

        assertNull(binder.bind(validFact.copy(binding = validFrame.copy(frameId = null)), nowMs = 1_000L))
        assertNull(binder.bind(validFact.copy(binding = validFrame.copy(navigationId = null)), nowMs = 1_000L))
        assertNull(binder.bind(validFact.copy(binding = validFrame.copy(leaseId = null)), nowMs = 1_000L))

        val nullFrameProof = validFact.toProof().copy(binding = validFrame.copy(frameId = null, navigationId = null))
        assertEquals(WeChatIdentityStrength.REFUSE, nullFrameProof.assess(true, nullFrameProof.binding))

        // Main display (displayId = 0) allows null leaseId when frameId and navigationId are present.
        val mainScreen = screen.copy(
            displayId = 0,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
            elements = screen.elements.map { it.copy(displayId = 0) },
        )
        val mainFrame = WeChatIdentityFrame.of(mainScreen, leaseId = null, frameId = "f-main", navigationId = "nav-main")
        assertTrue(binder.bind(validFact.copy(binding = mainFrame), nowMs = 1_000L) != null)
        assertTrue(binder.proofFor(mainScreen, mainFrame, nowMs = 2_000L) != null)

        // C7b: proofFor must reject blockedApp=true and mismatched observation display/window.
        assertTrue(binder.bind(validFact, nowMs = 1_000L) != null)
        assertNull(binder.proofFor(screen.copy(blockedApp = true), validFrame, nowMs = 2_000L))

        assertTrue(binder.bind(validFact, nowMs = 1_000L) != null)
        val otherWindowObs = screen.copy(
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 99, displayId = 4)),
        )
        assertNull(binder.proofFor(otherWindowObs, validFrame, nowMs = 2_000L))

        assertTrue(binder.bind(validFact, nowMs = 1_000L) != null)
        val otherDisplayObs = screen.copy(
            displayId = 0,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
        )
        assertNull(binder.proofFor(otherDisplayObs, validFrame, nowMs = 2_000L))
    }

    private fun fixture(name: String): WeChatIdentityProof {
        val values = readResource("wechat-id/synthetic/$name")
        val source = WeChatIdentitySource.valueOf(values.getValue("source"))
        val kind = WeChatConversationKind.valueOf(values.getValue("kind"))
        val account = values["account"].orEmpty().takeIf { it.isNotBlank() }
            ?.let { WeChatAccountScope(it, source) }
        val key = values["key"].orEmpty().takeIf { it.isNotBlank() }
            ?.let { WeChatConversationKey(kind, it) }
        return WeChatIdentityProof(
            account = account,
            conversation = key,
            source = source,
            binding = WeChatIdentityFrame(
                displayId = values.getValue("display").toInt(),
                leaseId = values["lease"],
                windowId = values.getValue("window").toInt(),
                pkg = values.getValue("pkg"),
                frameId = values.getValue("frame"),
                navigationId = values.getValue("navigation"),
            ),
        )
    }

    private fun readResource(path: String): Map<String, String> {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)) { "missing $path" }
        return InputStreamReader(stream, Charsets.UTF_8).use { reader ->
            reader.readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .associate { line ->
                    val key = line.substringBefore('=')
                    key to line.substringAfter('=', "")
                }
        }
    }

    private fun chat(title: String, body: String? = "明天见"): Observation {
        val elements = buildList {
            if (title.isNotEmpty()) add(element("title", ElementRole.TEXT, label = title, bounds = Bounds(300, 80, 800, 160)))
            body?.let { add(element("box", ElementRole.EDIT_TEXT, value = it, bounds = Bounds(100, 2200, 800, 2300))) }
            add(element("send", ElementRole.BUTTON, label = "发送", bounds = Bounds(900, 2200, 1000, 2300)))
        }
        return Observation(
            taskId = "run-1", epoch = 1L, capturedAt = 1_700_000_000_000L, generation = 1, contentVersion = 1,
            incarnation = "synthetic-frame-a", displayId = 4,
            windows = listOf(
                Window(pkg, WindowType.APPLICATION, activity = "com.tencent.mm.ui.chatting.ChattingUI",
                    windowId = 10, displayId = 4),
            ),
            elements = elements,
            channel = "ocr",
        )
    }

    private fun element(ref: String, role: ElementRole, label: String? = null, value: String? = null, bounds: Bounds) =
        Element(
            ref = ref, role = role, label = label, value = value, pkg = pkg,
            windowId = 10, bounds = bounds, displayId = 4,
        )
}
