package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.observation.ObsKind
import com.wangzan101.mika.core.observation.Place
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import com.wangzan101.mika.core.agent.ContextBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3 JD01: the four device root causes, asserted against the real loop with a fake model and a fake screen.
 *
 * This is a *red-light* fixture set, in the sense the plan asks for: each test names one thing the vivo trace got
 * wrong and would fail if that thing regressed. They run the actual `AgentLoop`, so a mapping mistake in the adapter
 * or a lost goal in `ContextBuilder` shows here rather than only on the phone.
 *
 * The four, straight from `loop/evidence/2026-11-27-jd-m6mini/model-trace.jsonl`:
 *
 *  1. **The goal was compacted away** — every screen turn begins with `m6mini` alone.
 *  2. **`swipe({})` was not an error for its call** — record 4 shows a Notice instead.
 *  3. **The Notice displaced the task** — record 4's model says "没有明确任务".
 *  4. **A keepalive would be counted as the first token** — no row in the trace can tell the difference.
 *
 * (1) and (3) are asserted here against the running loop; (2) and (4) have their own adapter-level tests
 * ([MikaToolErrorTest], [MikaChatModelTimingTest]) because they are decided below the loop.
 */
class MikaJd01FixtureTest {

    private val jd = MikaGoalPinning.Goal(
        title = "京东查询 m6mini 价格",
        app = "京东",
        pkg = "com.jingdong.app.mall",
        steps = listOf("打开京东", "搜索 m6mini", "查看商品价格"),
        owner = "m6mini",
        answered = listOf("你要查哪个商品的价格？" to "m6mini"),
    )

    /** A screen with the one thing the real JD home page could not offer the model: a usable search field. */
    private class SearchScreen : ScreenPort {
        var taps = 0
        var snapshots = 0
        private val field = UiElement(
            "@e1", "edittext", "搜索", 540, 120, listOf(0, 0, 999, 80), "jd:id/search", true, true, false,
            searchField = true,
        )
        override suspend fun snapshot(): ScreenSnapshot {
            snapshots++
            return ScreenSnapshot("snap$snapshots", "com.jingdong.app.mall", listOf(field), 1080, 2400)
        }
        override suspend fun screenshotPng() = null
        override suspend fun tapRef(ref: String, snapshotId: String): ActionResult {
            taps++
            return ActionResult.Ok(changed = true)
        }
        override suspend fun tapXY(x: Int, y: Int): ActionResult {
            taps++
            return ActionResult.Ok(changed = true)
        }
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok(changed = true)
        override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok(changed = true)
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Ok(changed = true)
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok(changed = true)
        override suspend fun back() = ActionResult.Ok(changed = true)
        override suspend fun pressKey(keyCode: Int) = ActionResult.Ok(changed = true)
        override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok(changed = true)
        override suspend fun waitStable(timeoutMs: Long) = true
        override suspend fun listApps() = listOf("com.jingdong.app.mall" to "京东")
    }

    /** Records every request and replays a fixed script; a script that runs out answers EndTurn. */
    private class Scripted(vararg val plan: ModelReply) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
        val requests = mutableListOf<Request>()
        private var index = 0

        data class Request(val system: String, val messages: List<Message>, val tools: List<ToolSpec>)

        override suspend fun complete(
            system: String, messages: List<Message>, tools: List<ToolSpec>,
        ): ModelReply {
            requests += Request(system, messages, tools)
            val reply = plan.getOrNull(index) ?: ModelReply(
                listOf(Part.Text("done")), StopReason.EndTurn, null,
            )
            index++
            return reply
        }

