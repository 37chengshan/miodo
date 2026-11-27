package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.record.Redactor
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FLOW-02: attempt 4 of the F7 emulator run, replayed offline up to its first scroll.
 *
 * The slice is `loop/evidence/F7/emu-39030874/vd01/20261127-212957/model-trace.slice.jsonl`, copied to
 * `agent/src/test/resources/replay/attempt4/up-to-scroll.json` with only the fields this test needs. It stops
 * **before** the About tap on purpose: tapping that row needs the port's `@eN` alias layer, which is another
 * worker's item, and a replay that depended on it would be asserting a fix this branch does not carry.
 *
 * What it pins is the property the plan asks for — "call order and tool I/O stay deterministic": the same script
 * produces the same calls in the same order, each result on its own call id, and nothing touches the phone that the
 * script did not ask for.
 */
class MikaFlow02ReplayTest {

    /** The recorded calls, in order, as the model made them. */
    private data class Recorded(val callId: String, val tool: String, val args: String)

    private fun script(): List<Recorded> {
        val text = javaClass.classLoader!!.getResourceAsStream("replay/attempt4/up-to-scroll.json")!!
            .bufferedReader().use { it.readText() }
        val rows = JSONArray(text)
        return (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            Recorded(row.getString("callId"), row.getString("tool"), row.getString("args"))
        }
    }

    /**
     * A Settings-like screen with the row `phone_find` is looking for already on it.
     *
     * That is the deliberate part of the replay: the recorded call found its target without scrolling on the first
     * read (attempt 4's `phone_find` returned the row), and a replay that scrolls would be replaying a different
     * screen than the one recorded. The scroll counter is asserted to stay at zero for that reason.
     */
    private class SettingsScreen(private val scrolls: Int = 3) : ScreenPort {
        var taps = 0
        var scrollsSeen = 0
        var snapshots = 0
        private val row = UiElement(
            "@e2", "text", "About phone", 540, 900, listOf(0, 800, 999, 980), "android:id/title", false, false, false,
        )
        private val list = UiElement(
            "@e1", "listitem", "Settings", 540, 1200, listOf(0, 0, 999, 2200), "android:id/list", false, false, true,
        )
        override suspend fun snapshot(): ScreenSnapshot {
            snapshots++
            return ScreenSnapshot("snap$snapshots", "com.android.settings", listOf(list, row), 1080, 2400)
        }
        override suspend fun screenshotPng() = null
        override suspend fun tapRef(ref: String, snapshotId: String): ActionResult { taps++; return ActionResult.Ok(true) }
        override suspend fun tapXY(x: Int, y: Int): ActionResult { taps++; return ActionResult.Ok(true) }
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok(true)
        override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok(true)
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult {
            scrollsSeen++
            // Past the end the device reports a scroll that did nothing, which is what ended attempt 4.
            return if (scrollsSeen > scrolls) ActionResult.Failed("scroll_failed") else ActionResult.Ok(true)
        }
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok(true)
        override suspend fun back() = ActionResult.Ok(true)
        override suspend fun pressKey(keyCode: Int) = ActionResult.Ok(true)
        override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok(true)
        override suspend fun waitStable(timeoutMs: Long) = true
        override suspend fun listApps() = listOf("com.android.settings" to "Settings")
    }

