package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigests
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.asString
import dev.pocketagent.contracts.json.get
import dev.pocketagent.contracts.json.stringOrNull
import dev.pocketagent.engine.ApprovalTokenStore
import dev.pocketagent.engine.SensitivityReason
import dev.pocketagent.engine.SensitivityRules
import dev.pocketagent.engine.StopController
import dev.pocketagent.engine.TaskState
import dev.pocketagent.engine.TokenDecision
import dev.pocketagent.journal.JsonlJournalStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ContractUnitTest {
    private fun target(label: String? = "发送", role: ElementRole = ElementRole.BUTTON) =
        ActionTarget("target", TARGET_PKG, 10, WindowType.APPLICATION, role, label)

    private fun request(params: ActionParams = ActionParams.Tap, label: String? = "发送"): ActionRequest =
        ActionRequest(
            actionId = "a1",
            toolCallId = "c1",
            observationGeneration = 1,
            target = target(label),
            params = params,
            deadline = 10_000,
        )

    @Test
    fun everyPlanTermRequiresApproval() {
        for (term in SensitivityRules.terms) {
            val observed = Observation(
                taskId = "t",
                epoch = 1,
                capturedAt = 0,
                generation = 1,
                windows = listOf(Window(TARGET_PKG, WindowType.APPLICATION)),
                elements = listOf(
                    Element(
                        "target",
                        ElementRole.BUTTON,
                        "请$term",
                        null,
                        false,
                        TARGET_PKG,
                        10,
                        Bounds(0, 0, 100, 100),
                    ),
                ),
            )
            assertEquals(
                SensitivityReason.TERM,
                SensitivityRules.classify(request(label = null), observed),
                "term $term must require approval",
            )
        }
        assertEquals(17, SensitivityRules.terms.size)
    }

    @Test
    fun punctuationAndSpacingDoNotBypassTerms() {
        assertTrue(SensitivityRules.matchesTerm("立 即 购 买，"))
        assertTrue(SensitivityRules.matchesTerm("去结算!"))
        assertFalse(SensitivityRules.matchesTerm("打开设置"))
    }

    @Test
    fun imeSubmitNeedsApprovalButSetTextDoesNot() {
        val ime = request(params = ActionParams.EditorAction("send"), label = null)
        assertEquals(SensitivityReason.IME_SUBMIT, SensitivityRules.classify(ime))
        val setText = request(params = ActionParams.SetText("hello"), label = null)
        assertEquals(SensitivityReason.NONE, SensitivityRules.classify(setText))
        assertFalse(SensitivityRules.requiresApproval(setText))
    }

    @Test
    fun elementFlaggedSensitiveNeedsApproval() {
        val observation = Observation(
            taskId = "t",
            epoch = 1,
            capturedAt = 0,
            generation = 1,
            windows = listOf(Window(TARGET_PKG, WindowType.APPLICATION)),
            elements = listOf(
                Element("target", ElementRole.BUTTON, "继续", null, true, TARGET_PKG, 10, Bounds(0, 0, 10, 10)),
            ),
        )
        assertEquals(
            SensitivityReason.FLAGGED_ELEMENT,
            SensitivityRules.classify(request(label = "继续"), observation),
        )
    }

    @Test
    fun approvalTokenIsSingleUseAndTimeBounded() {
        val action = request()
        val approval = Approval(
            approvalId = "ap1",
            taskId = "t",
            epoch = 1,
            ttl = 2_000,
            action = action,
            targetDigest = TargetDigests.compute(action.target),
            effectDigest = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY),
            issuedElapsed = 1_000,
            ttlElapsed = 2_000,
        )
        val store = ApprovalTokenStore()
        val targetDigest = TargetDigests.compute(action.target)
        val effectDigest = approval.effectDigest

        assertTrue(store.consume(approval, 1_500, 1_500, 1, targetDigest, effectDigest) is TokenDecision.Valid)
        assertEquals(
            "consumed",
            (store.consume(approval, 1_500, 1_500, 1, targetDigest, effectDigest) as TokenDecision.Rejected).reason,
        )
        assertEquals(
            "expired",
            (ApprovalTokenStore().consume(approval, 2_001, 2_001, 1, targetDigest, effectDigest) as TokenDecision.Rejected).reason,
        )
        assertEquals(
            "epoch_mismatch",
            (ApprovalTokenStore().consume(approval, 1_500, 1_500, 2, targetDigest, effectDigest) as TokenDecision.Rejected).reason,
        )
        assertEquals(
            "effect_digest_mismatch",
            (
                ApprovalTokenStore()
                    .consume(approval, 1_500, 1_500, 1, targetDigest, EffectDigests.compute("r", "other")) as TokenDecision.Rejected
                ).reason,
        )
    }

    @Test
    fun tokenConsumeMutationAllowsReplay() {
        val action = request()
        val approval = Approval(
            approvalId = "ap1",
            taskId = "t",
            epoch = 1,
            ttl = 10_000,
            action = action,
            targetDigest = TargetDigests.compute(action.target),
            effectDigest = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY),
            issuedElapsed = 0,
            ttlElapsed = 10_000,
        )
        val store = ApprovalTokenStore(skipConsume = { true })
        val targetDigest = TargetDigests.compute(action.target)
        assertTrue(store.consume(approval, 1, 1, 1, targetDigest, approval.effectDigest) is TokenDecision.Valid)
        assertTrue(store.consume(approval, 1, 1, 1, targetDigest, approval.effectDigest) is TokenDecision.Valid)
    }

    @Test
    fun stopIsSynchronousAndCountsLateDispatches() {
        val clock = FakeClock(100)
        val controller = StopController(clock)
        val report = controller.stop()
        assertEquals(100, report.acceptedAt)
        assertEquals(0, report.acceptedLatencyMillis)
        assertTrue(controller.isStopped())
        assertFalse(controller.beginDispatch(), "dispatch after stop must be refused")
        assertEquals(1, controller.metrics.dispatchesAfterStop)
        controller.endDispatch()
    }

    @Test
    fun inFlightDispatchFinishIsMeasuredFromStop() {
        val clock = FakeClock(0)
        val controller = StopController(clock)
        assertTrue(controller.beginDispatch())
        clock.advance(5)
        controller.stop()
        clock.advance(7)
        controller.endDispatch()
        assertEquals(7, controller.metrics.inFlightFinishMillis)
    }

    @Test
    fun recoveryAfterStopDoesNotReconcile() {
        val store = dev.pocketagent.journal.InMemoryJournalStore(
            listOf(
                JournalEvent(1, TASK_ID, "a1", Stage.INTENT),
                JournalEvent(2, TASK_ID, "a1", Stage.APPROVAL_REQUESTED),
                JournalEvent(3, TASK_ID, "a1", Stage.AUTHORIZED),
                JournalEvent(4, TASK_ID, "a1", Stage.STOPPED),
            ),
        )
        val world = ScenarioWorld("recovery-stop")
        world.useStore(store)
        val outcome = world.engine.recover()
        assertEquals(TaskState.STOPPED, outcome.state)
        assertFalse(Stage.NEEDS_RECONCILE in store.readAll().map { it.stage })
    }

    @Test
    fun jsonlJournalRoundTripsAndIgnoresTruncatedTail(@TempDir dir: File) {
        val file = File(dir, "journal.jsonl")
        val store = JsonlJournalStore(file)
        store.append(
            JournalEvent(
                at = 42,
                taskId = "t",
                actionId = "a",
                stage = Stage.DISPATCHED,
                detail = mapOf("body" to "正文\n第二行", "quote" to "\"q\""),
            ),
        )
        store.append(JournalEvent(43, "t", null, Stage.STOPPED))
        file.appendText("{\"at\":44,\"taskId\":\"t\",\"stage\":\"compl")

        val events = store.readAll()
        assertEquals(2, events.size)
        assertEquals("正文\n第二行", events[0].detail["body"])
        assertEquals(Stage.STOPPED, events[1].stage)
    }

    @Test
    fun jsonParserRoundTripsStructuredText() {
        val value = Json.parse(
            """{"a":[1,2.5,true,null],"b":"x\n\"y\"","c":{"d":"中文"}}""",
        )
        assertEquals("中文", value["c"]?.get("d")?.asString())
        val rewritten = Json.parse(Json.stringify(value))
        assertEquals("x\n\"y\"", rewritten.stringOrNull("b"))
        assertEquals(JsonValue.JsonNumber(2.5), (rewritten["a"] as JsonValue.JsonArray).items[1])
    }

    @Test
    fun unlabeledControlWithNonTermHintOrChromeIdStaysFailClosedUnknown() {
        val hintBtn = Element(
            ref = "$TARGET_PKG:id/action_close",
            role = ElementRole.BUTTON,
            label = null,
            hint = "Proceed now",
            pkg = TARGET_PKG,
            windowId = 10,
            bounds = Bounds(100, 100, 220, 200),
            actionable = true,
        )
        val stateBtn = hintBtn.copy(
            ref = "$TARGET_PKG:id/btn_1",
            hint = null,
            stateDescription = "Ready to commit",
        )
        val syntheticSendIcon = hintBtn.copy(
            ref = "send_icon",
            hint = null,
            stateDescription = null,
        )
        val obs = Observation(
            taskId = "t",
            epoch = 1L,
            capturedAt = 0L,
            generation = 1L,
            windows = listOf(Window(TARGET_PKG, WindowType.APPLICATION, windowId = 10)),
            elements = listOf(hintBtn, stateBtn, syntheticSendIcon),
        )
        for (el in listOf(hintBtn, stateBtn, syntheticSendIcon)) {
            val tapReq = ActionRequest(
                actionId = "a-${el.ref}",
                toolCallId = "c-${el.ref}",
                observationGeneration = 1L,
                target = ActionTarget(el.ref, TARGET_PKG, 10, WindowType.APPLICATION, el.role, null),
                params = ActionParams.Tap,
                deadline = Long.MAX_VALUE,
            )
            assertEquals(
                SensitivityReason.UNKNOWN,
                SensitivityRules.classify(tapReq, obs),
                "unlabeled ${el.ref} must stay fail-closed UNKNOWN",
            )
            val pointReq = tapReq.copy(params = ActionParams.TapAt(150, 150))
            assertEquals(
                SensitivityReason.UNKNOWN,
                SensitivityRules.classify(pointReq, obs),
                "point tap on unlabeled ${el.ref} must stay fail-closed UNKNOWN",
            )
        }
    }
}
