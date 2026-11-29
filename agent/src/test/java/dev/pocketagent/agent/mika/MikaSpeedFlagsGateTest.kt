package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.SpeedFlags
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G3: `MikaRun` turns on gate-safe [SpeedFlags] (`inlineScreen`, `tablesAtBirth`), keeps `batchSteps` off by default,
 * preserves run-scoped observation binding, and still stops any gated action inside a batch at [ApprovalEngine].
 */
class MikaSpeedFlagsGateTest {

    private val display = 7
    private val pkg = "com.example.chat"

    private inner class World(
        private val displayId: Int,
        private val pkg: String,
        private val authAnswer: AuthResult = AuthResult.CANCEL,
    ) {
        var wall = 2_000L
        val clock = object : Clock {
            override fun now(): Long = wall
            override fun elapsedRealtime(): Long = wall
        }
        val prepared = mutableListOf<ActionRequest>()
        val authRequests = mutableListOf<Approval>()
        @Volatile var current: Observation = chatScreen(displayId, pkg)

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t",
                recipientRef = "recipient_title",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = pkg,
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
                ): InputPreparationResult {
                    prepared += request
                    return InputPreparationResult.Ready(
                        object : InputPreparation {
                            override val description: String = "test"
                        },
                    )
                }

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        current = current.copy(
                            generation = current.generation + 1,
                            contentVersion = current.contentVersion + 1,
                            capturedAt = wall,
                        )
                        return ActionResult(ActionStatus.COMPLETED, "test")
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult {
                    authRequests += approval
                    return authAnswer
                }
            },
            clock = clock,
            store = InMemoryJournalStore(),
        )
    }

    private fun chatScreen(
        displayId: Int = display,
        targetPkg: String = pkg,
        generation: Long = 1L,
    ): Observation = Observation(
        taskId = "t",
        epoch = 1L,
        capturedAt = 1_500L,
        generation = generation,
        displayId = displayId,
        windows = listOf(Window(targetPkg, WindowType.APPLICATION, windowId = 9, displayId = displayId)),
        elements = listOf(
            // Conversation title required by ObservationFacts.effect for sensitive-action approval digests.
            Element(
                ref = "recipient_title",
                role = ElementRole.TEXT,
                label = "张三",
                pkg = targetPkg,
                windowId = 9,
                bounds = Bounds(0, 0, 900, 100),
                actionable = false,
                displayId = displayId,
            ),
            Element(
                ref = "draft_input",
                role = ElementRole.EDIT_TEXT,
                label = "输入框",
                value = "今晚七点见",
                pkg = targetPkg,
                windowId = 9,
                bounds = Bounds(0, 100, 900, 200),
                actionable = true,
                displayId = displayId,
            ),
            // Non-sensitive button: commits without owner approval.
            Element(
                ref = "btn_search",
                role = ElementRole.BUTTON,
                label = "搜索",
                pkg = targetPkg,
                windowId = 9,
                bounds = Bounds(0, 200, 450, 300),
                actionable = true,
                displayId = displayId,
            ),
            // Sensitive button ("发送" matches SensitivityRules.terms): must trigger ApprovalEngine auth.
            Element(
                ref = "btn_send",
                role = ElementRole.BUTTON,
                label = "发送",
                pkg = targetPkg,
                windowId = 9,
                bounds = Bounds(450, 200, 900, 300),
                actionable = true,
                displayId = displayId,
            ),
        ),
    )

    private fun options(
        world: World,
        model: ChatModel,
        flags: SpeedFlags = MikaRun.DEFAULT_SPEED_FLAGS,
        bindsTo: (Observation) -> Boolean = { it.displayId == display },
    ): MikaRun.Options = MikaRun.Options(
        runId = "run-speed",
        goal = "测试",
        app = "聊天",
        pkg = pkg,
        mode = "Auto",
        displayId = display,
        approvals = "ask",
        taskRowId = 7,
        model = model,
        capabilities = model.capabilities,
        observe = { world.current },
        bindsTo = bindsTo,
        clock = { world.wall },
        engine = world.engine,
        flags = flags,
    )

    @Test
    fun defaultFlagsEnableInlineScreenAndTablesAtBirthAndKeepBatchStepsOff() {
        // Red-before: `MikaRun` hardcoded `toolDispatcher(port)` (inlineScreen = false) and `SpeedFlags.OFF`.
        assertTrue("inlineScreen should be enabled by default", MikaRun.DEFAULT_SPEED_FLAGS.inlineScreen)
        assertTrue("tablesAtBirth should be enabled by default", MikaRun.DEFAULT_SPEED_FLAGS.tablesAtBirth)
        assertFalse("batchSteps must stay off by default so gated actions never ride in a batch", MikaRun.DEFAULT_SPEED_FLAGS.batchSteps)
    }

    @Test
    fun inlineScreenReturnsPostActionScreenInToolResultAndStillRoutesThroughApprovalEngine() = runBlocking {
        // Red-before: with `inlineScreen = false`, `phone_tap` returned only `{"ok":true,...}` with no `"screen"`
        // field, forcing an extra `phone_observe` turn after every action.
        val w = World(display, pkg)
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
                    1 -> ModelReply(listOf(Part.ToolCall("c1", "phone_observe", "{}")), StopReason.ToolUse, null)
                    // @e3 is "搜索" (non-sensitive), on snapshot p1 issued by RefStabilizer.
                    2 -> ModelReply(
                        listOf(Part.ToolCall("c2", "phone_tap", """{"ref":"@e3","snapshotId":"p1"}""")),
                        StopReason.ToolUse,
                        null,
                    )
                    else -> ModelReply(listOf(Part.Text("已点击搜索")), StopReason.EndTurn, null)
                }
            }
        }

        val finished = MikaRun(options(w, model), TaskRunLedger(clock = { w.wall })).runInline()

        assertEquals("the tap still went through ApprovalEngine", 1, w.prepared.size)
        assertEquals("btn_search", w.prepared.single().target.ref)
        val tapResult = toolResults.lastOrNull().orEmpty()
        assertTrue(
            "inlineScreen must attach the post-action screen inside the tap tool result: $tapResult",
            "\"screen\"" in tapResult,
        )
        assertTrue("run completed cleanly: ${finished.status}", finished.answer == "已点击搜索")
    }

    @Test
    fun inlineScreenRespectsRunScopedObservationBindingOnWrongDisplay() = runBlocking {
        // Red-before: `MikaRun.boundObservation` had `if (options.bindsTo(obs)) obs else obs`, so a frame from
        // another display was handed straight to the model (including through inlineScreen).
        val w = World(display, pkg)
        // Foreign display frame that fails `bindsTo = { it.displayId == display }`.
        w.current = chatScreen(displayId = 99, targetPkg = pkg)
        val seenResults = mutableListOf<String>()
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            private var turn = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().lastOrNull()?.let {
                    seenResults += it.content
                }
                turn++
                return when (turn) {
                    1 -> ModelReply(listOf(Part.ToolCall("c1", "phone_observe", "{}")), StopReason.ToolUse, null)
                    else -> ModelReply(listOf(Part.Text("看不到画面")), StopReason.EndTurn, null)
                }
            }
        }

        MikaRun(options(w, model), TaskRunLedger(clock = { w.wall })).runInline()

        val obsJson = seenResults.lastOrNull().orEmpty()
        assertFalse("foreign-display labels must never leak into the observation: $obsJson", "张三" in obsJson)
        assertFalse("foreign-display labels must never leak into the observation: $obsJson", "今晚七点见" in obsJson)
    }

    @Test
    fun gatedActionInsideBatchStillStopsForApprovalAndNeverDispatchesWhenDenied() = runBlocking {
        // Red-before / gate invariant: even when `batchSteps = true` is turned on, a batch (`do_steps`) containing
        // `[tap("搜索"), tap("发送"), tap("搜索")]` MUST still hit `ApprovalEngine`'s `Authenticator` on the sensitive
        // "发送" step, and when denied (`AuthResult.CANCEL`), MUST stop the batch immediately with zero input
        // dispatched for step 2 and step 3 never executed.
        val w = World(display, pkg, authAnswer = AuthResult.CANCEL)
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
                    1 -> ModelReply(listOf(Part.ToolCall("c1", "phone_observe", "{}")), StopReason.ToolUse, null)
                    2 -> ModelReply(
                        listOf(
                            Part.ToolCall(
                                "c2",
                                "do_steps",
                                """{"steps":[""" +
                                    """{"tool":"phone_tap","args":{"ref":"@e3","snapshotId":"p1"}},""" +
                                    """{"tool":"phone_tap","args":{"ref":"@e4","snapshotId":"p1"}},""" +
                                    """{"tool":"phone_tap","args":{"ref":"@e3","snapshotId":"p1"}}""" +
                                    """]}""",
                            ),
                        ),
                        StopReason.ToolUse,
                        null,
                    )
                    else -> ModelReply(listOf(Part.Text("发送被拒绝，已停止")), StopReason.EndTurn, null)
                }
            }
        }

        val batchFlags = SpeedFlags(inlineScreen = true, batchSteps = true, tablesAtBirth = true)
        MikaRun(options(w, model, flags = batchFlags), TaskRunLedger(clock = { w.wall })).runInline()

        assertEquals("only step 1 (non-sensitive 搜索) may reach the input backend", 1, w.prepared.size)
        assertEquals("btn_search", w.prepared.single().target.ref)
        assertEquals("step 2 (sensitive 发送) must stop at ApprovalEngine's Authenticator", 1, w.authRequests.size)
        assertEquals("btn_send", w.authRequests.single().action.target.ref)
        val batchResult = toolResults.lastOrNull().orEmpty()
        assertTrue(
            "batch must report stopped on auth_cancel without running step 3: $batchResult",
            "\"ok\":false" in batchResult && "auth_cancel" in batchResult,
        )
    }
}
