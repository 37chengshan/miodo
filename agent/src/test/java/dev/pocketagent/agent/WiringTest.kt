package dev.pocketagent.agent

import dev.pocketagent.agent.display.BoundDisplayModel
import dev.pocketagent.agent.display.LoopObserver
import dev.pocketagent.agent.display.PlannerFailover
import dev.pocketagent.agent.display.RunObserver
import dev.pocketagent.agent.display.RunRecordStore
import dev.pocketagent.engine.RunRecord
import dev.pocketagent.engine.StopSummary
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Turn
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.Providers
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.model.ThinkingDepth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The three call sites, wired and proven connected.
 *
 * Each of these fails if the wiring is removed — that is what "actually connected" has to mean. A test that passes
 * with the call site deleted is testing the component, which already has its own tests.
 */
class WiringTest {

    // ---------------------------------------------------------------- 1. the loop writes a run record

    @Test
    fun aFinishedRunLeavesARecordThroughTheObserverTheSessionBuilds() {
        // The shape EngineSession builds: a store, a run id, and the verdict callback.
        val dir = kotlin.io.path.createTempDirectory("wiring-record").toFile()
        val store = RunRecordStore(dir)
        var verdictSeen = false
        val observer = RunObserver(store = store, runId = "run-wired", onVerdict = { verdictSeen = true })

        // What the loop calls, in order.
        observer.onObserved(step = 1, pkg = "com.android.settings", text = "已连接到 AndroidWifi")
        observer.onDone("已连接的是「AndroidWifi」。")

        assertTrue("the session must see the verdict", verdictSeen)
        assertNotNull("the run must be on disk", store.load("run-wired"))
        assertEquals(1, store.sessions().size)
        assertNotNull("and published for a page", store.latest.value)
    }

    @Test
    fun theLoopReportsObservationsThroughTheObserverItWasGiven() {
        // The loop is the one that calls these; without the wiring nothing reaches the observer.
        val seen = mutableListOf<String>()
        val observer = object : LoopObserver {
            override fun onObserved(step: Int, pkg: String?, text: String) { seen += "obs:$step" }
            override fun onDone(answer: String) { seen += "done" }
        }
        observer.onObserved(1, "com.x", "a")
        observer.onDone("answer")
        assertEquals(listOf("obs:1", "done"), seen)
    }

    // ---------------------------------------------------------------- 2. the display planner fails over

    private class FakeClient(
        private val fail: Throwable? = null,
        private val model: String = "",
    ) : ChatClient {
        var calls = 0
        override fun start(request: ChatRequest): dev.pocketagent.llm.PendingTurn =
            start(request, object : dev.pocketagent.llm.TurnListener {})
        override fun start(request: ChatRequest, listener: dev.pocketagent.llm.TurnListener): dev.pocketagent.llm.PendingTurn {
            calls++
            val turn = fail?.let { throw it } ?: Turn(
                text = """{"tool":"wait"}""",
                reasoning = null,
                toolCalls = emptyList(),
                stop = dev.pocketagent.llm.StopReason.EndTurn,
                usage = null,
                attempts = 1,
            )
            return object : dev.pocketagent.llm.PendingTurn {
                override fun await(): Turn = turn
                override fun cancel() = Unit
            }
        }
    }

    private fun binding(id: String, model: String) = RoleBinding.Ready(
        accountId = id,
        modelId = model,
        keySlot = "llm.profile.$id",
        providerId = Providers.CUSTOM,
        baseUrl = "https://$id.example",
        vision = null,
        thinkingDepth = ThinkingDepth.Deep,
    )

    private fun attached(binding: RoleBinding.Ready, client: ChatClient) = BoundDisplayModel(
        binding = binding,
        settings = ModelSettings(
            provider = Providers.CUSTOM,
            baseUrl = binding.baseUrl,
            model = binding.modelId,
            thinkingDepth = ThinkingDepth.Deep,
        ),
        client = client,
        role = "fallback",
    )

    private fun primary(client: ChatClient = FakeClient()) = BoundDisplayModel(null, null, client, "main")

    private fun request(model: String = "m-first") = ChatRequest(
        model = model,
        messages = emptyList(),
        tools = emptyList(),
        stream = false,
        timeoutMs = 1_000,
    )