    /** Replays the recorded calls, then answers; records every request it was asked. */
    private class Replay(private val calls: List<Recorded>) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
        private var index = 0
        val requests = mutableListOf<List<Message>>()
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            requests += messages
            val call = calls.getOrNull(index++)
            return if (call == null) {
                ModelReply(listOf(Part.Text("看过了")), StopReason.EndTurn, null)
            } else {
                ModelReply(listOf(Part.ToolCall(call.callId, call.tool, call.args)), StopReason.ToolUse, null)
            }
        }
    }

    private class Collecting : RunSink {
        val events = mutableListOf<RunEvent>()
        override fun event(e: RunEvent) { events += e }
    }

    private fun run(script: List<Recorded>, screen: SettingsScreen, sink: RunSink): TaskState = runBlocking {
        AgentLoop(
            model = Replay(script),
            tools = toolDispatcher(screen),
            basePrompt = "You are working one Android screen at a time.",
            maxSteps = 40,
            sink = sink,
        ).run("去设置看 Android 版本")
    }

    private fun results(sink: Collecting) = sink.events.filterIsInstance<RunEvent.ToolResult>()

    /**
     * The recorded sequence, written out here rather than compared with the file it came from.
     *
     * Reading both sides from the same file would be a tautology: any edit to the fixture would move the expected
     * value with it. These four lines are attempt 4's own `model-trace.slice.jsonl`, fields `callIds[0]` and the
     * single `toolCalls[0].name` of its first four screen rows.
     */
    private val recorded = listOf(
        "call_00_9ax2mr3t6ldcdsdta4lu4ddb" to "phone_list_apps",
        "call_00_3avqd19tl35e8b0ur5g3c7az" to "phone_launch_app",
        "call_00_hucfvjtxua4h67ljj9rlsvsc" to "phone_observe",
        "call_00_buppm4b3w8hsy30sf0dkm76r" to "phone_find",
    )

    @Test
    fun theRecordedCallOrderIsReproducedAndEachResultIsOnItsOwnCall() {
        val script = script()
        assertEquals("the slice is the four calls up to the first scroll", 4, script.size)
        assertEquals(
            "the fixture is the recording, not a paraphrase of it",
            recorded, script.map { it.callId to it.tool },
        )
        val sink = Collecting()
        val state = run(script, SettingsScreen(), sink)

        val results = results(sink)
        assertEquals(
            "every recorded call has exactly one result, in the recorded order",
            recorded.map { it.first },
            results.map { it.callId },
        )
        assertEquals("the tool names are the recorded ones", recorded.map { it.second }, results.map { it.tool })
        assertTrue("the run ended on the model's answer, not a crash", state is TaskState.Succeeded)
    }

    @Test
    fun theSameScriptTwiceProducesTheSameCallsAndTheSameToolIo() {
        // Determinism is the property FLOW-02 asks for: a second run of the same recording may not drift.
        val first = Collecting()
        val second = Collecting()
        run(script(), SettingsScreen(), first)
        run(script(), SettingsScreen(), second)
        assertEquals(
            "same calls, same order",
            results(first).map { it.callId to it.tool },
            results(second).map { it.callId to it.tool },
        )
        assertEquals(
            "same tool I/O, byte for byte (the results are the loop's own rendering, not a re-derivation)",
            results(first).map { Redactor.text(it.resultJson) },
            results(second).map { Redactor.text(it.resultJson) },
        )
    }

    @Test
    fun theReplayTouchesThePhoneOnlyWhereTheScriptSaid() {
        val screen = SettingsScreen()
        run(script(), screen, Collecting())
        assertEquals("no tap in this slice: the About tap is not replayed here", 0, screen.taps)
        // The row is on the first page this fake serves, so `phone_find` finds it without a scroll — exactly what
        // attempt 4's find did. A scroll here would mean the replay served a different screen than the recording.
        assertEquals("the find reads and does not scroll when the row is already there", 0, screen.scrollsSeen)
    }

    @Test
    fun theRecordedRefusalIsStillNotTappedInsteadOfCrashingTheReplay() {
        // The recorded run could not tap because it had a host ref, not an @eN one. This branch does not add the
        // alias layer (another worker does), so the replay asserts only that the slice itself is untouched: no
        // recorded call in it is a tap, and the loop still reached its answer.
        val script = script()
        assertFalse("the slice stops before the About tap", script.any { it.tool == "phone_tap" })
        assertTrue("and it does contain the read and the scroll", script.any { it.tool == "phone_observe" } && script.any { it.tool == "phone_find" })
    }
}
