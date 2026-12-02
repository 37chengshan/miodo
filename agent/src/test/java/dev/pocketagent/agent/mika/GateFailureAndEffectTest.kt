package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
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
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LANE OBS / Gap #8:
 * 1. Host refusal/failure codes carry Mika-style actionable hints telling the model what failed and what to try next.
 * 2. `ActionStatus.COMPLETED` returns `changed = null` (not `changed = true`) so `ScreenSession.withEffect` honestly
 *    reports `effect.kind = "no_effect"` when the screen did not change.
 */
class GateFailureAndEffectTest {

    private val display = 7

    private inner class World(private val mutateOnCommit: Boolean) {
        var wall = 2_000L
        val clock = object : Clock {
            override fun now(): Long = wall
            override fun elapsedRealtime(): Long = wall
        }
        @Volatile var current: Observation = screen(label = "Static Button", generation = 1L)
        var commits = 0

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t",
                recipientRef = "ok",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.android.settings",
                epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-a", "lease-a") },
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = current
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult = InputPreparationResult.Ready(
                    object : InputPreparation {
                        override val description: String = "test"
                    },
                )

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        commits++
                        if (mutateOnCommit) {
                            current = screen(label = "Opened Subpage", generation = current.generation + 1L)
                        }
                        return ActionResult(ActionStatus.COMPLETED, "test")
                    }
                }
            },
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval) =
                    dev.pocketagent.contracts.AuthResult.SUCCESS
            },
            clock = clock,
            store = InMemoryJournalStore(),
        )
    }

    private fun screen(label: String, generation: Long): Observation = Observation(
        taskId = "t",
        epoch = 1L,
        capturedAt = 1_500L,
        generation = generation,
        displayId = display,
        windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(
            Element(
                ref = "btn1",
                role = ElementRole.BUTTON,
                label = label,
                pkg = "com.android.settings",
                windowId = 9,
                bounds = Bounds(100, 100, 900, 220),
                actionable = true,
                displayId = display,
            ),
        ),
    )

    private fun port(world: World): GateScreenPort = GateScreenPort(
        engine = world.engine,
        displayId = display,
        packageName = "com.android.settings",
        runId = "run-gap8",
        clock = { world.wall },
        observe = { world.current },
        latestStamp = { null },
    )

    @Test
    fun emptyFrameIsReadOnceMoreAndPersistentCaptureFailureStopsTheVirtualRun() = runBlocking {
        val world = World(mutateOnCommit = false)
        var reads = 0
        var frameRecovered = true
        val shell = world.current.elements.single().copy(label = null, value = null, actionable = false)
        val port = GateScreenPort(
            engine = world.engine,
            displayId = display,
            packageName = "com.android.settings",
            runId = "empty-frame",
            clock = { world.wall },
            observe = {
                reads++
                if (reads == 2 && frameRecovered) world.current else world.current.copy(elements = listOf(shell))
            },
            latestStamp = { null },
            media = ScreenObservationMedia(captureRefusal = { "vd_frame_stale" }),
            ocrFallback = true,
        )

        assertEquals("Static Button", port.snapshot().elements.single().name)
        assertEquals(2, reads)

        frameRecovered = false
        val failure = runCatching { port.peek() }.exceptionOrNull() as MikaHalt
        assertEquals(MikaHostEnding.VirtualFrameStale, failure.ending)
        assertEquals(4, reads)
    }

    @Test
    fun ocrTapThatLosesItsFrameAtCommitDoesNotReachInput() = runBlocking {
        val world = World(mutateOnCommit = false)
        val raw = world.current
        val pixels = raw.copy(channel = OcrObservation.CHANNEL, elements = raw.elements.map { it.copy(ref = "ocr:button") })
        world.current = raw.copy(elements = emptyList())
        var gateReads = 0
        world.engine.installPixelObservationEnricher {
            if (++gateReads == 1) pixels else pixels.copy(elements = emptyList(), treeProblem = "vd_frame_stale")
        }
        val port = GateScreenPort(
            engine = world.engine,
            displayId = display,
            packageName = "com.android.settings",
            runId = "stale-at-commit",
            clock = { world.wall },
            observe = { pixels },
            latestStamp = { null },
        )
        val snapshot = port.snapshot()
        val result = port.tapRef(snapshot.elements.single().ref, snapshot.snapshotId) as MikaActionResult.Failed
        assertTrue("the gate must have re-read the frame", gateReads >= 2)
        assertEquals("vd_frame_stale", result.reason)
        assertEquals(0, world.commits)
        assertEquals(dev.pocketagent.agent.runui.ToolOutcome.RefreshScreen, MikaToolFailure.outcome(result.reason))
    }

    private fun runTapAndCollectToolResults(world: World): List<String> {
        val toolResults = mutableListOf<String>()
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            private var turn = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().lastOrNull()?.let {
                    toolResults += it.content
                }
                turn++
                return when (turn) {
                    1 -> ModelReply(listOf(Part.ToolCall("o1", "phone_observe", "{}")), StopReason.ToolUse, null)
                    2 -> ModelReply(
                        listOf(Part.ToolCall("t1", "phone_tap", """{"ref":"@e1","snapshotId":"p1"}""")),
                        StopReason.ToolUse,
                        null,
                    )
                    else -> ModelReply(listOf(Part.Text("完成")), StopReason.EndTurn, null)
                }
            }
        }
        val opts = MikaRun.Options(
            runId = "run-gap8",
            goal = "测试点击反馈",
            app = "设置",
            pkg = "com.android.settings",
            mode = "Auto",
            displayId = display,
            approvals = "ask",
            taskRowId = 9,
            model = model,
            capabilities = model.capabilities,
            observe = { world.current },
            bindsTo = { it.displayId == display },
            clock = { world.wall },
            engine = world.engine,
        )
        runBlocking { MikaRun(opts, TaskRunLedger(clock = { world.wall })).runInline() }
        return toolResults
    }

    @Test
    fun completedActionWhoseScreenDidNotChangeReportsNoEffectInsteadOfSmallChange() = runBlocking {
        // Red-before: `GateScreenPort.submitTarget` returned `ActionResult.Ok(changed = true)` on `COMPLETED`, which
        // caused `ActionEffect.classify` (`ActionEffect.kt:162`) to override `EffectKind.NoEffect` into `SmallChange`
        // and hid taps that had zero effect on the screen.
        val w = World(mutateOnCommit = false)
        val p = port(w)
        val snap = p.snapshot()

        val direct = p.tapRef("@e1", snap.snapshotId) as MikaActionResult.Ok
        assertNull("COMPLETED must leave changed=null so ScreenSession.withEffect computes the real diff", direct.changed)

        val results = runTapAndCollectToolResults(World(mutateOnCommit = false))
        val tapResult = results.lastOrNull().orEmpty()
        assertTrue(
            "unchanged screen must be classified honestly as no_effect: $tapResult",
            "\"kind\":\"no_effect\"" in tapResult,
        )
    }

    @Test
    fun completedActionWhoseScreenChangedStillReportsDone() {
        val results = runTapAndCollectToolResults(World(mutateOnCommit = true))
        val tapResult = results.lastOrNull().orEmpty()
        // The fixture changes one button's label: Mika's InterfaceDiff counts that as a small local change (below
        // EffectTuning.MAJOR_MIN), never as no_effect. What this guards is that a real change is not reported as none.
        assertFalse("changed screen must not be no_effect: $tapResult", "\"kind\":\"no_effect\"" in tapResult)
        assertTrue(
            "changed screen must be classified as a change: $tapResult",
            "\"kind\":\"done\"" in tapResult || "\"kind\":\"small_change\"" in tapResult,
        )
    }

    @Test
    fun hostRefusalCodesAttachActionableHintsForTheModel() = runBlocking {
        // Red-before: `GateScreenPort.refused`/`refuse`/`submitTarget` returned `ActionResult.Failed(code)` with
        // `hint = null`, so `ScreenContext.action` emitted bare `"The action failed: <code>"` with no recovery advice.
        val w = World(mutateOnCommit = false)
        val p = port(w)
        val snap = p.snapshot()

        val stale = p.tapRef("@e99", snap.snapshotId) as MikaActionResult.Failed
        assertEquals("ref_not_in_observation", stale.reason)
        assertNotNull("ref_not_in_observation must carry an actionable hint", stale.hint)
        assertTrue("hint tells model to use valid ref: ${stale.hint}", stale.hint!!.contains("ref", ignoreCase = true))

        val launch = p.openApp("com.android.chrome") as MikaActionResult.Failed
        // CAP-3 made launch a real host seam (no longer "launch_not_an_input"); an unwired seam refuses, with a hint.
        assertEquals("launch_blocked_by_system", launch.reason)
        assertTrue("hint tells model to call phone_list_apps: ${launch.hint}", launch.hint.orEmpty().contains("phone_list_apps"))

        val keyRefusal = p.pressKey(66) as MikaActionResult.Failed
        assertEquals("key_submit_needs_field", keyRefusal.reason)
        assertTrue(
            "key_submit_needs_field must explain what to do instead: ${keyRefusal.hint}",
            keyRefusal.hint.orEmpty().contains("search", ignoreCase = true) ||
                keyRefusal.hint.orEmpty().contains("button", ignoreCase = true),
        )

        for (code in listOf(
            "text_not_landed",
            "scroll_failed",
            "sensitive_field",
            "occluded_by_window",
            "unknown_outcome",
            "snapshot_stale",
            "observation_stale_generation",
            "auth_cancel",
            "approval_expired",
        )) {
            assertNotNull("missing actionable hint for $code", GateFailureMessages.hintFor(code))
        }
        // B3: expiry is not a refusal. The model must not repeat "the user declined/cancelled", and it may ask again.
        val expired = GateFailureMessages.hintFor("approval_expired").orEmpty()
        assertTrue("expiry must say the owner did not refuse: $expired", expired.contains("did not refuse"))
        assertTrue("expiry lets the model ask again: $expired", expired.contains("ask again"))
        assertFalse("expiry is not the decline message: $expired", expired.contains("declined"))
        val declined = GateFailureMessages.hintFor("auth_cancel").orEmpty()
        assertTrue("the owner's no still says they declined: $declined", declined.contains("declined") || declined.contains("cancelled"))
    }

    @Test
    fun weakWeChatShellTreeRetriesOcrAndClearTextRefusesStaleVirtualFrame() = runBlocking {
        val world = World(mutateOnCommit = false)
        val wechatPkg = "com.tencent.mm"
        val wechatShell = Observation(
            taskId = "t",
            epoch = 1L,
            capturedAt = 1_500L,
            generation = 1L,
            displayId = display,
            windows = listOf(Window(wechatPkg, WindowType.APPLICATION, windowId = 12, displayId = display)),
            elements = listOf(
                Element(
                    ref = "path:12:0",
                    role = ElementRole.OTHER,
                    label = null,
                    value = null,
                    pkg = wechatPkg,
                    windowId = 12,
                    bounds = Bounds(0, 0, 1080, 2400),
                    actionable = false,
                    displayId = display,
                ),
            ),
        )
        var refusal = "helper_noframe"
        var reads = 0
        val wechatPort = GateScreenPort(
            engine = world.engine,
            displayId = display,
            packageName = wechatPkg,
            runId = "wechat-weak-tree",
            clock = { world.wall },
            observe = { reads++; wechatShell },
            latestStamp = { null },
            media = ScreenObservationMedia(captureRefusal = { refusal }),
            ocrFallback = true,
        )
        val treeHalt = runCatching { wechatPort.snapshot() }.exceptionOrNull() as MikaHalt
        assertEquals(MikaHostEnding.WeChatTree, treeHalt.ending)
        assertEquals(2, reads)

        refusal = "vd_frame_stale"
        val staleHalt = runCatching { wechatPort.snapshot() }.exceptionOrNull() as MikaHalt
        assertEquals(MikaHostEnding.VirtualFrameStale, staleHalt.ending)

        // clearText("") on an OCR editor must NOT mistake an empty wiped vd_frame_stale frame for cleared text.
        val ocrInput = Element(
            ref = "ocr:input",
            role = ElementRole.EDIT_TEXT,
            label = null,
            value = "草稿",
            pkg = "com.android.settings",
            windowId = 9,
            bounds = Bounds(100, 1800, 900, 1950),
            actionable = true,
            displayId = display,
        )
        val ocrObs = world.current.copy(
            channel = OcrObservation.CHANNEL,
            elements = listOf(ocrInput),
            ocrInput = ocrInput,
        )
        var enrichStale = false
        world.engine.installPixelObservationEnricher { ocrObs }
        val clearPort = GateScreenPort(
            engine = world.engine,
            displayId = display,
            packageName = "com.android.settings",
            runId = "ocr-clear-stale",
            clock = { world.wall },
            observe = { world.current.copy(elements = emptyList()) },
            latestStamp = { null },
            enrich = {
                if (!enrichStale) ocrObs else ocrObs.copy(elements = emptyList(), ocrInput = null, treeProblem = "vd_frame_stale")
            },
            media = ScreenObservationMedia(captureRefusal = { if (enrichStale) "vd_frame_stale" else "none" }),
            ocrFallback = true,
        )
        val snap = clearPort.snapshot()
        enrichStale = true
        val clearOutcome = runCatching { clearPort.clearText("@e1", snap.snapshotId) }
        val clearHalt = clearOutcome.exceptionOrNull() as? MikaHalt
        if (clearHalt != null) {
            // The port itself noticed the wiped frame while verifying the clear.
            assertEquals(MikaHostEnding.VirtualFrameStale, clearHalt.ending)
        } else {
            // The engine's own pre-dispatch guard refused first; that is equally safe and must never be a success.
            val failed = clearOutcome.getOrNull() as? MikaActionResult.Failed
                ?: throw AssertionError("clear must not succeed on a stale frame: ${clearOutcome.getOrNull()}")
            // Two safe refusals are possible, depending on which revalidation sees the wiped frame first: the
            // stale-frame code itself, or "the target is no longer observable". Both must never be an OK clear.
            assertTrue(
                "clear must refuse the wiped OCR frame, got ${failed.reason}",
                failed.reason == "vd_frame_stale" || failed.reason == "target_unobservable",
            )
        }
    }
}