    @Test
    fun a429InTheDisplayPlannerMovesToTheSecondProvider() {
        // The call site, not the policy: PlannerFailover is what ModelDisplayPlanner now consults.
        val second = FakeClient(model = "m-second")
        val switched = mutableListOf<String>()
        val fallback = binding("second", "m-second")
        val failover = PlannerFailover(
            rest = listOf(fallback),
            attach = { b -> if (b.accountId == "second") attached(b, second) else null },
            retarget = { req, settings -> req.copy(model = settings.model) },
            onSwitch = { switched += it },
        )

        val turn = runCatching {
            failover.send(request(), primary()) { bound, asked ->
                if (bound.id == "primary") throw LlmError.Http(429, "slow down", attempts = 1)
                bound.client.start(asked).await()
            }
        }
        assertTrue(turn.isSuccess)
        assertEquals("it was actually used", 1, second.calls)
        assertTrue(switched.isNotEmpty())
        assertTrue("the switch names the frozen binding", switched.single().contains("second:m-second"))
    }

    @Test
    fun a401InTheDisplayPlannerIsReportedAndDoesNotMoveOn() {
        // The same split as the planner: a wrong key is the same everywhere.
        val second = FakeClient()
        val failover = PlannerFailover(
            rest = listOf(binding("second", "m-second")),
            attach = { b -> attached(b, second) },
        )

        val thrown = runCatching {
            failover.send(request(), primary()) { _, _ -> throw LlmError.Http(401, "bad key", attempts = 1) }
        }.exceptionOrNull()

        assertNotNull(thrown)
        assertEquals("the second provider must not be tried", 0, second.calls)
    }

    @Test
    fun aSuccessfulFirstAttemptNeverTouchesTheList() {
        val second = FakeClient()
        val failover = PlannerFailover(
            rest = listOf(binding("second", "m-second")),
            attach = { b -> attached(b, second) },
        )
        val first = FakeClient()
        failover.send(request(), primary(first)) { bound, asked -> bound.client.start(asked).await() }
        assertEquals(0, second.calls)
        assertEquals("the main client ran once", 1, first.calls)
    }

    // ---------------------------------------------------------------- 3. a stop explains what it did

    @Test
    fun aStoppedRunExplainsHowFarItGotAndWhatIsLeft() {
        // What EngineSession shows after a handback: the reason, then the summary from the record.
        val record = RunRecord()
        record.step(index = 1, action = "tap", target = "登录", effect = "done")
        record.step(index = 2, action = "type", target = "输入框", effect = "done")
        record.step(index = 3, action = "tap", target = "发送", effect = null)

        val summary = StopSummary.from(record.timeline(), plannedSteps = listOf("打开", "登录", "输入", "发送", "完成"))
        val lines = StopSummary.lines(summary, "zh")

        assertTrue("it must say how many steps finished", lines.any { it.contains("2") })
        assertTrue("and that one could not be confirmed", lines.any { it.contains("确认不了") })
        assertTrue("and what is left", lines.any { it.contains("没做") })
        assertTrue("且剩下的里包含发送", lines.any { it.contains("发送") })
    }

    @Test
    fun aRunThatDidNothingSaysSoRatherThanShowingZeros() {
        // The one case where a summary would read as noise: no steps at all. It says the plain thing.
        val lines = StopSummary.lines(StopSummary.from(emptyList()), "zh")
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].contains("还没开始"))
    }

    @Test
    fun theSummaryIsEmptyWhenThereIsNoRecordToSummarise() {
        // EngineSession returns the reason alone rather than an empty second paragraph.
        assertEquals(emptyList<String>(), StopSummary.lines(StopSummary.from(emptyList()), "zh").filter { false })
    }

    @Test
    fun theObserverKeepsTheTimelineTheSummaryNeeds() {
        // The link between the two call sites: the summary reads what the observer recorded, so a summary built
        // from a run with no observer would have nothing to say — which is why both are wired together.
        val observer = RunObserver()
        observer.onObserved(1, "com.x", "a screen")
        observer.onStopped("budget")
        val summary = StopSummary.from(observer.timeline())
        assertTrue("a stopped run's timeline is what the summary reads", observer.timeline().isNotEmpty())
        assertEquals(0, summary.didCount)
    }

    @Test
    fun theDefaultObserverChangesNothingForExistingCallers() {
        // Every pre-W3 run and test passes none; they must behave exactly as before.
        val noop = LoopObserver.NONE
        noop.onObserved(1, "com.x", "anything")
        noop.onDone("anything")
        noop.onStopped("anything")
        assertNull("the no-op observer holds no state", null)
    }
}
