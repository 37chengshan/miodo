package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M08a: a send is the approval, the recipient and the words — all three, at the moment of the tap — and the
 * evidence afterwards says "delivered", "not sent", or "I cannot tell you".
 *
 * The cases here are the ways a message goes to the wrong place or the app claims a success it does not have.
 */
class SendEvidenceTest {

    private val chatPkg = "com.tencent.mm"
    private val therapistPkg = "com.eg.therapy"
    private val now = 1_700_000_000_000L

    private fun element(ref: String, role: ElementRole, label: String? = null, value: String? = null, pkg: String = chatPkg) =
        Element(
            ref = ref, role = role, label = label, value = value, pkg = pkg, windowId = 10,
            bounds = Bounds(0, 0, 700, 100),
        )

    private fun chat(
        recipient: String = "妈妈",
        body: String? = "明天 18°C 多云，记得带伞",
        bubbles: List<String> = emptyList(),
        pkg: String = chatPkg,
        taskId: String = "run-1",
        epoch: Long = 1L,
    ): Observation = Observation(
        taskId = taskId,
        epoch = epoch,
        capturedAt = now,
        generation = 1,
        contentVersion = 1,
        incarnation = "inc",
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
        elements = buildList {
            add(element("title", ElementRole.TEXT, label = recipient, pkg = pkg))
            if (body != null) add(element("box", ElementRole.EDIT_TEXT, value = body, pkg = pkg))
            // M08c: bubbles carry their direction; only outgoing ones are this send's proof.
            bubbles.forEachIndexed { i, text -> add(element("out:$i", ElementRole.TEXT, label = text, pkg = pkg)) }
            // The send button exists in every screen: the guard classifies it from this label.
            add(element("send", ElementRole.BUTTON, label = "发送", pkg = pkg))
        },
    )

    private fun approved(
        recipient: String = "妈妈",
        body: String = "明天 18°C 多云，记得带伞",
        pkg: String = chatPkg,
        runId: String = "run-1",
        approvalId: String? = "ap-1",
        epoch: Long = 1L,
        screenSourced: Boolean = false,
    ) = ApprovedSend(
        runId = runId, approvalId = approvalId, epoch = epoch, pkg = pkg, recipientRef = "title",
        recipient = recipient, body = body, screenSourced = screenSourced,
    )

    @Test
    fun sameDisplayDifferentConversationConsumesNoApproval() {
        // The same app, the same screen, the same words — and the conversation was switched behind the approval.
        // A tap on send here would post the private draft into someone else's chat.
        val draft = approved(recipient = "妈妈")
        val elsewhere = chat(recipient = "爸爸")

        val verdict = SendEvidence.verifyDraft(draft, elsewhere)
        assertTrue(verdict is SendCheck.Refused)
        assertEquals(SendProblem.WrongConversation, (verdict as SendCheck.Refused).problem)

        // "Consumes no approval": the check is a comparison, not a ticket. The very same draft still passes on
        // its own conversation, so a refused attempt has spent nothing.
        assertEquals(SendCheck.Passed, SendEvidence.verifyDraft(draft, chat(recipient = "妈妈")))
    }

    @Test
    fun bodyChangedNeedsNewApproval() {
        val draft = approved()
        // One character is enough: the owner approved the words, and these are not the words.
        val edited = chat(body = "明天 25°C 晴，记得带伞")
        val verdict = SendEvidence.verifyDraft(draft, edited)
        assertEquals(SendProblem.BodyChanged, (verdict as SendCheck.Refused).problem)

        // Whitespace folding is allowed (a box re-wraps text), the words are not.
        assertEquals(SendCheck.Passed, SendEvidence.verifyDraft(draft, chat(body = "明天  18°C 多云，记得带伞 ")))
    }

    @Test
    fun aDraftFromAnotherRunOrAppIsStaleOrWrong() {
        val draft = approved()
        assertEquals(
            SendProblem.StaleApproval,
            (SendEvidence.verifyDraft(draft, chat(taskId = "run-2")) as SendCheck.Refused).problem,
        )
        assertEquals(
            SendProblem.StaleApproval,
            (SendEvidence.verifyDraft(draft, chat(epoch = 2)) as SendCheck.Refused).problem,
        )
        assertEquals(
            SendProblem.WrongApp,
            (SendEvidence.verifyDraft(draft, chat(pkg = therapistPkg)) as SendCheck.Refused).problem,
        )
        // No input box at all: nothing to compare, so nothing may be sent.
        assertEquals(
            SendProblem.Unreadable,
            (SendEvidence.verifyDraft(draft, chat(body = null)) as SendCheck.Refused).problem,
        )
    }

