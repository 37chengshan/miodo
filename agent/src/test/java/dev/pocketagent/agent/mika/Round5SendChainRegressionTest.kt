package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import dev.pocketagent.agent.SendSettled
import dev.pocketagent.agent.crossapp.ApprovalOrigin
import dev.pocketagent.agent.crossapp.ApprovedSend
import dev.pocketagent.agent.crossapp.BubbleReader
import dev.pocketagent.agent.crossapp.ConversationRead
import dev.pocketagent.agent.crossapp.ConversationRef
import dev.pocketagent.agent.crossapp.ConversationReader
import dev.pocketagent.agent.crossapp.DeliveryResult
import dev.pocketagent.agent.crossapp.DraftSendGuard
import dev.pocketagent.agent.crossapp.GenericChatEvidence
import dev.pocketagent.agent.crossapp.OwnerAuth
import dev.pocketagent.agent.crossapp.SendEvidence
import dev.pocketagent.agent.crossapp.SendLedger
import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import dev.pocketagent.secrets.MemoryKeyValueStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Round5SendChainRegressionTest {

    private val now = 1_764_750_000_000L
    private val screenW = 1080
    private val screenH = 2400

    private fun fixedClock(at: () -> Long = { now }): Clock = object : Clock {
        override fun now(): Long = at()
        override fun elapsedRealtime(): Long = at()
    }

    private fun benchChatObservation(
        generation: Long,
        draft: String,
        composerShiftedByIme: Boolean = false,
        extraBubbles: List<Pair<String, Boolean>> = emptyList(),
    ): Observation {
        val pkg = "dev.pocketagent.benchchat"
        val composerTop = if (composerShiftedByIme) 1320 else 2170
        val composerBottom = composerTop + 125
        val els = mutableListOf(
            Element("path:21:0.0", ElementRole.OTHER, label = "返回", pkg = pkg, windowId = 21, bounds = Bounds(22, 165, 143, 286), actionable = true),
            Element("path:21:0.1", ElementRole.TEXT, label = "爸", pkg = pkg, windowId = 21, bounds = Bounds(143, 190, 1036, 261), actionable = false),
            Element("path:21:1.0.0", ElementRole.TEXT, label = "爸：最近工作忙不忙，注意身体", pkg = pkg, windowId = 21, bounds = Bounds(44, 302, 740, 396), actionable = false),
            Element("path:21:1.0.1", ElementRole.TEXT, label = "爸：周末回不回来吃饭？", pkg = pkg, windowId = 21, bounds = Bounds(44, 418, 660, 512), actionable = false),
        )
        extraBubbles.forEachIndexed { idx, (txt, outgoing) ->
            val top = 540 + idx * 120
            val bounds = if (outgoing) Bounds(520, top, 1036, top + 94) else Bounds(44, top, 560, top + 94)
            els += Element("path:21:1.0.${idx + 2}", ElementRole.TEXT, label = txt, pkg = pkg, windowId = 21, bounds = bounds, actionable = false)
        }
        els += Element(
            ref = "path:21:2.0",
            role = ElementRole.EDIT_TEXT,
            label = draft.ifEmpty { "输入消息" },
            value = draft,
            hint = "输入消息",
            pkg = pkg,
            windowId = 21,
            bounds = Bounds(33, composerTop, 860, composerBottom),
            actionable = true,
            focused = draft.isNotEmpty() || composerShiftedByIme,
        )
        els += Element(
            ref = "path:21:2.1",
            role = ElementRole.OTHER,
            label = "发送",
            pkg = pkg,
            windowId = 21,
            bounds = Bounds(882, composerTop, 1047, composerBottom),
            actionable = true,
        )
        return Observation(
            taskId = "t5-bench",
            epoch = 1L,
            capturedAt = now + generation,
            generation = generation,
            contentVersion = generation,
            incarnation = "inc-t5",
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 21, bounds = Bounds(0, 0, screenW, screenH))),
            elements = els,
        )
    }

    @Test
    fun t5BenchChatFullSendChainPreservesImeAliasWritesLedgerRequiresApprovalAndBlocksDuplicates() = runBlocking {
        val pkg = "dev.pocketagent.benchchat"
        val replyText = "爸，我这边挺好的，周末回家吃饭，您也注意身体"
        val conversations = ConversationReader { obs -> GenericChatEvidence.conversation(obs) }
        val bubbles = BubbleReader { el -> GenericChatEvidence.bubbleDirection(el, screenWidth = screenW, screenHeight = screenH) }
        val ledger = SendLedger(MemoryKeyValueStore()) { now }

        assertEquals(
            ConversationRead.Found(ConversationRef("dev.pocketagent.benchchat", null, "chat-title:爸")),
            GenericChatEvidence.conversation(benchChatObservation(1L, draft = replyText)),
        )

        var approvedDraft: ApprovedSend? = null
        var handsOffMode = false
        var authOrigin: ApprovalOrigin = ApprovalOrigin.Owner
        var authDecision: AuthResult = AuthResult.SUCCESS
        var commits = 0
        var ledgerPendingAtCommit = false

        var liveObs = benchChatObservation(generation = 1L, draft = "")
        val sendSettled = SendSettled()
        val guard = DraftSendGuard(
            approved = { approvedDraft },
            handsOff = { handsOffMode },
            ledger = ledger,
            conversations = conversations,
            bubbles = bubbles,
            ownerAuth = OwnerAuth { authOrigin },
            requireProvenConversation = true,
            record = { approvedDraft = it },
        )

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t5-bench",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = pkg,
                recipientRef = "$pkg:id/title",
                epoch = 1L,
                sendGuard = guard,
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = liveObs
            },
            inputBackend = object : InputBackend {
                override fun prepare(request: ActionRequest, sensitive: Boolean, policy: InputPolicy, cancelled: () -> Boolean): InputPreparationResult =
                    InputPreparationResult.Ready(object : InputPreparation { override val description: String = "${request.params}:${request.target.ref}" })

                override fun commit(preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        if (preparation.description.contains("SetText")) {
                            liveObs = benchChatObservation(generation = liveObs.generation + 1, draft = replyText, composerShiftedByIme = true)
                            return ActionResult(ActionStatus.COMPLETED, "set_text")
                        }
                        commits++
                        ledgerPendingAtCommit = approvedDraft?.let { ledger.read(it.ledgerKey) != null } == true
                        liveObs = benchChatObservation(
                            generation = liveObs.generation + 1,
                            draft = "",
                            composerShiftedByIme = false,
                            extraBubbles = listOf(replyText to true),
                        )
                        return ActionResult(ActionStatus.COMPLETED, "accessibility_click")
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult {
                    assertTrue("must be Send approval", approval.isSend)
                    assertEquals("爸", approval.effectDigest.recipient)
                    assertEquals(replyText, approval.effectDigest.body)
                    return authDecision
                }
            },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )

        val settleWrapped = sendSettled.wrap { _, before, after ->
            val draft = approvedDraft ?: return@wrap LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unknown")
            if (after == null) return@wrap LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unknown")
            val s = ledger.settle(draft, before, after, bubbles, conversations)
            if (s.result == DeliveryResult.Delivered) LoopResult.Done("已发送", receipt = true)
            else LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unknown")
        }

        val port = GateScreenPort(
            engine = engine,
            displayId = MAIN_DISPLAY_ID,
            packageName = pkg,
            runId = "t5-bench",
            clock = { now },
            observe = { liveObs },
            observeLight = { liveObs.copy(epoch = 0L, generation = 0L) },
            latestStamp = { liveObs.stamp() },
            waiter = ScreenQuietWaiter(contentVersion = { null }, sleep = {}),
            settleSend = { approval, before, after -> settleWrapped(approval.approvalId, before, after) },
            onUnsettledSendAttempt = { reason -> sendSettled.noteUnsettledAttempt(reason) },
        )

        val snap = port.snapshot()
        val inputAlias = snap.elements.first { it.editable }.ref
        val sendAlias = snap.elements.first { it.name == "发送" }.ref

        assertTrue(port.typeText(inputAlias, snap.snapshotId, replyText) is MikaActionResult.Ok)
        assertEquals("IME adjustResize must preserve @eN alias during peek()", sendAlias, port.peek().elements.first { it.name == "发送" }.ref)
        assertEquals("send_requires_single_action", (port.doubleTapRef(sendAlias, snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(0, commits)

        handsOffMode = true
        authOrigin = ApprovalOrigin.Automatic
        assertEquals("send_not_approved", (port.tapRef(sendAlias, snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(0, commits)

        handsOffMode = false
        authOrigin = ApprovalOrigin.Owner
        authDecision = AuthResult.CANCEL
        assertEquals("auth_cancel", (port.tapRef(sendAlias, snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(0, commits)
        assertEquals(LoopResult.HandedBack(LoopHandback.DECLINED, "auth_cancel"), sendSettled.verdict(LoopResult.Done("已发好"), sendsMessage = true))

        authDecision = AuthResult.EXPIRED
        assertEquals("approval_expired", (port.tapRef(sendAlias, snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(0, commits)
        assertEquals(LoopResult.HandedBack(LoopHandback.OWNER_TIMEOUT, "approval_expired"), sendSettled.verdict(LoopResult.Done("已发好"), sendsMessage = true))

        authDecision = AuthResult.SUCCESS
        val freshSnap = port.snapshot()
        val okSend = port.tapRef(freshSnap.elements.first { it.name == "发送" }.ref, freshSnap.snapshotId) as MikaActionResult.Ok
        assertEquals(true, okSend.settled)
        assertTrue("SendLedger must write PENDING before physical commit", ledgerPendingAtCommit)
        assertEquals(1, commits)
        assertEquals(LoopResult.Done("已替您回复爸爸"), sendSettled.verdict(LoopResult.Done("已替您回复爸爸"), sendsMessage = true))

        liveObs = benchChatObservation(generation = 10L, draft = replyText, extraBubbles = listOf(replyText to true))
        val dupSnap = port.snapshot()
        val dupRes = port.tapRef(dupSnap.elements.first { it.name == "发送" }.ref, dupSnap.snapshotId) as MikaActionResult.Failed
        assertEquals("send_already_pending", dupRes.reason)
        assertEquals(1, commits)
    }

    @Test
    fun codexP0EditorActionEnterInChatComposerRequiresSendApprovalWhileSearchUrlAndSmsToStayExempt() = runBlocking {
        val pkg = "dev.pocketagent.benchchat"
        val replyText = "爸，注意保暖"
        val obs = benchChatObservation(generation = 2L, draft = replyText, composerShiftedByIme = true)

        val enterComposerReq = ActionRequest(
            actionId = "a-enter",
            toolCallId = "c-enter",
            observationGeneration = 2L,
            target = ActionTarget("path:21:2.0", pkg, 21, WindowType.APPLICATION, ElementRole.EDIT_TEXT, replyText),
            params = ActionParams.EditorAction("enter"),
            deadline = now + 10_000L,
        )
        assertTrue(SendEvidence.isSendClass(enterComposerReq, obs))
        assertTrue(SendEvidence.isSendClass(enterComposerReq.copy(params = ActionParams.EditorAction("search")), obs))

        val smsToObs = Observation(
            taskId = "sms-to", epoch = 1L, capturedAt = now, generation = 1L,
            windows = listOf(Window("com.google.android.apps.messaging", WindowType.APPLICATION, windowId = 31, bounds = Bounds(0, 0, screenW, screenH))),
            elements = listOf(Element("com.google.android.apps.messaging:id/recipient_text_view", ElementRole.EDIT_TEXT, label = "To", value = "13800138000", hint = "To", pkg = "com.google.android.apps.messaging", windowId = 31, bounds = Bounds(40, 140, 1000, 240), actionable = true, focused = true)),
        )
        assertFalse(SendEvidence.isSendClass(enterComposerReq.copy(target = ActionTarget("com.google.android.apps.messaging:id/recipient_text_view", "com.google.android.apps.messaging", 31, WindowType.APPLICATION, ElementRole.EDIT_TEXT, "13800138000")), smsToObs))

        val chromeObs = Observation(
            taskId = "chrome", epoch = 1L, capturedAt = now, generation = 1L,
            windows = listOf(Window("com.android.chrome", WindowType.APPLICATION, windowId = 41, bounds = Bounds(0, 0, screenW, screenH))),
            elements = listOf(Element("com.android.chrome:id/url_bar", ElementRole.EDIT_TEXT, label = "https://example.com", value = "https://example.com", pkg = "com.android.chrome", windowId = 41, bounds = Bounds(80, 110, 1000, 210), actionable = true, focused = true)),
        )
        assertFalse(SendEvidence.isSendClass(enterComposerReq.copy(target = ActionTarget("com.android.chrome:id/url_bar", "com.android.chrome", 41, WindowType.APPLICATION, ElementRole.EDIT_TEXT, "https://example.com")), chromeObs))

        val searchObs = Observation(
            taskId = "settings-search", epoch = 1L, capturedAt = now, generation = 1L,
            windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 51, bounds = Bounds(0, 0, screenW, screenH))),
            elements = listOf(Element("com.android.settings:id/search_src_text", ElementRole.EDIT_TEXT, label = "字体大小", value = "字体大小", hint = "搜索设置项", pkg = "com.android.settings", windowId = 51, bounds = Bounds(80, 120, 1000, 220), actionable = true, focused = true, searchField = true)),
        )
        assertFalse(SendEvidence.isSendClass(enterComposerReq.copy(target = ActionTarget("com.android.settings:id/search_src_text", "com.android.settings", 51, WindowType.APPLICATION, ElementRole.EDIT_TEXT, "字体大小")), searchObs))

        val multiFieldObs = Observation(
            taskId = "form", epoch = 1L, capturedAt = now, generation = 1L,
            windows = listOf(Window("com.example.notes", WindowType.APPLICATION, windowId = 61, bounds = Bounds(0, 0, screenW, screenH))),
            elements = listOf(
                Element("path:61:0.0", ElementRole.BUTTON, label = "返回", pkg = "com.example.notes", windowId = 61, bounds = Bounds(20, 100, 120, 200), actionable = true),
                Element("path:61:0.1", ElementRole.TEXT, label = "新建联系人", pkg = "com.example.notes", windowId = 61, bounds = Bounds(160, 115, 600, 185)),
                Element("path:61:1.0", ElementRole.EDIT_TEXT, label = "姓名", value = "张三", hint = "姓名", pkg = "com.example.notes", windowId = 61, bounds = Bounds(40, 400, 1040, 520), actionable = true),
                Element("path:61:1.1", ElementRole.EDIT_TEXT, label = "备注", value = "同事", hint = "备注", pkg = "com.example.notes", windowId = 61, bounds = Bounds(40, 560, 1040, 680), actionable = true, focused = true),
            ),
        )
        assertFalse(SendEvidence.isSendClass(enterComposerReq.copy(target = ActionTarget("path:61:1.1", "com.example.notes", 61, WindowType.APPLICATION, ElementRole.EDIT_TEXT, "同事")), multiFieldObs))

        val conversations = ConversationReader { o -> GenericChatEvidence.conversation(o) }
        val bubbles = BubbleReader { el -> GenericChatEvidence.bubbleDirection(el, screenWidth = screenW, screenHeight = screenH) }
        val ledger = SendLedger(MemoryKeyValueStore()) { now }
        var approvedDraft: ApprovedSend? = null
        var handsOff = true
        var origin: ApprovalOrigin = ApprovalOrigin.Automatic
        var commits = 0
        var authAsked = 0
        var liveObs = obs

        val guard = DraftSendGuard(
            approved = { approvedDraft },
            handsOff = { handsOff },
            ledger = ledger,
            conversations = conversations,
            bubbles = bubbles,
            ownerAuth = OwnerAuth { origin },
            requireProvenConversation = true,
            record = { approvedDraft = it },
        )
        val engine = ApprovalEngine(
            config = EngineConfig(taskId = "t5-bench", ownPackage = "dev.pocketagent.appui.proto", targetPackage = pkg, recipientRef = "$pkg:id/title", epoch = 1L, sendGuard = guard),
            observationBackend = object : ObservationBackend { override fun observe(taskId: String, epoch: Long): Observation = liveObs },
            inputBackend = object : InputBackend {
                override fun prepare(request: ActionRequest, sensitive: Boolean, policy: InputPolicy, cancelled: () -> Boolean): InputPreparationResult =
                    InputPreparationResult.Ready(object : InputPreparation { override val description: String = request.params.toString() })
                override fun commit(preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        commits++
                        liveObs = benchChatObservation(generation = 3L, draft = "", extraBubbles = listOf(replyText to true))
                        return ActionResult(ActionStatus.COMPLETED, "ime_enter")
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult {
                    authAsked++
                    assertTrue(approval.isSend)
                    assertTrue(approval.requiresHumanConfirmation)
                    assertEquals("爸", approval.effectDigest.recipient)
                    assertEquals(replyText, approval.effectDigest.body)
                    return AuthResult.SUCCESS
                }
            },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        val port = GateScreenPort(
            engine = engine, displayId = MAIN_DISPLAY_ID, packageName = pkg, runId = "t5-enter",
            clock = { now }, observe = { liveObs }, latestStamp = { liveObs.stamp() },
            waiter = ScreenQuietWaiter(contentVersion = { null }, sleep = {}),
            settleSend = { _, before, after ->
                val d = approvedDraft ?: return@GateScreenPort LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unknown")
                if (after == null) return@GateScreenPort LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unknown")
                if (ledger.settle(d, before, after, bubbles, conversations).result == DeliveryResult.Delivered) {
                    LoopResult.Done("sent", receipt = true)
                }
                else LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unknown")
            },
        )

        port.snapshot()
        assertEquals("send_not_approved", (port.pressKey(66) as MikaActionResult.Failed).reason)
        assertEquals(1, authAsked)
        assertEquals(0, commits)

        handsOff = false
        origin = ApprovalOrigin.Owner
        val approvedEnter = port.pressKey(66) as MikaActionResult.Ok
        assertEquals(true, approvedEnter.settled)
        // Two distinct tool calls above. Each requests at most one card and only the owner-confirmed call commits.
        assertEquals(2, authAsked)
        assertEquals(1, commits)
    }

    @Test
    fun tapXYDetectsStaleShiftedControlAndTargetIdentityChangeWithZeroCommits() = runBlocking {
        val pkg = "dev.pocketagent.benchchat"
        var liveObs = benchChatObservation(generation = 1L, draft = "你好", composerShiftedByIme = false)
        var commits = 0
        val engine = ApprovalEngine(
            config = EngineConfig(taskId = "t5-bench", ownPackage = "dev.pocketagent.appui.proto", targetPackage = pkg, recipientRef = "$pkg:id/title", epoch = 1L),
            observationBackend = object : ObservationBackend { override fun observe(taskId: String, epoch: Long): Observation = liveObs },
            inputBackend = object : InputBackend {
                override fun prepare(request: ActionRequest, sensitive: Boolean, policy: InputPolicy, cancelled: () -> Boolean): InputPreparationResult =
                    InputPreparationResult.Ready(object : InputPreparation { override val description: String = "tap" })
                override fun commit(preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        commits++
                        return ActionResult(ActionStatus.COMPLETED, "tap")
                    }
                }
            },
            authenticator = object : Authenticator { override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        val port = GateScreenPort(engine = engine, displayId = MAIN_DISPLAY_ID, packageName = pkg, runId = "t5-xy", clock = { now }, observe = { liveObs }, latestStamp = { liveObs.stamp() })
        port.snapshot()

        liveObs = benchChatObservation(generation = 2L, draft = "你好", composerShiftedByIme = true)
        assertEquals("snapshot_stale", (port.tapXY(950, 1380) as MikaActionResult.Failed).reason)
        assertEquals(0, commits)

        liveObs = liveObs.copy(
            generation = 3L,
            elements = liveObs.elements + Element("path:21:9.9", ElementRole.BUTTON, label = "立即发送", pkg = pkg, windowId = 21, bounds = Bounds(300, 2150, 700, 2295), actionable = true),
        )
        assertEquals("target_identity_changed", (port.tapXY(450, 2220) as MikaActionResult.Failed).reason)
        assertEquals(0, commits)
    }
}
