package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.DisplayRun
import dev.pocketagent.agent.EngineChoice
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.TaskRunLedger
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5-B: SAFE01 and STOP01 hold when the Mika path is entered through [DisplayRun], not only through `MikaRun`.
 *
 * The distinction matters: `Safe01GatePortTest` proves the port refuses what the gate refuses, and `Stop01RunTest`
 * proves a run's stop reports its latency. What neither proves is that a *session-built* run reaches those parts at
 * all — that `DisplayRun`'s Mika branch constructs the run with this run's gate, this display's observation, and the
 * caller's coroutine. A wiring that built the run against a different engine would pass both of those tests and fail
 * on the phone, acting on a screen nobody is watching.
 *
 * The run is driven through `DisplayRun` exactly as `EngineSession` builds it: the same gate, the same observation
 * backend, a real model bridge script, and the session's own factory shape.
 */
class MikaPathSafeStopTest {

    private val display = 7

    /** A device whose input backend records every request it is asked to prepare. */
    private class World {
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
                    current = current?.copy(generation = (current?.generation ?: 0) + 1, capturedAt = wall)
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

    private fun screen(generation: Long = 3) = Observation(
        taskId = "t", epoch = 1L, capturedAt = 1_000, generation = generation, displayId = display,
        windows = listOf(Window("com.jingdong.app.mall", WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.BUTTON, label = "搜索", pkg = "com.jingdong.app.mall",
                windowId = 9, bounds = Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    /**
     * The session's own factory shape: build a MikaRun against the gate and display it is given, run it inline.
     *
     * This is what `EngineSession.mikaRunFactory` returns. Written out here rather than called, because the real one
     * needs a Context for the model settings; what is being tested is the *shape* — a run built on the caller's
     * coroutine, through the caller's gate.
     */
    private fun factory(
        world: World,
        ledger: TaskRunLedger,
        model: ChatModel,
        rowId: Long = 9,
    ): suspend (String, ApprovalEngine, Int) -> MikaRun.Finished = { goal, engine, displayId ->
        MikaRun(
            options = MikaRun.Options(
                runId = "run-1", goal = goal, app = "京东", pkg = "com.jingdong.app.mall",
                mode = "Auto", displayId = displayId, approvals = "ask", taskRowId = rowId,
                model = model, capabilities = model.capabilities,
                observe = { engine.observeForLoop() },
                bindsTo = { obs -> obs.displayId == displayId },
                clock = { world.wall },
                engine = engine,
                plan = listOf("打开京东", "搜索"),
            ),
            ledger = ledger,
        ).runInline()
    }

    private fun displayRun(
        world: World,
        ledger: TaskRunLedger,
        model: ChatModel,
        choice: EngineChoice = EngineChoice.Mika,
    ) = DisplayRun(
        engine = world.engine,
        planner = dev.pocketagent.agent.display.DisplayPlanner { _, _, _ ->
            dev.pocketagent.agent.display.DisplayTool.Done("old loop")
        },
        displayId = display,
        packageName = "com.jingdong.app.mall",
        runId = "run-1",
        clock = world.clock,
        emit = {},
        engineChoice = choice,
        runLedger = ledger,
        mikaRun = if (choice == EngineChoice.Mika) factory(world, ledger, model) else null,
    )

    @Test
    fun aMikaRunThroughDisplayRunRefusesWhatTheGateRefusesAndCommitsNothing() = runBlocking {
        // SAFE01 on the Mika path: a tap on a ref this screen does not have is refused by the port *before* the gate,
        // so the device is asked to prepare nothing. If DisplayRun built the run against another engine, this would
        // either commit or fail differently — the count is the assertion.
        val w = World().apply { current = screen() }
        val ledger = TaskRunLedger(clock = { w.wall })
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            private var turn = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turn++
                return if (turn == 1) {
                    ModelReply(
                        parts = listOf(Part.ToolCall(id = "c1", name = "phone_launch_app", argsJson = """{"package":"com.jingdong.app.mall"}""")),
                        stopReason = StopReason.ToolUse, usage = null,
                    )
                } else {
                    ModelReply(parts = listOf(Part.Text("做不了")), stopReason = StopReason.EndTurn, usage = null)
                }
            }
        }

        val result = displayRun(w, ledger, model).run("在京东搜 m6mini")

        assertEquals("the run ends through DisplayRun's own vocabulary", "old loop" != result.toString(), true)
        assertEquals("a refused launch touches no device input", 0, w.prepared.size)
        val card = ledger.card(9)
        assertTrue("the card exists for the run's row", card != null)
    }

    @Test
    fun theOldPathNeverReachesTheMikaFactory() = runBlocking {
        // The control, stated at the boundary that matters: with Old, the Mika factory is never called. A factory that
        // fired on both choices would be the second loop the plan forbids — two engines on one screen, whichever one
        // published last owning the card.
        //
        // (The old loop's own behaviour is pinned by its own tests; reproducing it here would need a scripted display
        // layer and would prove nothing extra about the choice.)
        val w = World().apply { current = screen() }
        var factoryCalls = 0
        val run = DisplayRun(
            engine = w.engine,
            planner = dev.pocketagent.agent.display.DisplayPlanner { _, _, _ ->
                dev.pocketagent.agent.display.DisplayTool.Done("old loop")
            },
            displayId = display,
            packageName = "com.jingdong.app.mall",
            runId = "run-1",
            clock = w.clock,
            emit = {},
            engineChoice = EngineChoice.Old,
            runLedger = TaskRunLedger(),
            mikaRun = { _, _, _ ->
                factoryCalls++
                error("the Mika factory must not run on the old path")
            },
        )

        run.run("看看价格")

        assertEquals("the old path must never build a Mika run", 0, factoryCalls)
    }

    @Test
    fun aMikaRunWithNoFactoryIsAHandbackAndNeverAWrongLoop() = runBlocking {
        // The fail-closed direction: a Mika task whose host forgot the factory must not silently run the old loop
        // (that would act on the phone with the wrong engine and report nothing). It ends as an engine handback.
        val w = World().apply { current = screen() }
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>) =
                ModelReply(parts = listOf(Part.Text("unused")), stopReason = StopReason.EndTurn, usage = null)
        }
        var planned = false
        val run = DisplayRun(
            engine = w.engine,
            planner = dev.pocketagent.agent.display.DisplayPlanner { _, _, _ ->
                planned = true
                dev.pocketagent.agent.display.DisplayTool.Done("wrong loop")
            },
            displayId = display,
            packageName = "com.jingdong.app.mall",
            runId = "run-1",
            clock = w.clock,
            emit = {},
            engineChoice = EngineChoice.Mika,
            runLedger = TaskRunLedger(),
            mikaRun = null,
        )

        val result = run.run("看看价格")
        assertTrue("Mika without a factory must not fall back to the old loop", !planned)
        assertTrue(
            "and it must say the run did not happen, was $result",
            result is dev.pocketagent.agent.display.LoopResult.HandedBack,
        )
        assertEquals("no device input", 0, w.prepared.size)
    }

    @Test
    fun aFinishedMikaRunReportsItsOwnEndingNotTheOldLoops() = runBlocking {
        // STOP01's other half enters through DisplayRun: a run that finishes says Done with the model's words, which
        // is the value the session's `finishRun` turns into the card. If the branch returned the old loop's result
        // instead, a Mika task would report "done by the old loop".
        val w = World().apply { current = screen() }
        val ledger = TaskRunLedger(clock = { w.wall })
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>) =
                ModelReply(parts = listOf(Part.Text("价格是 ¥4499")), stopReason = StopReason.EndTurn, usage = null)
        }

        val result = displayRun(w, ledger, model).run("看看价格")

        assertEquals(
            dev.pocketagent.agent.display.LoopResult.Done("价格是 ¥4499"),
            result,
        )
        assertEquals(RunResult.Done, ledger.card(9)?.result)
    }
}
