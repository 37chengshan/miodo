package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.observation.ObsKind
import com.wangzan101.mika.core.observation.Place
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.model.Usage
import dev.pocketagent.engine.EvidenceLedger
import dev.pocketagent.engine.Grounding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3 / EVID01: the run's evidence is the loop's own observations, and a verdict is about *this* run.
 *
 * The device evidence says the current production loop never feeds a real screen into `onObserved`, so "verified"
 * there would be a claim with no source. Mika's `RunEvent.Observed` carries the loop's ledger entry verbatim; the
 * bridge's job is to feed those into `EvidenceLedger` so `Grounding.check` compares an answer against what the run
 * actually read — and to keep a claim the phone never showed from being marked verified.
 */
class MikaEvidenceBridgeTest {

    private fun observed(step: Int, text: String, pkg: String? = "com.jingdong.app.mall"): RunEvent.Observed =
        RunEvent.Observed(
            atMs = step * 1_000L, step = step, text = text, id = step, kind = ObsKind.Read.wire,
            source = "phone", place = pkg?.let { Place.app(it) },
        )

    private fun reply(step: Int, tool: String?, args: String? = null): RunEvent.ModelReply =
        RunEvent.ModelReply(
            atMs = step * 1_000L, step = step, text = "", tool = tool, argsJson = args,
            inputTokens = 100, outputTokens = 10, cachedTokens = 0, latencyMs = 1_500,
        )

    private fun toolResult(step: Int, tool: String, callId: String?, json: String): RunEvent.ToolResult =
        RunEvent.ToolResult(
            atMs = step * 1_000L, step = step, tool = tool, resultJson = json, changed = null,
            screenshotId = null, durationMs = 120, callId = callId,
        )

    @Test
    fun observationsBecomeTheLedgerAndAVerifiedAnswerQuotesThem() {
        val bridge = MikaEvidenceBridge()
        bridge.event(observed(1, "京东 搜索栏 可口可乐330ml24瓶 ¥2359"))
        bridge.event(observed(2, "Mac mini M4 16GB ¥4499"))

        val answer = "屏幕显示 Mac mini M4 16GB 为「¥4499」"
        bridge.event(RunEvent.TaskEnded(atMs = 3_000, outcome = "succeeded", answerOrReason = answer))

        val state = bridge.state()
        assertEquals(2, state.observations)
        val verdict = state.verdict
        assertNotNull("an answer with a quoted claim must be checked", verdict)
        assertEquals(Grounding.Verdict.Verified, verdict!!.verdict)
        assertTrue(verdict.sources.any { it.pkg == "com.jingdong.app.mall" })
    }

    @Test
    fun aPriceThePhoneNeverShowedIsUnverified() {
        val bridge = MikaEvidenceBridge()
        bridge.event(observed(1, "京东 搜索栏 可口可乐330ml24瓶 ¥2359"))
        bridge.event(RunEvent.TaskEnded(atMs = 2_000, outcome = "succeeded", answerOrReason = "Mac mini M4 是 ¥4499"))

        val verdict = bridge.state().verdict!!
        assertEquals(Grounding.Verdict.Unverified, verdict.verdict)
        assertTrue(
            "the invented price must be named: " + verdict.ungrounded.joinToString { it.text },
            verdict.ungrounded.any { it.text.contains("4499") },
        )
    }

    @Test
    fun anAnswerWithNothingCheckableSaysSoRatherThanVerified() {
        val bridge = MikaEvidenceBridge()
        bridge.event(observed(1, "任意屏幕"))
        bridge.event(RunEvent.TaskEnded(atMs = 2_000, outcome = "succeeded", answerOrReason = "你想让我做什么？"))
        assertEquals(Grounding.Verdict.NothingToCheck, bridge.state().verdict!!.verdict)
    }

    @Test
    fun aBlankObservationIsNotEvidence() {
        val bridge = MikaEvidenceBridge()
        bridge.event(observed(1, "   "))
        assertEquals(0, bridge.state().observations)
        assertTrue(bridge.evidence().isEmpty())
    }

    @Test
    fun anErrorResultIsRecognisedAsOneAndKeepsItsCallId() {
        val bridge = MikaEvidenceBridge()
        bridge.event(reply(1, tool = "swipe", args = "{}"))
        bridge.event(
            toolResult(1, "swipe", callId = "call_003", json = """{"ok":false,"error":"invalid_arguments"}"""),
        )
        val tool = bridge.state().tools.single()
        assertTrue("a failed result must be marked failed", tool.isError)
        assertEquals("call_003", tool.callId)
        assertEquals("invalid_arguments", org.json.JSONObject(tool.resultJson).getString("error"))
    }

    @Test
    fun modelRowsKeepStepToolArgsAndTimings() {
        val bridge = MikaEvidenceBridge()
        bridge.event(
            RunEvent.ModelReply(
                atMs = 4_000, step = 3, text = "", tool = "swipe", argsJson = "{}",
                inputTokens = 900, outputTokens = 40, cachedTokens = 800, latencyMs = 17_022, retryWaitMs = 2_000,
                repliedAtMs = 4_000, model = "deepseek-v4.1-flash-eco",
            ),
        )
        val row = bridge.state().rows.single()
        assertEquals(3, row.step)
        assertEquals("swipe", row.tool)
        assertEquals(17_022L, row.latencyMs)
        assertEquals(2_000L, row.retryWaitMs)
        assertEquals("the trace must say which model ran", "deepseek-v4.1-flash-eco", row.model)
    }

    @Test
    fun theModelRowCallbackSeesEveryCall() {
        val rows = mutableListOf<MikaEvidenceBridge.MikaModelRow>()
        val bridge = MikaEvidenceBridge(onModelRow = { rows += it })
        bridge.event(reply(1, tool = "phone_observe"))
        bridge.event(reply(2, tool = null))
        assertEquals(listOf(1, 2), rows.map { it.step })
    }

    @Test
    fun aCancelledRunKeepsWhatItReadAndHasNoVerdict() {
        val bridge = MikaEvidenceBridge()
        bridge.event(observed(1, "设置 Android 版本 14"))
        bridge.event(RunEvent.TaskEnded(atMs = 2_000, outcome = "cancelled", answerOrReason = ""))
        assertEquals(1, bridge.state().observations)
        assertNull("a stopped run has no answer to check", bridge.state().verdict)
        assertEquals("cancelled", bridge.state().outcome)
    }

    @Test
    fun theBridgeIsTheLoopsSinkSoItCanBeHandedStraightToTheLoop() {
        // Compile-time property: the bridge is a RunSink, which is what AgentLoop(sink = …) takes.
        val sink: com.wangzan101.mika.core.record.RunSink = MikaEvidenceBridge()
        sink.event(reply(1, tool = "tap"))
        assertTrue(true)
    }
}
