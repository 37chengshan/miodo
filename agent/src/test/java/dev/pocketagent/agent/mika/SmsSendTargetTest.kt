package dev.pocketagent.agent.mika

import dev.pocketagent.agent.crossapp.SmsEvidence
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.DisplayBinding
import dev.pocketagent.contracts.DisplayBindings
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import com.wangzan101.mika.core.uistate.ActionResult as MikaResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B7 §3.2 through the real port and a real gate: the model names `Compose:Draft:Send`, the snapshot's alias table
 * does not contain it, and the tap must still land on Messages' real `send_message_button` — as a normal submit the
 * `ApprovalEngine` journals an approval request for. A screen with no send node gets `target_not_found`, not the old
 * endless `effect_unobservable` retry.
 */
class SmsSendTargetTest {
    private val display = 7
    private val pkg = SmsEvidence.PACKAGE

    private class Screen(var current: Observation, private val guard: dev.pocketagent.engine.SendGuard = dev.pocketagent.engine.SendGuard.NONE) {
        var afterCommit: (() -> Observation)? = null
        val prepared = java.util.concurrent.CopyOnWriteArrayList<ActionRequest>()
        val store = InMemoryJournalStore()

        private val observationBackend = object : ObservationBackend {
            // The production backend now hands the gate the SMS evidence (M0cService wraps observe); without it the
            // card's recipient/body are unreadable and a correct tap is refused effect_unobservable.
            override fun observe(taskId: String, epoch: Long): Observation =
                dev.pocketagent.engine.SmsObservationEvidence.withEvidence(current)
        }
        private val inputBackend = object : InputBackend {
            override fun prepare(
                request: ActionRequest, sensitive: Boolean, policy: InputPolicy, cancelled: () -> Boolean,
            ): InputPreparationResult {
                prepared += request
                return InputPreparationResult.Ready(object : InputPreparation {
                    override val description: String = "test"
                })
            }

            override fun commit(preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean): InputCommit =
                object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        current = afterCommit?.invoke() ?: current.copy(generation = current.generation + 1)
                        return ActionResult(ActionStatus.COMPLETED, "test")
                    }
                }
        }

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = SmsEvidence.PACKAGE,
                recipientRef = SmsEvidence.RECIPIENT_REF,
                sendGuard = guard,
                epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-a", "lease-a") },
            ),
            observationBackend = observationBackend,
            inputBackend = inputBackend,
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: Approval) = AuthResult.SUCCESS
            },
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = 1_000L
                override fun elapsedRealtime(): Long = 1_000L
            },
            store = store,
        )
    }

    private fun element(
        ref: String,
        role: ElementRole,
        label: String? = null,
        value: String? = null,
        top: Int = 0,
        bottom: Int = 100,
        actionable: Boolean = false,
        focused: Boolean = false,
    ) = Element(
        ref = ref, role = role, label = label, value = value, pkg = pkg,
        windowId = 9, bounds = Bounds(0, top, 1080, bottom), displayId = display,
        actionable = actionable, focused = focused,
    )

    /** Messages' measured compose screen: To field, composer, and a non-clickable send row whose ancestor is the control. */
    private fun sms(includeSend: Boolean = true, composerFocused: Boolean = false): Observation = Observation(
        taskId = "t", epoch = 1L, capturedAt = 1_000L, generation = 1, displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = buildList {
            add(element("$pkg:id/recipient_text_view", ElementRole.EDIT_TEXT, value = "555-1234", top = 200, bottom = 300))
            add(
                element(
                    "$pkg:id/compose_message_text", ElementRole.EDIT_TEXT, value = "周五见",
                    top = 1100, bottom = 1300, focused = composerFocused,
                ),
            )
            if (includeSend) {
                add(element("$pkg:id/send_message_button", ElementRole.TEXT, label = "Send SMS", top = 1349, bottom = 1496))
                // The measured ancestor: clickable, same place, the real target of the tap.
                add(element("path:9:send", ElementRole.BUTTON, label = "Send SMS", top = 1340, bottom = 1500, actionable = true))
            }
        },
    )

    private fun port(screen: Screen) = GateScreenPort(
        engine = screen.engine,
        displayId = display,
        packageName = pkg,
        runId = "run-sms",
        clock = { 1_000L },
        observe = { screen.current },
        latestStamp = { null },
        launchApp = { _, _ -> false },
    )

    @Test
    fun anApprovedMikaSendReachesTheSessionsReceiptBeforeTheNextTool() = runBlocking {
        val guard = object : dev.pocketagent.engine.SendGuard {
            override fun isSend(request: ActionRequest, observation: Observation) = true
            override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): dev.pocketagent.engine.SendProblem? = null
        }
        val screen = Screen(sms(), guard)
        screen.afterCommit = {
            screen.current.copy(generation = screen.current.generation + 1,
                elements = screen.current.elements.map { if (it.ref.endsWith("compose_message_text")) it.copy(value = "") else it } +
                    element("message_text", ElementRole.TEXT, "周五见", top = 500, bottom = 600)
                        .copy(bounds = Bounds(650, 500, 1050, 600)))
        }
        var receipts = 0
        val port = GateScreenPort(screen.engine, display, pkg, "t", { 1_000L },
            observe = { screen.current }, latestStamp = { null }, settleSend = { approval, before, after ->
                assertTrue(approval.isSend)
                assertEquals("周五见", dev.pocketagent.engine.ObservationFacts.body(before, pkg))
                assertEquals("", dev.pocketagent.engine.ObservationFacts.body(after!!, pkg))
                receipts++
                dev.pocketagent.agent.display.LoopResult.Done("sent", receipt = true)
            })
        val snap = port.snapshot()
        assertTrue(port.tapRef("Compose:Draft:Send", snap.snapshotId) is MikaResult.Ok)
        assertEquals(1, receipts)
        assertEquals(1, screen.prepared.size)
    }

    @Test
    fun theMikaEndingCannotClaimASendWithoutAHostReceipt() = runBlocking {
        val screen = Screen(sms())
        val model = object : com.wangzan101.mika.core.model.ChatModel {
            override val capabilities = com.wangzan101.mika.core.model.Capabilities(
                toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<com.wangzan101.mika.core.model.Message>,
                tools: List<com.wangzan101.mika.core.model.ToolSpec>) = com.wangzan101.mika.core.model.ModelReply(
                listOf(com.wangzan101.mika.core.model.Part.Text("sent")),
                com.wangzan101.mika.core.model.StopReason.EndTurn, null)
        }
        val run = MikaRun(MikaRun.Options(runId = "t", goal = "send a message", app = "Messages", pkg = pkg,
            mode = "full-vd", displayId = display, approvals = "", taskRowId = 1L,
            model = model, expectsSend = true, capabilities = model.capabilities,
            observe = { screen.engine.observeForLoop() }, bindsTo = { it.displayId == display }, engine = screen.engine,
            clock = { 1_000L }), dev.pocketagent.agent.runui.TaskRunLedger())
        val ending = run.runInline().status
        assertTrue(ending is com.wangzan101.mika.core.agent.TaskState.Failed)
        assertEquals("send_unconfirmed", (ending as com.wangzan101.mika.core.agent.TaskState.Failed).reason)
    }

    @Test
    fun theSyntheticSendTargetResolvesToTheRealControlAndAsksForApproval() = runBlocking {
        val screen = Screen(sms())
        val port = port(screen)
        val snap = port.snapshot()
        assertTrue("the synthetic ref is not an alias", "Compose:Draft:Send" !in snap.elements.map { it.ref })
        val result = port.tapRef("Compose:Draft:Send", snap.snapshotId)
        assertTrue(
            "the tap reached the device; the fake commit cannot prove the effect: $result",
            result !is MikaResult.Failed || (result as MikaResult.Failed).reason == "unknown_outcome",
        )
        val submitted = screen.prepared.single()
        assertTrue("it is a normal element tap", submitted.params is ActionParams.Tap)
        assertEquals("it targeted the clickable ancestor, not the phantom name", "path:9:send", submitted.target.ref)
        val approval = screen.engine.journalEvents.firstOrNull {
            it.stage == Stage.APPROVAL_REQUESTED && it.actionId != null
        }
        assertTrue("the gate asked before a send could happen", approval != null)
        assertEquals("the card is bound to the real send control", "path:9:send", approval!!.detail["targetRef"])
    }

    @Test
    fun aScreenWithoutASendControlRefusesTheSyntheticNameByItsOwnCode() = runBlocking {
        val screen = Screen(sms(includeSend = false))
        val port = port(screen)
        val snap = port.snapshot()
        val result = port.tapRef("Compose:Draft:Send", snap.snapshotId)
        assertTrue(result is MikaResult.Failed)
        assertEquals("target_not_found", (result as MikaResult.Failed).reason)
        assertTrue("nothing was submitted", screen.prepared.isEmpty())
        assertTrue(
            "no approval was invented from a phantom target",
            screen.engine.journalEvents.none { it.stage == Stage.APPROVAL_REQUESTED },
        )
    }

    @Test
    fun anEnterInTheComposerIsJudgedAgainstTheToNumberAndTheMessage() = runBlocking {
        // B7 §3.3: the false card the logs showed carried recipient=周五见, body="". With the evidence wrapper the
        // editor action binds to the composer, and the card's recipient/body are the To field and the message.
        val screen = Screen(sms(composerFocused = true))
        val port = port(screen)
        port.snapshot()
        val result = port.pressKey(66)
        assertTrue(
            "the key reached the device; the fake commit cannot prove the effect: $result",
            result !is MikaResult.Failed || (result as MikaResult.Failed).reason == "unknown_outcome",
        )
        val editor = screen.prepared.single()
        assertEquals("the key is bound to the composer", "$pkg:id/compose_message_text", editor.target.ref)
        assertTrue(editor.params is ActionParams.EditorAction)
        val approval = screen.engine.journalEvents.first { it.stage == Stage.APPROVAL_REQUESTED }
        assertEquals("the recipient is the To number", "555-1234", approval.detail["recipient"])
        assertEquals("the body is the composer's text", "周五见", approval.detail["body"])
        assertTrue("the card is not the composer text as a recipient", approval.detail["recipient"] != "周五见")
    }
}