    @Test
    fun draftDisappearingIsNotDelivery() {
        // The tap happened, the box is empty, and no new bubble carries the words: this is the exact shape of a
        // failed send, a redraw or a crash. Calling it delivered would tell the owner a message they cannot see.
        val before = chat()
        val after = chat(body = null)
        assertEquals(DeliveryResult.Unknown, SendEvidence.classifyPostSend(before, after))

        // A new bubble *and* an empty box is delivery.
        assertEquals(
            DeliveryResult.Delivered,
            SendEvidence.classifyPostSend(before, chat(body = null, bubbles = listOf("hi", "明天 18°C 多云，记得带伞"))),
        )
        // A new bubble but the box still holds the words: something was sent, but not necessarily this draft.
        assertEquals(
            DeliveryResult.Unknown,
            SendEvidence.classifyPostSend(before, chat(bubbles = listOf("明天 18°C 多云，记得带伞"))),
        )
        // The box still holds the words and nothing new appeared: the tap did not send.
        assertEquals(DeliveryResult.NotSent, SendEvidence.classifyPostSend(before, chat()))
        // The app changed under the tap: nothing on the new screen says what happened.
        assertEquals(
            DeliveryResult.Unknown,
            SendEvidence.classifyPostSend(before, chat(pkg = therapistPkg)),
        )
    }

    @Test
    fun outcomeUnknownNeverReplaysAfterReconnect() {
        val store = MemoryKeyValueStore()
        val key = "run-1:act-send"
        // The tap was made and the screen could not answer.
        val result = SendEvidence.classifyPostSend(chat(), chat(body = null))
        assertEquals(DeliveryResult.Unknown, result)

        SendLedger(store) { now }.record(key, result)
        // A reconnect is a new process with the same store: the unconfirmed send must not be retried.
        val afterReconnect = SendLedger(store) { now }
        assertEquals(DeliveryResult.Unknown, afterReconnect.outcome(key))
        assertFalse("an unknown send is never replayed", afterReconnect.mayRetry(key))
        assertEquals(listOf(key), afterReconnect.unconfirmed())

        // The one outcome that may be retried is the one that says nothing went.
        afterReconnect.record(key, DeliveryResult.NotSent)
        assertTrue("a send that did not happen may be tried once more", afterReconnect.mayRetry(key))
        assertEquals(emptyList<String>(), afterReconnect.unconfirmed())
    }

    @Test
    fun screenSourcedDraftAlwaysRequiresApprovalInHandsOff() {
        // Hands-off may approve an ordinary draft — that is what the mode is for.
        assertFalse(SendEvidence.requiresOwnerCard(approved(screenSourced = false), handsOff = true))
        // A draft assembled from another app's screen is never auto-approved: the owner sees it once, whatever
        // the mode is. The automatic mode's promise is "you need not watch every step", not "you need not see
        // what it sends".
        assertTrue(SendEvidence.requiresOwnerCard(approved(screenSourced = true), handsOff = true))
        assertTrue(SendEvidence.requiresOwnerCard(approved(screenSourced = true), handsOff = false))
        assertTrue(SendEvidence.requiresOwnerCard(approved(screenSourced = false), handsOff = false))
    }

