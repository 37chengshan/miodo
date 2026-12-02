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
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5C item 1: Mika has no success tool, so the prompt has to say that text finishes a task.
 *
 * Measured on VD01 20261128-144751: at turn 13 the model had read 「Android version 14」, and at turn 15 it called
 * `end_not_done` with `message: "已完成查看：…Android 版本为 14…"`. It had the answer and reported it through the
 * *failure* tool, because our one-line base prompt said "Call exactly one tool" and nothing said otherwise. The card
 * then read 「没办成」 for a task that was finished.
 *
 * These pin the two halves that make that impossible to reintroduce: what the prompt says, and what the loop does
 * with a plain-text reply.
 */
class MikaEndingContractTest {

    private val prompt = MIKA_BASE_PROMPT

    @Test
    fun thePromptSaysATextReplyFinishesTheTask() {
        assertTrue("it must say a plain-text reply is the end: $prompt", prompt.contains("plain text"))
        assertTrue("and that such a reply takes no tool call: $prompt", prompt.contains("no tool call"))
        assertFalse(
            "the old text said the opposite for the last step: $prompt",
            prompt.trim().endsWith("Call exactly one tool."),
        )
        assertTrue("a step that is not the last still names one tool: $prompt", prompt.contains("call exactly one tool"))
    }

    @Test
    fun thePromptSaysEndNotDoneIsNotForAFinishedTask() {
        // end_not_done is the only ending *tool*; leaving it unqualified is what invited the turn-15 call.
        assertTrue("the failure tool is named and distinguished: $prompt", prompt.contains("end_not_done"))
        assertTrue(
            "and the sentence says it means the task could not be done: $prompt",
            prompt.contains("could not be done"),
        )
    }

    @Test
    fun thePromptForbidsLeakingToolAndStepMechanicsIntoFinalReply() {
        assertTrue("prompt must forbid mentioning tool calls in final reply: $prompt", prompt.contains("never mention internal mechanics"))
        assertTrue("prompt must cover tool calls and execution steps: $prompt", prompt.contains("tool calls") && prompt.contains("execution steps"))
        assertTrue("prompt must cover 'calling tools/steps has ended': $prompt", prompt.contains("calling tools/steps has ended"))
    }

    @Test
    fun mikaOffersNoSuccessToolAtAll() {
        // The fact the prompt is describing: the only ending tool is the failure one. If this ever changes, the
        // prompt above must change with it, which is why the assertion is here rather than in a comment.
        // The public index is what a caller (and the prompt) can see; `GeneralGroup` itself is module-internal.
        val names = com.wangzan101.mika.core.assembly.knownToolNames()
        val ending = names.filter { it in setOf("finish", "done", "end_done", "complete", "end_not_done", "report_success") }
        assertEquals("exactly one ending tool, and it is the failure one", listOf("end_not_done"), ending)
        assertFalse("no success-flavoured ending exists", names.any { it.contains("done") && it != "end_not_done" })
    }

    @Test
    fun aPlainTextReplyEndsTheRunAsSucceeded() {
        val screen = object : ScreenPort {
            override suspend fun snapshot() = ScreenSnapshot("s1", "com.android.settings", emptyList(), 1080, 2400)
            override suspend fun screenshotPng() = null
            override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Ok(true)
            override suspend fun tapXY(x: Int, y: Int) = ActionResult.Ok(true)
            override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok(true)
            override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok(true)
            override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Ok(true)
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok(true)
            override suspend fun back() = ActionResult.Ok(true)
            override suspend fun pressKey(keyCode: Int) = ActionResult.Ok(true)
            override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok(true)
            override suspend fun waitStable(timeoutMs: Long) = true
            override suspend fun listApps() = emptyList<Pair<String, String>>()
        }
        // The model answers in prose and calls nothing, exactly as the prompt now asks.
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                ModelReply(listOf(Part.Text("Android 版本是 14")), StopReason.EndTurn, null)
        }
        val state = runBlocking {
            AgentLoop(model = model, tools = toolDispatcher(screen), basePrompt = prompt, maxSteps = 6)
                .run("去设置看 Android 版本")
        }
        assertTrue("the run succeeds: $state", state is TaskState.Succeeded)
        assertEquals(
            "and the answer is the model's own words",
            "Android 版本是 14",
            (state as TaskState.Succeeded).answer,
        )
    }

    @Test
    fun endNotDoneStillEndsAsAFailure() {
        // The other half: nothing above weakens the tool that means "could not do it".
        val screen = object : ScreenPort {
            override suspend fun snapshot() = ScreenSnapshot("s1", "com.android.settings", emptyList(), 1080, 2400)
            override suspend fun screenshotPng() = null
            override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Ok(true)
            override suspend fun tapXY(x: Int, y: Int) = ActionResult.Ok(true)
            override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok(true)
            override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok(true)
            override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Ok(true)
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok(true)
            override suspend fun back() = ActionResult.Ok(true)
            override suspend fun pressKey(keyCode: Int) = ActionResult.Ok(true)
            override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok(true)
            override suspend fun waitStable(timeoutMs: Long) = true
            override suspend fun listApps() = emptyList<Pair<String, String>>()
        }
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                ModelReply(
                    listOf(Part.ToolCall("c1", "end_not_done", """{"message":"没有那个页面"}""")),
                    StopReason.ToolUse,
                    null,
                )
        }
        val state = runBlocking {
            AgentLoop(model = model, tools = toolDispatcher(screen), basePrompt = prompt, maxSteps = 6)
                .run("去设置看 Android 版本")
        }
        assertTrue("still a failure: $state", state is TaskState.Failed)
    }
}
