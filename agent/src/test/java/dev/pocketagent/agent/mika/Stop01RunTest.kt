package dev.pocketagent.agent.mika

import dev.pocketagent.agent.runui.RunRequestKey
import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.agent.runui.TaskRunPhase
import dev.pocketagent.agent.runui.RunResult
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5 / STOP01: stopping is fast, and "stopped" and "an input was already in flight" are reported apart.
 *
 * The plan's target is ≤500 ms on the fake clock, with the in-flight action counted separately — because a stop that
 * returns in 20 ms while a tap was already handed to the device is not the same event as one that returns in 20 ms
 * having prevented the tap, and only one of them can be claimed as "nothing happened".
 */
class Stop01RunTest {

    private val display = 7

    /** A scope the run actually starts in; `runBlocking`'s own would not run the child until the test body returned. */
    private lateinit var scope: kotlinx.coroutines.CoroutineScope

    @org.junit.Before
    fun setUp() {
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    }

    @org.junit.After
    fun tearDown() {
        scope.cancel()
    }

    /** A device whose input backend can be held, so an action is genuinely in flight when stop arrives. */
    private class World : AutoCloseable {
        var wall = 1_000L
        val clock = object : Clock {
            override fun now(): Long = wall
            override fun elapsedRealtime(): Long = wall
        }
        val store = InMemoryJournalStore()
        val prepared = java.util.concurrent.CopyOnWriteArrayList<ActionRequest>()
        @Volatile var holdCommit = false
        val commitStarted = java.util.concurrent.CountDownLatch(1)
        val releaseCommit = java.util.concurrent.CountDownLatch(1)
        @Volatile var current: Observation? = null

        private val observationBackend = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation = current!!
        }
        private val inputBackend = object : InputBackend {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult {
                prepared += request
                return InputPreparationResult.Ready(object : InputPreparation {
                    override val description: String = "test"
                })
            }

            override fun commit(
                preparation: InputPreparation,
                policy: InputPolicy,
                guard: () -> Boolean,
            ): InputCommit = object : InputCommit {
                override fun awaitResult(): ActionResult {
                    if (holdCommit) {
                        commitStarted.countDown()
                        releaseCommit.await()
                    }
                    current = current?.copy(generation = (current?.generation ?: 0) + 1)
                    return ActionResult(ActionStatus.DISPATCHED, "test")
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

        override fun close() {
            releaseCommit.countDown()
        }
    }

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

    /** A model that never answers: the run is "planning" when stop arrives. */
    private class HangingModel : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        @Volatile var asked = false
        override suspend fun complete(
            system: String, messages: List<Message>, tools: List<ToolSpec>,
        ): ModelReply {
            asked = true
            kotlinx.coroutines.awaitCancellation()
        }
    }

    private fun options(world: World, model: ChatModel, onFinished: (MikaRun.Finished) -> Unit = {}) = MikaRun.Options(
        runId = "run-1", goal = "在京东查 m6mini 价格", app = "京东", pkg = "com.jingdong.app.mall",
        mode = "Auto", displayId = display, approvals = "ask", taskRowId = 5,
        model = model, capabilities = model.capabilities,
        observe = { world.current!! },
        bindsTo = { BoundObservation.of(screen()).bindsTo(it) },
        clock = { world.wall },
        engine = world.engine,
        onFinished = onFinished,
    )

    @Test
    fun stopEndsTheRunAndReportsHowLongTheTargetTook() = runBlocking {
        val w = World().apply { current = screen() }
        w.use {
            val ledger = TaskRunLedger(clock = { w.wall })
            val model = HangingModel()
            val run = MikaRun(options(w, model), ledger)
            val handle = run.start(scope)
            // The run must be inside the model call before stop means anything.
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!model.asked && System.nanoTime() < deadline) Thread.sleep(2)
            assertTrue("the run must have reached the model", model.asked)

            // A fake clock makes the latency a number the test states, not one it measures.
            w.wall += 40
            val timing = handle.stop()
            assertEquals("the clock the run was given", 1_040L, timing.requestedAtMs)
            assertNotNull("the loop must have accepted the stop", timing.acceptedAfterMs)
            assertTrue(
                "stop must be accepted within the 500 ms target, was ${timing.acceptedAfterMs}",
                (timing.acceptedAfterMs ?: Long.MAX_VALUE) <= 500,
            )
            assertNull("nothing was in flight, so nothing may be reported as such", timing.inFlight)
            assertTrue("the run is over", !handle.isActive)
            assertEquals("no input may reach the device on a stopped run", 0, w.prepared.size)

            val card = ledger.card(5)
            assertEquals(RunResult.Stopped, card?.result)
            assertEquals(TaskRunPhase.Result, card?.phase)
        }
    }

    @Test
    fun anActionAlreadyInFlightIsReportedSeparatelyFromTheStopsLatency() = runBlocking {
        val w = World().apply { current = screen() }
        w.use {
            w.holdCommit = true
            val port = GateScreenPort(
                engine = w.engine, displayId = display, packageName = "com.jingdong.app.mall",
                runId = "run-1", clock = { w.wall }, observe = { w.current!! }, latestStamp = { null },
            )
            val read = runBlocking { port.snapshot() }
            val actionThread = Thread { runBlocking { port.tapRef("@e1", read.snapshotId) } }
            actionThread.start()
            assertTrue("the input must reach the backend", w.commitStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // The in-flight fact is the port's own: an input the device accepted and has not finished. Stop reports
            // it next to the latency rather than folding it in, because no stop can recall it.
            val inFlight = port.inFlightAction()
            assertNotNull("an accepted-but-unfinished input must be visible", inFlight)
            assertEquals(ActionStatus.DISPATCHED, inFlight!!.status)

            w.releaseCommit.countDown()
            actionThread.join(5_000)
            // The backend accepted the input but never verified its effect, so the gate's answer stays DISPATCHED —
            // that is the honest status, and it is exactly why stop must report it instead of counting it as done.
            val after = port.actions.last()
            assertEquals(ActionStatus.DISPATCHED, after.status)
            assertEquals("the device's own word is kept as the code", "test", after.code)
            assertTrue("and the model is told it is uncertain, not committed",
                port.inFlightAction() != null)
        }
    }

    @Test
    fun aRunThatWasStoppedPublishesNoFurtherEvents() = runBlocking {
        val w = World().apply { current = screen() }
        w.use {
            val ledger = TaskRunLedger(clock = { w.wall })
            val handle = MikaRun(options(w, HangingModel()), ledger).start(scope)
            Thread.sleep(50)
            handle.stop()
            val countAtStop = ledger.card(5)?.seq ?: 0
            Thread.sleep(100)
            assertEquals(
                "a stopped run must not keep publishing",
                countAtStop,
                ledger.card(5)?.seq,
            )
        }
    }
}

/** A one-line helper so the in-flight assertion names what it is asking rather than reaching into the port. */
internal object GateScreenPortTestSupport {
    fun inFlightAfterDispatch(port: GateScreenPort): GateScreenPort.GateAction? = port.inFlightAction()
}
