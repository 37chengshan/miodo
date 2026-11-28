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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5C: a call whose **arguments** carry the provider's leaked tool markup is named as that, not as bad JSON.
 *
 * VD01 20261128-152547, turns 4, 5 and 13, verbatim from `model-trace.slice.jsonl`:
 *
 * ```
 * phone_app_after_task: {"package">com.android.settings\n<｜DSML｜: "com.android.settings", "action": "close", ...}
 * phone_app_after_task: {"package">com.android.settings</parameter>\n<parameter: "com.android.settings", ...}
 * end_not_done:         {"message">已确认：设置中“关于手机”页面显示: "读取到 Android 版本", ...}
 * ```
 *
 * Each was refused as `invalid_arguments` with the message "not valid JSON", and turn 7's reasoning drew the wrong
 * conclusion from it: "The app_after_task tool isn't available." The tool was available; the model had written its
 * call out as text. The B3 rule still holds — the call is rejected, not repaired — but it now says why, and tells
 * the model both ways out: call again through tool calling, or finish in plain text.
 */
class MikaLeakedMarkupArgsTest {

    private val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)

    /** The three recorded argument strings, byte for byte. */
    private val recorded = listOf(
        "{\"package\">com.android.settings\n<\uFF5CDSML\uFF5C: \"com.android.settings\", \"action\": \"close\", \"reason\": \"只是查看版本信息，用完关闭\"}",
        "{\"package\">com.android.settings</parameter>\n<parameter: \"com.android.settings\", \"action\": \"close\", \"reason\": \"只是查看系统版本，无需保留\"}",
        "{\"message\">已确认：设置中“关于手机”页面显示: \"读取到 Android 版本\", \"subtype\": \"interaction_failed\", \"recoverable\": false}",
    )

    private class Screen : ScreenPort {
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

    /** Answers with exactly one recorded call, then prose. Returns what the model was told about that call. */
    private fun replyTo(args: String): String {
        val seen = StringBuilder()
        val model = object : ChatModel {
            override val capabilities = this@MikaLeakedMarkupArgsTest.capabilities
            private var turns = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turns++
                if (turns > 2) {
                    messages.filter { it.role == Role.Tool }.flatMap { it.parts }
                        .filterIsInstance<Part.ToolResult>().forEach { seen.append(it.content) }
                }
                // Turn 1 must open the phone group: Mika's screen tools do not exist until it is open, and the
                // recorded calls were made after a `phone_launch_app`, exactly as this opener reproduces.
                return if (turns == 1) {
                    ModelReply(
                        listOf(Part.ToolCall("c0", "phone_launch_app", "{\"package\":\"com.android.settings\"}")),
                        StopReason.ToolUse, null,
                    )
                } else if (turns == 2) {
                    ModelReply(listOf(Part.ToolCall("c1", "phone_app_after_task", args)), StopReason.ToolUse, null)
                } else {
                    ModelReply(listOf(Part.Text("Android 版本是 14")), StopReason.EndTurn, null)
                }
            }
        }
        runBlocking {
            AgentLoop(model = model, tools = toolDispatcher(Screen()), basePrompt = "screen", maxSteps = 6)
                .run("去设置看 Android 版本")
        }
        return seen.toString()
    }

    @Test
    fun aCallWrittenAsMarkupSaysSoInsteadOfNotValidJson() {
        Manifests.requireFeedback()
        for (args in recorded) {
            val told = replyTo(args)
            assertTrue("the model must be told the markup leaked, got: $told", told.contains("tool-call markup"))
            assertTrue("and it must not be told nothing ran for the wrong reason: $told", told.contains("nothing was run"))
            assertTrue(
                "the recovery names both ways out: $told",
                told.contains("tool calling") && told.contains("plain text"),
            )
            assertTrue("and the code is still invalid_arguments: $told", told.contains("invalid_arguments"))
        }
    }

    @Test
    fun ordinaryBadJsonStillSaysNotValidJson() {
        // The other half: a plain syntax error is not markup and must keep its own, shorter message.
        val told = replyTo("{\"package\": ")
        assertTrue("bad JSON keeps its message: $told", told.contains("not valid JSON"))
        assertTrue("and does not claim markup: $told", !told.contains("tool-call markup"))
    }
}

/** The feedback table has to actually hold the key, or the message the model reads is the key itself. */
private object Manifests {
    fun requireFeedback() {
        val text = com.wangzan101.mika.core.prompt.Feedback["leaked_markup_args"]
        assertTrue("the feedback entry exists: $text", text.contains("tool-call markup"))
        assertEquals("and is not the bare key", false, text == "leaked_markup_args")
    }
}