    @Test
    fun theSendClassIsThePressAndNeverTheTyping() {
        val tapSend = dev.pocketagent.contracts.ActionRequest(
            actionId = "a1", toolCallId = "c1", observationGeneration = 1,
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "send", pkg = chatPkg, windowId = 10, windowType = WindowType.APPLICATION,
                role = ElementRole.BUTTON, label = null,
            ),
            params = dev.pocketagent.contracts.ActionParams.Tap,
            deadline = 0L,
        )
        assertTrue("a tap on the send button is a send", SendEvidence.isSendClass(tapSend, chat()))
        // Typing into the box is not a send, and neither is an editor action that searches.
        assertFalse(
            SendEvidence.isSendClass(
                tapSend.copy(params = dev.pocketagent.contracts.ActionParams.SetText("hi"), target = tapSend.target.copy(ref = "box")),
                chat(),
            ),
        )
        assertFalse(
            SendEvidence.isSendClass(tapSend.copy(params = dev.pocketagent.contracts.ActionParams.EditorAction("search")), chat()),
        )
        assertTrue(
            SendEvidence.isSendClass(tapSend.copy(params = dev.pocketagent.contracts.ActionParams.EditorAction("send")), chat()),
        )
    }

    @Test
    fun theGuardsHandsOffRuleRefusesAScreenSourcedSendWithoutACard() {
        // `requiresOwnerCard` is the rule; this is the mechanism that enforces it at the send. A screen-sourced
        // draft and an *automatic* approval (no owner's SUCCESS) must not go.
        val draft = approved(screenSourced = true)
        val guard = DraftSendGuard({ draft }, handsOff = { true })
        val request = dev.pocketagent.contracts.ActionRequest(
            actionId = "a1", toolCallId = "c1", observationGeneration = 1,
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "send", pkg = chatPkg, windowId = 10, windowType = WindowType.APPLICATION,
                role = ElementRole.BUTTON, label = null,
            ),
            params = dev.pocketagent.contracts.ActionParams.Tap, deadline = 0L,
        )
        val auto = dev.pocketagent.contracts.Approval(
            approvalId = "ap-1", taskId = "run-1", epoch = 1L, ttl = now + 60_000,
            action = request,
            targetDigest = dev.pocketagent.contracts.TargetDigest(chatPkg, 10, "send", ElementRole.BUTTON, null, "x"),
            effectDigest = dev.pocketagent.contracts.EffectDigests.compute("妈妈", draft.body),
            authResult = null,
        )
        assertEquals(
            SendProblem.NotApproved,
            guard.check(request, chat(), auto),
        )
        // M08b: even a SUCCESS in hands-off is the *automatic* approver's, not the owner's — the mode skipped the
        // card — so the screen-sourced draft is still refused. That is the difference this fix makes: the auto path
        // can never carry words the owner has not seen.
        assertEquals(
            SendProblem.NotApproved,
            guard.check(request, chat(), auto.copy(authResult = dev.pocketagent.contracts.AuthResult.SUCCESS)),
        )
        // An ordinary (non-screen-sourced) draft is what hands-off is for.
        val ordinary = DraftSendGuard({ approved(screenSourced = false) }, handsOff = { true })
        assertEquals(null, ordinary.check(request, chat(), auto))
    }

    @Test
    fun unlabeledSendButtonWithHintOrSendResourceIdTriggersSendGuardAndNeverBypassesInHandsOff() {
        val smsPkg = "com.android.mms"
        val sendHints = listOf(
            element("$smsPkg:id/send_btn", ElementRole.IMAGE, label = null, pkg = smsPkg).copy(hint = "发送"),
            element("$smsPkg:id/send_btn", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/btn_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/send_message", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/button_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/tv_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/send_button", ElementRole.IMAGE, label = null, pkg = smsPkg),
        )
        for (btn in sendHints) {
            val screen = Observation(
                taskId = "run-1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
                incarnation = "inc", windows = listOf(Window(smsPkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
                elements = listOf(btn),
            )
            val tapReq = dev.pocketagent.contracts.ActionRequest(
                actionId = "a1", toolCallId = "c1", observationGeneration = 1,
                target = dev.pocketagent.contracts.ActionTarget(
                    ref = btn.ref, pkg = smsPkg, windowId = 10, windowType = WindowType.APPLICATION,
                    role = btn.role, label = null,
                ),
                params = dev.pocketagent.contracts.ActionParams.Tap,
                deadline = Long.MAX_VALUE,
            )
            assertTrue("unlabeled ${btn.ref} must be classified as send", SendEvidence.isSendClass(tapReq, screen))
            assertTrue(
                "TapAt on unlabeled ${btn.ref} must also be classified as send",
                SendEvidence.isSendClass(
                    tapReq.copy(params = dev.pocketagent.contracts.ActionParams.TapAt(100, 50)),
                    screen,
                ),
            )
        }

        // End-to-end ApprovalEngine + DraftSendGuard(handsOff=true) + SendLedger: missing context MUST refuse
        // `effect_unobservable` with 0 physical injections (never fall into GenericSensitiveAction).
        val btn = sendHints.first()
        val missingContextScreen = Observation(
            taskId = "run-1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
            incarnation = "inc", windows = listOf(Window(smsPkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
            elements = listOf(btn),
        )
        val store = MemoryKeyValueStore()
        val ledger = SendLedger(store) { now }
        var draft: ApprovedSend? = null
        val guard = DraftSendGuard(
            approved = { draft },
            handsOff = { true },
            ledger = ledger,
            ownerAuth = OwnerAuth { ApprovalOrigin.Automatic },
            record = { draft = it },
        )
        var injections = 0
        val inputBackend = object : dev.pocketagent.contracts.InputBackend {
            override fun prepare(
                request: dev.pocketagent.contracts.ActionRequest,
                sensitive: Boolean,
                policy: dev.pocketagent.contracts.InputPolicy,
                cancelled: () -> Boolean,
            ): dev.pocketagent.contracts.InputPreparationResult =
                dev.pocketagent.contracts.InputPreparationResult.Ready(
                    object : dev.pocketagent.contracts.InputPreparation {
                        override val description: String = "tap"
                    },
                )

            override fun rebind(
                preparation: dev.pocketagent.contracts.InputPreparation,
                finalObservation: Observation,
            ): dev.pocketagent.contracts.InputPreparationResult =
                dev.pocketagent.contracts.InputPreparationResult.Ready(preparation)

            override fun commit(
                preparation: dev.pocketagent.contracts.InputPreparation,
                policy: dev.pocketagent.contracts.InputPolicy,
                guard: () -> Boolean,
            ): dev.pocketagent.contracts.InputCommit {
                injections++
                return object : dev.pocketagent.contracts.InputCommit {
                    override fun awaitResult(): dev.pocketagent.contracts.ActionResult =
                        dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "ok")
                }
            }
        }
        val authStub = object : dev.pocketagent.contracts.Authenticator {
            override fun requestAuth(approval: dev.pocketagent.contracts.Approval): dev.pocketagent.contracts.AuthResult =
                dev.pocketagent.contracts.AuthResult.SUCCESS
        }
        val engine = dev.pocketagent.engine.ApprovalEngine(
            dev.pocketagent.engine.EngineConfig(
                taskId = "run-1", ownPackage = "dev.pocketagent.own", targetPackage = smsPkg,
                recipientRef = SmsEvidence.RECIPIENT_REF, epoch = 1L, sendGuard = guard,
            ),
            object : dev.pocketagent.contracts.ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = missingContextScreen
            },
            inputBackend,
            authStub,
            object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = now
                override fun elapsedRealtime(): Long = now
            },
            dev.pocketagent.journal.InMemoryJournalStore(),
        )
        val tapBtn = dev.pocketagent.contracts.ActionRequest(
            actionId = "a-send-unlabeled", toolCallId = "c-send-unlabeled", observationGeneration = 1,
            target = dev.pocketagent.contracts.ActionTarget(
                ref = btn.ref, pkg = smsPkg, windowId = 10, windowType = WindowType.APPLICATION,
                role = btn.role, label = null,
            ),
            params = dev.pocketagent.contracts.ActionParams.Tap,
            deadline = Long.MAX_VALUE,
        )
        val flow = engine.submit(tapBtn)
        assertEquals(dev.pocketagent.engine.TaskState.HANDOFF, flow.state)
        assertEquals("effect_unobservable", flow.action.reason)
        assertEquals(0, injections)
        assertTrue(ledger.unconfirmed().isEmpty())

        // With conversation context, unlabeled send_btn must enter ApprovalContract.Send and write SendLedger.beginDispatch
        // (and under handsOff + Automatic ownerAuth, DraftSendGuard must refuse it rather than auto-sending).
        val vivo = SmsEvidence.forPackage(smsPkg)
        val fullBefore = vivo.withEvidence(
            Observation(
                taskId = "run-2", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
                incarnation = "inc", windows = listOf(Window(smsPkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
                elements = listOf(
                    element("$smsPkg:id/recipients_editor", ElementRole.EDIT_TEXT, value = "13800138000", pkg = smsPkg),
                    element("$smsPkg:id/embedded_text_editor", ElementRole.EDIT_TEXT, value = "今晚见", pkg = smsPkg),
                    btn,
                ),
            ),
        )
        val autoLedger = SendLedger(MemoryKeyValueStore()) { now }
        var autoDraft: ApprovedSend? = null
        val autoGuard = DraftSendGuard(
            approved = { autoDraft },
            handsOff = { true },
            ledger = autoLedger,
            conversations = vivo.conversations(),
            ownerAuth = OwnerAuth { ApprovalOrigin.Automatic },
            record = { autoDraft = it },
        )
        val autoEngine = dev.pocketagent.engine.ApprovalEngine(
            dev.pocketagent.engine.EngineConfig(
                taskId = "run-2", ownPackage = "dev.pocketagent.own", targetPackage = smsPkg,
                recipientRef = SmsEvidence.RECIPIENT_REF, epoch = 1L, sendGuard = autoGuard,
            ),
            object : dev.pocketagent.contracts.ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = fullBefore
            },
            inputBackend,
            authStub,
            object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = now
                override fun elapsedRealtime(): Long = now
            },
            dev.pocketagent.journal.InMemoryJournalStore(),
        )
        val autoFlow = autoEngine.submit(tapBtn)
        assertEquals(dev.pocketagent.engine.TaskState.REJECTED, autoFlow.state)
        assertEquals(SendProblem.NotApproved.wire, autoFlow.action.reason)
        assertEquals(0, injections)

        // When owner confirms, SendLedger.beginDispatch records the write-ahead lock before dispatch.
        val ownerLedger = SendLedger(MemoryKeyValueStore()) { now }
        var ownerDraft: ApprovedSend? = null
        val ownerGuard = DraftSendGuard(
            approved = { ownerDraft },
            handsOff = { true },
            ledger = ownerLedger,
            conversations = vivo.conversations(),
            ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
            record = { ownerDraft = it },
        )
        val ownerEngine = dev.pocketagent.engine.ApprovalEngine(
            dev.pocketagent.engine.EngineConfig(
                taskId = "run-2", ownPackage = "dev.pocketagent.own", targetPackage = smsPkg,
                recipientRef = SmsEvidence.RECIPIENT_REF, epoch = 1L, sendGuard = ownerGuard,
            ),
            object : dev.pocketagent.contracts.ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = fullBefore
            },
            inputBackend,
            authStub,
            object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = now
                override fun elapsedRealtime(): Long = now
            },
            dev.pocketagent.journal.InMemoryJournalStore(),
        )
        ownerEngine.submit(tapBtn)
        assertEquals(1, injections)
        assertEquals(1, ownerLedger.unconfirmed().size)
    }

    @Test
    fun cjkAndMixedAsciiSpacingIsNormalizedWhilePureAsciiWordSpacesRemainSignificant() {
        val draftMixed = approved(body = "请帮我把明天上午九点的API评审改到3点")
        val spacedMixed = chat(body = "请帮我把明天上午九点的 API评审改到3点")
        assertEquals(SendCheck.Passed, SendEvidence.verifyDraft(draftMixed, spacedMixed))

        val draftAscii = approved(body = "hello world")
        assertEquals(SendCheck.Passed, SendEvidence.verifyDraft(draftAscii, chat(body = "hello  world")))
        val collapsedAscii = SendEvidence.verifyDraft(draftAscii, chat(body = "helloworld"))
        assertTrue(collapsedAscii is SendCheck.Refused)
        assertEquals(SendProblem.BodyChanged, (collapsedAscii as SendCheck.Refused).problem)
    }

    @Test
    fun nonPrefixChineseSendPhrasesAndCommonSendIconIdsAreCaughtAndProtectedBySendLedger() {
        val smsPkg = dev.pocketagent.engine.SmsObservationEvidence.VIVO_PACKAGE
        val sendControls = listOf(
            element("$smsPkg:id/custom_btn", ElementRole.BUTTON, label = "点击发送", pkg = smsPkg),
            element("$smsPkg:id/custom_btn", ElementRole.BUTTON, label = "确认发送", pkg = smsPkg),
            element("$smsPkg:id/custom_btn", ElementRole.BUTTON, label = "立即发送", pkg = smsPkg),
            element("$smsPkg:id/custom_btn", ElementRole.BUTTON, label = "发送消息", pkg = smsPkg),
            element("$smsPkg:id/custom_btn", ElementRole.BUTTON, label = "发送短信", pkg = smsPkg),
            element("$smsPkg:id/custom_btn", ElementRole.BUTTON, label = "点击发表", pkg = smsPkg),
            element("$smsPkg:id/custom_btn", ElementRole.BUTTON, label = "确认回复", pkg = smsPkg),
            element("$smsPkg:id/custom_btn", ElementRole.BUTTON, label = "确认转发", pkg = smsPkg),
            element("$smsPkg:id/custom_btn", ElementRole.IMAGE, label = null, pkg = smsPkg).copy(hint = "点击发送"),
            element("$smsPkg:id/custom_btn", ElementRole.IMAGE, label = null, pkg = smsPkg).copy(stateDescription = "确认发送"),
            element("$smsPkg:id/iv_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/img_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/ib_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/fab_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/action_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/send_icon", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/send_msg", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/msg_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("com.whatsapp:id/send", ElementRole.IMAGE, label = null, pkg = "com.whatsapp"),
        )
        for (btn in sendControls) {
            val screen = Observation(
                taskId = "run-n1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
                incarnation = "inc", windows = listOf(Window(btn.pkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
                elements = listOf(btn),
            )
            val tapReq = dev.pocketagent.contracts.ActionRequest(
                actionId = "a-n1", toolCallId = "c-n1", observationGeneration = 1,
                target = dev.pocketagent.contracts.ActionTarget(
                    ref = btn.ref, pkg = btn.pkg, windowId = 10, windowType = WindowType.APPLICATION,
                    role = btn.role, label = btn.label,
                ),
                params = dev.pocketagent.contracts.ActionParams.Tap,
                deadline = Long.MAX_VALUE,
            )
            assertTrue("control ${btn.ref}/${btn.label}/${btn.hint}/${btn.stateDescription} must be isSendClass", SendEvidence.isSendClass(tapReq, screen))
        }

        // Non-send checkout/payment labels and non-send resource IDs must NOT be misclassified as send controls.
        val nonSendControls = listOf(
            element("com.shop.app:id/btn_order", ElementRole.BUTTON, label = "提交订单", pkg = "com.shop.app"),
            element("com.shop.app:id/btn_pay", ElementRole.BUTTON, label = "确认支付", pkg = "com.shop.app"),
            element("com.shop.app:id/btn_buy", ElementRole.BUTTON, label = "立即购买", pkg = "com.shop.app"),
            element("$smsPkg:id/send_to_row", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/recipient_row", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/sender_avatar", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/btn_send_code", ElementRole.IMAGE, label = null, pkg = smsPkg),
        )
        for (nonSend in nonSendControls) {
            val screen = Observation(
                taskId = "run-n1-non", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
                incarnation = "inc", windows = listOf(Window(nonSend.pkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
                elements = listOf(nonSend),
            )
            val tapReq = dev.pocketagent.contracts.ActionRequest(
                actionId = "a-n1-non", toolCallId = "c-n1-non", observationGeneration = 1,
                target = dev.pocketagent.contracts.ActionTarget(
                    ref = nonSend.ref, pkg = nonSend.pkg, windowId = 10, windowType = WindowType.APPLICATION,
                    role = nonSend.role, label = nonSend.label,
                ),
                params = dev.pocketagent.contracts.ActionParams.Tap,
                deadline = Long.MAX_VALUE,
            )
            assertFalse("non-send ${nonSend.ref}/${nonSend.label} must not be isSendClass", SendEvidence.isSendClass(tapReq, screen))
        }

        // End-to-end verification for key N1 bypass controls ("点击发送", hint="点击发送", stateDescription="确认发送",
        // :id/iv_send, :id/send_icon, :id/send) under ApprovalEngine + DraftSendGuard(handsOff=true) + SendLedger.
        val criticalTargets = listOf(
            element("$smsPkg:id/custom_btn", ElementRole.BUTTON, label = "点击发送", pkg = smsPkg),
            element("$smsPkg:id/custom_btn", ElementRole.IMAGE, label = null, pkg = smsPkg).copy(hint = "点击发送"),
            element("$smsPkg:id/custom_btn", ElementRole.IMAGE, label = null, pkg = smsPkg).copy(stateDescription = "确认发送"),
            element("$smsPkg:id/iv_send", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/send_icon", ElementRole.IMAGE, label = null, pkg = smsPkg),
            element("$smsPkg:id/send", ElementRole.IMAGE, label = null, pkg = smsPkg),
        )
        val vivo = SmsEvidence.forPackage(smsPkg)
        for (btn in criticalTargets) {
            var injections = 0
            val inputBackend = object : dev.pocketagent.contracts.InputBackend {
                override fun prepare(
                    request: dev.pocketagent.contracts.ActionRequest,
                    sensitive: Boolean,
                    policy: dev.pocketagent.contracts.InputPolicy,
                    cancelled: () -> Boolean,
                ): dev.pocketagent.contracts.InputPreparationResult =
                    dev.pocketagent.contracts.InputPreparationResult.Ready(
                        object : dev.pocketagent.contracts.InputPreparation {
                            override val description: String = "tap"
                        },
                    )

                override fun rebind(
                    preparation: dev.pocketagent.contracts.InputPreparation,
                    finalObservation: Observation,
                ): dev.pocketagent.contracts.InputPreparationResult =
                    dev.pocketagent.contracts.InputPreparationResult.Ready(preparation)

                override fun commit(
                    preparation: dev.pocketagent.contracts.InputPreparation,
                    policy: dev.pocketagent.contracts.InputPolicy,
                    guard: () -> Boolean,
                ): dev.pocketagent.contracts.InputCommit {
                    injections++
                    return object : dev.pocketagent.contracts.InputCommit {
                        override fun awaitResult(): dev.pocketagent.contracts.ActionResult =
                            dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "ok")
                    }
                }
            }
            val authStub = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval): dev.pocketagent.contracts.AuthResult =
                    dev.pocketagent.contracts.AuthResult.SUCCESS
            }
            val tapBtn = dev.pocketagent.contracts.ActionRequest(
                actionId = "a-n1-e2e", toolCallId = "c-n1-e2e", observationGeneration = 1,
                target = dev.pocketagent.contracts.ActionTarget(
                    ref = btn.ref, pkg = smsPkg, windowId = 10, windowType = WindowType.APPLICATION,
                    role = btn.role, label = btn.label,
                ),
                params = dev.pocketagent.contracts.ActionParams.Tap,
                deadline = Long.MAX_VALUE,
            )

            // 1) No conversation context -> HANDOFF (effect_unobservable, inj=0)
            val noCtxScreen = Observation(
                taskId = "run-n1-noctx", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
                incarnation = "inc", windows = listOf(Window(smsPkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
                elements = listOf(btn),
            )
            val noCtxLedger = SendLedger(MemoryKeyValueStore()) { now }
            var noCtxDraft: ApprovedSend? = null
            val noCtxGuard = DraftSendGuard(
                approved = { noCtxDraft },
                handsOff = { true },
                ledger = noCtxLedger,
                conversations = vivo.conversations(),
                ownerAuth = OwnerAuth { ApprovalOrigin.Automatic },
                record = { noCtxDraft = it },
            )
            val noCtxEngine = dev.pocketagent.engine.ApprovalEngine(
                dev.pocketagent.engine.EngineConfig(
                    taskId = "run-n1-noctx", ownPackage = "dev.pocketagent.own", targetPackage = smsPkg,
                    recipientRef = SmsEvidence.RECIPIENT_REF, epoch = 1L, sendGuard = noCtxGuard,
                ),
                object : dev.pocketagent.contracts.ObservationBackend {
                    override fun observe(taskId: String, epoch: Long): Observation = noCtxScreen
                },
                inputBackend,
                authStub,
                object : dev.pocketagent.contracts.Clock {
                    override fun now(): Long = now
                    override fun elapsedRealtime(): Long = now
                },
                dev.pocketagent.journal.InMemoryJournalStore(),
            )
            val noCtxFlow = noCtxEngine.submit(tapBtn)
            assertEquals(dev.pocketagent.engine.TaskState.HANDOFF, noCtxFlow.state)
            assertEquals("effect_unobservable", noCtxFlow.action.reason)
            assertEquals(0, injections)
            assertTrue(noCtxLedger.unconfirmed().isEmpty())

            // 2) Full context + handsOff=true + Automatic -> REJECTED (send_not_approved, inj=0)
            val withCtxScreen = vivo.withEvidence(
                Observation(
                    taskId = "run-n1-ctx", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
                    incarnation = "inc", windows = listOf(Window(smsPkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
                    elements = listOf(
                        element("$smsPkg:id/recipients_editor", ElementRole.EDIT_TEXT, value = "13800138000", pkg = smsPkg),
                        element("$smsPkg:id/embedded_text_editor", ElementRole.EDIT_TEXT, value = "今晚见", pkg = smsPkg),
                        btn,
                    ),
                ),
            )
            val autoLedger = SendLedger(MemoryKeyValueStore()) { now }
            var autoDraft: ApprovedSend? = null
            val autoGuard = DraftSendGuard(
                approved = { autoDraft },
                handsOff = { true },
                ledger = autoLedger,
                conversations = vivo.conversations(),
                ownerAuth = OwnerAuth { ApprovalOrigin.Automatic },
                record = { autoDraft = it },
            )
            val autoEngine = dev.pocketagent.engine.ApprovalEngine(
                dev.pocketagent.engine.EngineConfig(
                    taskId = "run-n1-ctx", ownPackage = "dev.pocketagent.own", targetPackage = smsPkg,
                    recipientRef = SmsEvidence.RECIPIENT_REF, epoch = 1L, sendGuard = autoGuard,
                ),
                object : dev.pocketagent.contracts.ObservationBackend {
                    override fun observe(taskId: String, epoch: Long): Observation = withCtxScreen
                },
                inputBackend,
                authStub,
                object : dev.pocketagent.contracts.Clock {
                    override fun now(): Long = now
                    override fun elapsedRealtime(): Long = now
                },
                dev.pocketagent.journal.InMemoryJournalStore(),
            )
            val autoFlow = autoEngine.submit(tapBtn)
            assertEquals(dev.pocketagent.engine.TaskState.REJECTED, autoFlow.state)
            assertEquals(SendProblem.NotApproved.wire, autoFlow.action.reason)
            assertEquals(0, injections)
            assertTrue(autoLedger.unconfirmed().isEmpty())

            // 3) Full context + Owner -> writes SendLedger (ledgerKeys non-empty) and injects once
            val ownerLedger = SendLedger(MemoryKeyValueStore()) { now }
            var ownerDraft: ApprovedSend? = null
            val ownerGuard = DraftSendGuard(
                approved = { ownerDraft },
                handsOff = { true },
                ledger = ownerLedger,
                conversations = vivo.conversations(),
                ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
                record = { ownerDraft = it },
            )
            val ownerEngine = dev.pocketagent.engine.ApprovalEngine(
                dev.pocketagent.engine.EngineConfig(
                    taskId = "run-n1-ctx", ownPackage = "dev.pocketagent.own", targetPackage = smsPkg,
                    recipientRef = SmsEvidence.RECIPIENT_REF, epoch = 1L, sendGuard = ownerGuard,
                ),
                object : dev.pocketagent.contracts.ObservationBackend {
                    override fun observe(taskId: String, epoch: Long): Observation = withCtxScreen
                },
                inputBackend,
                authStub,
                object : dev.pocketagent.contracts.Clock {
                    override fun now(): Long = now
                    override fun elapsedRealtime(): Long = now
                },
                dev.pocketagent.journal.InMemoryJournalStore(),
            )
            ownerEngine.submit(tapBtn)
            assertEquals(1, injections)
            assertFalse(ownerLedger.unconfirmed().isEmpty())
        }
    }

    @Test
    fun cjkPunctuationAndAsciiWrapPunctuationFoldSymmetrically() {
        val pairs = listOf(
            "请确认“明天见”" to "请确认“ 明天见”",
            "项目——评审开始" to "项目—— 评审开始",
            "请准时…不要迟到" to "请准时… 不要迟到",
            "张三·李四" to "张三· 李四",
            "请看(附件)" to "请看( 附件)",
            "ID:12345" to "ID: 12345",
            "11-30号开会" to "11- 30号开会",
            "占比50%" to "占比50 %",
            "a/b测试" to "a/ b测试",
        )
        for ((expected, wrapped) in pairs) {
            assertEquals(
                "draft='$expected' vs screen='$wrapped' must match",
                SendCheck.Passed,
                SendEvidence.verifyDraft(approved(body = expected), chat(body = wrapped)),
            )
        }
        val asciiSpace = SendEvidence.verifyDraft(approved(body = "hello world"), chat(body = "helloworld"))
        assertTrue(asciiSpace is SendCheck.Refused)
        assertEquals(SendProblem.BodyChanged, (asciiSpace as SendCheck.Refused).problem)
    }
}