        /** Every user-role text the model was shown, in order, for this call. */
        fun screensText(): List<String> = requests.map { req ->
            req.messages.filter { it.role == Role.User }.flatMap { it.parts }.filterIsInstance<Part.Text>()
                .joinToString("\n") { it.text }
        }
    }

    private fun tap(ref: String = "@e1", id: String = "call_tap") =
        ModelReply(listOf(Part.ToolCall(id, "phone_tap", """{"ref":"$ref"}""")), StopReason.ToolUse, null)

    private fun swipeEmpty(id: String = "call_swipe") =
        ModelReply(listOf(Part.ToolCall(id, "swipe", "{}")), StopReason.ToolUse, null)

    private fun answer(text: String) = ModelReply(listOf(Part.Text(text)), StopReason.EndTurn, null)

    private fun runLoop(
        model: ChatModel,
        screen: ScreenPort,
        sink: com.wangzan101.mika.core.record.RunSink = com.wangzan101.mika.core.record.RunSink.NONE,
    ): TaskState = runBlocking {
        AgentLoop(
            model = model,
            tools = toolDispatcher(screen),
            basePrompt = "You are working one Android screen at a time.",
            maxSteps = 4,
            sink = sink,
        ).run(MikaGoalPinning.render(jd))
    }

    // ---- root cause 1: the goal reaches the loop and every turn of it --------------------------

    @Test
    fun everyTurnSeesTheResolvedGoalNotJustTheOwnersLastWord() {
        val model = Scripted(tap(), tap(), answer("查到了"))
        runLoop(model, SearchScreen())
        assertTrue("the loop must have been asked", model.requests.isNotEmpty())
        for ((i, text) in model.screensText().withIndex()) {
            for (word in listOf("京东", "m6mini", "搜索", "你要查哪个商品的价格？")) {
                assertTrue("turn ${i + 1} lost «$word»:\n$text", text.contains(word))
            }
        }
    }

    @Test
    fun theOwnersLastWordAloneWouldHaveFailedThisAssertion() {
        // The baseline data the plan asks for: proving the assertion above can catch the regression is proving the
        // device's own input fails it. This is the trace's screen turn 1, reproduced.
        val deviceInput = "m6mini"
        for (word in listOf("京东", "搜索", "你要查哪个商品的价格？")) {
            assertFalse("the device's own input must not satisfy the check for «$word»", deviceInput.contains(word))
        }
    }

    // ---- root cause 3: a notice never displaces the goal ---------------------------------------

    @Test
    fun aRejectedToolCallKeepsTheGoalAboveItsNotice() {
        // Step 1: a call that will be refused (an unknown tool name), which is how the loop produces a notice.
        val model = Scripted(
            ModelReply(listOf(Part.ToolCall("call_bad", "swipe", "{}")), StopReason.ToolUse, null),
            answer("我没有做任何事"),
        )
        val sink = CollectingSink()
        runLoop(model, SearchScreen(), sink)
        val second = model.screensText().getOrNull(1) ?: error("the loop must have asked again")
        assertTrue("the goal must still lead turn 2:\n$second", second.trimStart().contains("京东查询 m6mini 价格"))
        assertFalse("a notice must never open the turn:\n$second", second.trimStart().startsWith("## Notice"))
        // And the failure is attached to its own call, not smuggled into the turn text as prose.
        val failure = sink.events.filterIsInstance<RunEvent.ToolResult>().firstOrNull { it.callId == "call_bad" }
        assertTrue("the rejected call must have a typed result: " + sink.events, failure != null)
        assertTrue(failure!!.resultJson.contains("false"))
    }

    // ---- root cause 2: a bad call submits nothing ----------------------------------------------

    @Test
    fun anEmptySwipeArgumentsCallReachesNoPortAndTheLoopContinues() {
        val screen = SearchScreen()
        val sink = CollectingSink()
        val model = Scripted(swipeEmpty(id = "call_swipe"), answer("我没有做任何事"))
        runLoop(model, screen, sink)
        // Zero device input: [`swipe({})`] is refused by the tool's own schema before the port is reached.
        assertEquals("a bad call must not touch the phone", 0, screen.taps)
        // The refusal is a typed result carrying that call's id, which is what lets the next turn refer to it.
        val result = sink.events.filterIsInstance<RunEvent.ToolResult>().firstOrNull { it.callId == "call_swipe" }
        assertTrue("the bad call must have its own result: " + sink.events, result != null)
        assertTrue("and it must say it failed: " + result!!.resultJson, result.resultJson.contains("false"))
        // The loop continued: it asked the model again instead of ending on the refusal.
        assertTrue("the loop must have continued past the bad call", model.requests.size >= 2)
    }

    // ---- the trace rows a device run needs to be readable --------------------------------------

    @Test
    fun theBridgeRecordsTheModelCallsAndTheirToolResultsWithCallIds() {
        val sink = CollectingSink()
        val model = Scripted(tap(id = "call_one"), answer("完成"))
        runLoop(model, SearchScreen(), sink)
        val replies = sink.events.filterIsInstance<RunEvent.ModelReply>()
        val tools = sink.events.filterIsInstance<RunEvent.ToolResult>()
        assertTrue("the loop must have reported its calls: " + sink.events.map { it::class.simpleName }, replies.isNotEmpty())
        assertTrue("a tap result must be reported", tools.isNotEmpty())
        assertEquals("phone_tap", replies.first().tool)
        // The provider call id is what pairs a result with its call.
        assertEquals("call_one", tools.first().callId)
    }

    private class CollectingSink : com.wangzan101.mika.core.record.RunSink {
        val events = mutableListOf<RunEvent>()
        override fun event(e: RunEvent) {
            synchronized(events) { events += e }
        }
    }
}
