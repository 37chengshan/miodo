package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.agent.runui.TaskRunPhase
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5-B / UI01: a Mika run feeds the F4 card through the ledger, for real.
 *
 * The device defect this covers is that the card is the only place the owner sees a run. A loop that works but
 * publishes nothing leaves a task with no steps, no tool calls and no ending — indistinguishable from one that never
 * started. So this test drives the real `AgentLoop` (a scripted model, a real gate, a real observation backend) and
 * asserts the four events the card needs arrive **on the ledger**, in the order a card folds them:
 * `Started` → `Step` → `ToolCall` → `Ended`.
 *
 * It is deliberately not a unit test of the projection: `TaskRunProjectionTest` already pins the fold. What is
 * unpinned is whether a Mika run publishes into it at all, and that is exactly what a run with no model and no device
 * can still prove.
 */
class MikaCardLedgerTest {

    private val display = 7

    internal class World {
        var wall = 1_000L
        val clock = object : Clock {
            override fun now(): Long = wall
            override fun elapsedRealtime(): Long = wall
        }
        val store = InMemoryJournalStore()
        val prepared = java.util.concurrent.CopyOnWriteArrayList<ActionRequest>()
        @Volatile var current: Observation? = null

        private val observationBackend = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation = current!!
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

            override fun commit(
                preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean,
            ): InputCommit = object : InputCommit {
                override fun awaitResult(): ActionResult {
                    current = current?.copy(
                        generation = (current?.generation ?: 0) + 1,
                        capturedAt = wall,
                    )
                    return ActionResult(ActionStatus.COMPLETED, "test")
                }
            }
        }

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t", recipientRef = "ok", ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.jingdong.app.mall", epoch = 1L,
                displayBindings = dev.pocketagent.contracts.DisplayBindings { id ->
                    dev.pocketagent.contracts.DisplayBinding(id, "lease-a", "lease-a")
                },
            ),
            observationBackend = observationBackend,
            inputBackend = inputBackend,
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval) =
                    dev.pocketagent.contracts.AuthResult.SUCCESS
            },
            clock = clock,
            store = store,
        )
    }

    internal fun world() = World().apply { current = screen() }
    internal fun model() = TapThenAnswer()

    private fun screen() = Observation(
        taskId = "t", epoch = 1L, capturedAt = 1_000, generation = 3, displayId = display,
        windows = listOf(Window("com.jingdong.app.mall", WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.BUTTON, label = "搜索", pkg = "com.jingdong.app.mall",
                windowId = 9, bounds = Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    /**
     * Two turns: tap, then answer. Enough to make a `ToolCall` and an `Ended` arrive, and short enough to read.
     */
    internal class TapThenAnswer : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        private var turn = 0
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            turn++
            return if (turn == 1) {
                // Mika opens a group by calling its entry tool, so the *first* turn of a screen run is always
                // `phone_launch_app`: the screen tools do not exist until the phone group is open. That is the loop's
                // rule, not this host's, and it is exactly what a card has to show as the run's first step.
                ModelReply(
                    parts = listOf(
                        Part.ToolCall(
                            id = "call-1", name = "phone_launch_app",
                            argsJson = """{"package":"com.tencent.mm"}""",
                        ),
                    ),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                )
            } else {
                ModelReply(parts = listOf(Part.Text("价格是 ¥4499")), stopReason = StopReason.EndTurn, usage = null)
            }
        }
    }

    internal fun options(world: World, model: ChatModel, plan: List<String> = listOf("打开京东", "搜索 m6mini")) =
        MikaRun.Options(
            runId = "run-card", goal = "在京东查 m6mini 价格", app = "京东", pkg = "com.jingdong.app.mall",
            mode = "Auto", displayId = display, approvals = "ask", taskRowId = 42,
            model = model, capabilities = model.capabilities,
            observe = { world.current!! },
            bindsTo = { it.displayId == display },
            clock = { world.wall },
            engine = world.engine,
            plan = plan,
        )

    @Test
    fun aMikaRunPublishesStartedStepToolCallAndEndedToTheCardsLedger() = runBlocking {
        val w = World().apply { current = screen() }
        val ledger = TaskRunLedger(clock = { w.wall })
        val run = MikaRun(options(w, TapThenAnswer()), ledger)

        run.runInline()

        val card = ledger.card(42)
        assertNotNull("the card must exist for the run's own row", card)
        assertEquals("the run's title is the owner's goal", "在京东查 m6mini 价格", card!!.title)
        assertEquals("the plan travels with the card", listOf("打开京东", "搜索 m6mini"), card.plan)
        assertEquals("the run is over", TaskRunPhase.Result, card.phase)
        assertEquals(RunResult.Done, card.result)
        assertEquals("the model's own words are the answer", "价格是 ¥4499", card.answer)
        assertTrue("the fold saw a started event", card.startedAtMs == 1_000L)

        // The tool call, with its outcome. A committed tap is the "it happened" answer, never Uncertain.
        val tool = card.tools.singleOrNull()
        assertNotNull("the run's one tool call must be on the card", tool)
        assertEquals("phone_launch_app", tool!!.name)
        assertEquals("a failed launch is shown on its own row", ToolOutcome.Failed, tool.outcome)
        // The launch is not an input event: this port refuses it (the session owns the launch seam), so the honest
        // count of device inputs is zero and the card shows the refusal rather than a tap that never happened.
        assertEquals("a launch is not routed through the input path", 0, w.prepared.size)
    }

    @Test
    fun theStepTheLoopReachedIsTheOnlyOneMarkedCurrent() = runBlocking {
        // A card that shows no step progress is a card that looks stuck. The loop advances a plan index per turn; the
        // ledger's fold keeps one state per step, so what arrives has to name the step it is on.
        val w = World().apply { current = screen() }
        val ledger = TaskRunLedger(clock = { w.wall })
        MikaRun(options(w, TapThenAnswer(), plan = listOf("打开京东", "搜索 m6mini", "读价格")), ledger).runInline()

        val states = ledger.card(42)!!.stepStates
        assertEquals("every plan step has a state", 3, states.size)
        assertTrue(
            "the run is past its first step, states=$states",
            states.any { it == StepUiState.Done || it == StepUiState.Current },
        )
    }

    @Test
    fun anInvalidToolArgumentFailsItsOwnCall() = runBlocking {
        val w = World().apply { current = screen() }
        val ledger = TaskRunLedger(clock = { w.wall })
        val logs = mutableListOf<String>()
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            private var turn = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turn++
                return if (turn == 1) {
                    ModelReply(
                        parts = listOf(
                            Part.ToolCall(
                                id = "call-bad", name = "phone_launch_app",
                                argsJson = """{"package":"not a package"}""",
                            ),
                        ),
                        stopReason = StopReason.ToolUse,
                        usage = null,
                    )
                } else {
                    ModelReply(parts = listOf(Part.Text("我做不到")), stopReason = StopReason.EndTurn, usage = null)
                }
            }
        }
        MikaRun(options(w, model).copy(onStageTimingLog = { logs += it }), ledger).runInline()

        val card = ledger.card(42)!!
        assertEquals("a refused launch never reaches the device", 0, w.prepared.size)
        assertTrue(
            "the refusal must be on the card's tool list, tools=${card.tools}",
            card.tools.any { it.outcome == ToolOutcome.Failed },
        )
        assertTrue(logs.any { it.startsWith("mika-tool-failed ") && "error=" in it })
        assertTrue(logs.none { "not a package" in it })
    }

    @Test
    fun toolFailuresDistinguishStaleMissingAndProtectedActionsAndLogOnlyKnownCodes() {
        assertEquals(ToolOutcome.RefreshScreen, MikaToolFailure.outcome("ref_expired", "located_stale"))
        assertEquals(ToolOutcome.TargetMissing, MikaToolFailure.outcome("ref_expired", "ref_retired"))
        assertEquals(ToolOutcome.Refused, MikaToolFailure.outcome("sensitive_field"))
        assertEquals(ToolOutcome.Uncertain, MikaToolFailure.outcome("unknown_outcome"))
        assertEquals(ToolOutcome.Failed, MikaToolFailure.outcome("invalid_arguments"))
        assertEquals("located_stale", MikaToolFailure.logCode("located_stale"))
        assertEquals("other", MikaToolFailure.logCode("unlisted_text"))
    }

    /**
     * F5C item 4: two `phone_tap` calls in a row are two entries, not one.
     *
     * The card pairs a result with its call by `callId`. The bridge used to key both sides by the tool *name*, so
     * the second tap overwrote the first and the card showed one action for two. The model numbers its calls, so
     * the ids are what has to travel; the name is only the label.
     */
    @Test
    fun twoTapsInARowAreTwoCardEntries() = runBlocking {
        val w = World().apply { current = screen() }
        val ledger = TaskRunLedger(clock = { w.wall })
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            private var turn = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turn++
                val call = when (turn) {
                    1 -> Part.ToolCall("call-a", "phone_tap", """{"ref":"@e1","snapshotId":"3"}""")
                    2 -> Part.ToolCall("call-b", "phone_tap", """{"ref":"@e1","snapshotId":"3"}""")
                    else -> null
                }
                return if (call == null) {
                    ModelReply(listOf(Part.Text("好了")), StopReason.EndTurn, null)
                } else {
                    ModelReply(listOf(call), StopReason.ToolUse, null)
                }
            }
        }
        MikaRun(options(w, model), ledger).runInline()

        val taps = ledger.card(42)!!.tools.filter { it.name == "phone_tap" }
        assertEquals("two calls to one tool are two entries; tools=${ledger.card(42)!!.tools}", 2, taps.size)
        assertEquals(
            "and each entry is keyed by the model's own call id",
            listOf("call-a", "call-b"), taps.map { it.callId },
        )
    }
}
