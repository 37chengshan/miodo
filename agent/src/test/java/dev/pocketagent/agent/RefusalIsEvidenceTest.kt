package dev.pocketagent.agent

import dev.pocketagent.agent.mika.MikaTraceEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * F5C-B3 item (a): a run that is refused before its loop leaves evidence that it was refused.
 *
 * Measured on VD01 20261128-135513 (`2365d20f`): 306 s, `final state: Stopped`, and **nothing** in either trace —
 * one planner row in the model trace and 8 observation rows, all of them from earlier runs. The card said
 * "task display refused reason=disconnected" and the logcat agreed (one line), but the two files a reader has are
 * supposed to answer "what did this run do": an empty file says "it did nothing", which is a different and wrong
 * claim.
 *
 * This pins the row's shape, which is what a reader greps for: the run's own id, the refusal detail in `error`, and
 * a phase that is not `screen` so it cannot be mistaken for a model call the loop made.
 */
class RefusalIsEvidenceTest {

    @get:Rule val files = TemporaryFolder()

    @Test
    fun aRefusedRunWritesWhyItWasRefused() {
        val file = files.newFile("model-trace.jsonl")
        val trace = ModelTrace(file, "m1-refused")
        // Exactly what EngineSession.refuseRun writes.
        trace.mika(
            "refusal",
            MikaTraceEvent(
                runId = "m1-refused", turn = 0, phase = "refusal", attempt = 1, model = "",
                firstTokenMs = null, durationMs = 0, reasoning = null, reply = "disconnected",
                toolCalls = emptyList(), callIds = emptyList(), usage = null,
                error = "RunRefused: disconnected", httpAttempts = 0,
            ),
        )
        val row = JSONObject(file.readText().trim())
        assertEquals("the run's own id", "m1-refused", row.getString("runId"))
        assertEquals("the refusal is the error, so a reader greps one field", "RunRefused: disconnected", row.getString("error"))
        assertEquals("and it is not a screen turn the loop made", "refusal", row.getString("phase"))
        assertEquals("no invented model call", 0, row.getJSONArray("toolCalls").length())
    }
}
