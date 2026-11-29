package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.RunOutcome
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.replay.Anchors
import com.wangzan101.mika.core.replay.Selector
import dev.pocketagent.agent.mika.capabilities.MikaRouteLearning
import dev.pocketagent.agent.mika.capabilities.MikaRouteStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Lane C5: Mika's own event stream becomes a saved route only when the run is really done.
 *
 * The old `RoutinesForTasks` was wired to the old loop's `applyStep`/`LoopResult`. This adapter keeps the same
 * `LearnGate` rule but consumes Mika's `RunEvent`s, so a failed, unverified, partial or takeover run cannot leave a
 * route behind.
 */
class MikaRouteLearningTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private class StubModel : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 4_000, reasoning = false)
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
            ModelReply(listOf(), StopReason.EndTurn, null)
    }

    private fun events(): List<RunEvent> = listOf(
        RunEvent.ActionTarget(
            atMs = 1_000,
            step = 0,
            tool = "phone_tap",
            argsJson = """{"ref":"@e1"}""",
            target = Selector("button", "发送", resourceId = null, bounds = listOf(0, 100, 1080, 200), ordinal = 0, uniqueAtRecord = true),
            before = Anchors("com.tencent.mm", listOf("聊天")),
            after = Anchors("com.tencent.mm", listOf("已发送")),
            effective = true,
            callId = "call-1",
        ),
        RunEvent.ToolResult(
            atMs = 1_100,
            step = 0,
            tool = "phone_tap",
            resultJson = """{"ok":true,"changed":true,"secret":false}""",
            changed = true,
            screenshotId = null,
            source = "model",
            callId = "call-1",
        ),
        RunEvent.TaskEnded(1_200, "succeeded", "done"),
    )

    private fun learning(store: MikaRouteStore, enabled: Boolean = true) = MikaRouteLearning(
        goal = "给张三发消息",
        runId = "run-1",
        store = store,
        tools = toolDispatcher(MikaFolderFilesTest.SilentScreen()).index,
        clock = { 1_000L },
        recordEnabled = { enabled },
    )

    @Test
    fun aDoneRunIsSavedThroughMikasEventStream() {
        val store = MikaRouteStore(temp.newFolder("routes"))
        val learning = learning(store)
        events().forEach(learning::event)
        val route = learning.finish(TaskState.Succeeded("done"), RunOutcome.Done)
        assertTrue("a done run is recorded", route != null)
        assertEquals("the route is in the store", 1, store.count())
        assertEquals("the owner's sentence is the template", "给张三发消息", store.all().single().template)
        assertEquals("one action was kept", 1, store.all().single().steps.size)
    }

    @Test
    fun failedUnverifiedPartialAndDisabledRunsSaveNothing() {
        val store = MikaRouteStore(temp.newFolder("routes"))
        val learning = learning(store)

        events().forEach(learning::event)
        assertNull(learning.finish(TaskState.Failed("model failed", com.wangzan101.mika.core.agent.FailKind.Model), RunOutcome.Done))

        events().forEach(learning::event)
        assertNull(learning.finish(TaskState.Succeeded("done", verified = false, reviewed = true), RunOutcome.Done))

        events().forEach(learning::event)
        assertNull(learning.finish(TaskState.Succeeded("done"), RunOutcome.Partial))

        val disabled = learning(store, enabled = false)
        events().forEach(disabled::event)
        assertNull(disabled.finish(TaskState.Succeeded("done"), RunOutcome.Done))
        assertEquals(0, store.count())
    }

    @Test
    fun theSavedRouteIsOfferedByTheMatchersCandidates() = runBlocking {
        val store = MikaRouteStore(temp.newFolder("routes"))
        val learning = learning(store)
        events().forEach(learning::event)
        learning.finish(TaskState.Succeeded("done"), RunOutcome.Done)

        val matcher = learning.matcher(StubModel())
        val candidates = matcher.candidates("给张三发消息")
        assertEquals("the same sentence finds the route", 1, candidates.size)
        assertEquals("给张三发消息", candidates.single().template)
    }

    @Test
    fun aFinishedLogDoesNotLeakIntoTheNextRun() {
        val store = MikaRouteStore(temp.newFolder("routes"))
        val learning = learning(store)
        events().forEach(learning::event)
        learning.finish(TaskState.Succeeded("done"), RunOutcome.Done)
        assertNull("the second finish has no stale events", learning.finish(TaskState.Succeeded("done"), RunOutcome.Done))
        assertEquals(1, store.count())
    }
}
