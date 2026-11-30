package dev.pocketagent.agent.usage

import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The release export's contract: the field names `loop/f7/run-summary.py` validates, the redaction the debug trace
 * also applies, and "an unknown usage is counted, never zeroed". The write test runs under Robolectric so the external
 * files directory is real; the builder tests use fixed facts so no device clock leaks in.
 */
@RunWith(RobolectricTestRunner::class)
class DiagnosticExportTest {
    /**
     * B4 (11-29 walk): About → 导出问题日志 said "还没有记录" after an app restart, although every run's summary was
     * on disk. The newest one is what the owner sends once the process that ran it is gone (vivo kills it often).
     */
    @Test fun afterARestartTheNewestSummaryOnDiskIsTheOneToShare() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val older = DiagnosticExport.write(context, run().copy(runId = "m1-older"))!!.apply { setLastModified(1_000_000L) }
        val newer = DiagnosticExport.write(context, run().copy(runId = "m1-newer"))!!.apply { setLastModified(2_000_000L) }
        File(newer.parentFile, "summary-m1-half.json.tmp").apply { writeText("{}"); setLastModified(3_000_000L) }
        assertEquals("the newest finished summary, never a half-written one", newer, DiagnosticExport.newest(context))
        assertTrue(older.isFile)
    }

    @Test fun automaticAndManualExportsCannotDeleteEachOthersResult() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val diagnostic = run()
        val start = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val jobs = (1..8).map {
                pool.submit<List<File?>> {
                    start.await()
                    (1..20).map { DiagnosticExport.write(context, diagnostic) }
                }
            }
            start.countDown()
            val files = jobs.flatMap { it.get(20, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(160, files.size)
            files.forEach { file ->
                assertNotNull("every concurrent caller receives its shareable file", file)
                assertTrue("another exporter cannot delete a completed summary", file!!.isFile)
                assertEquals(diagnostic.runId, JSONObject(file.readText()).getJSONObject("run").getString("runId"))
            }
        } finally { pool.shutdownNow() }
    }
    private val facts = AppFacts(
        packageName = "dev.pocketagent.appui.proto", versionName = "0.0.1-t10", versionCode = 10,
        device = "V2405A", manufacturer = "vivo", api = 37,
    )

    private fun run(state: String = "Done", usage: UsageDiagnostic? = unknownUsage()) = RunDiagnostic(
        runId = "m1-abc12345",
        engine = "mika",
        startedAtUtc = "2026-11-29T13:58:00Z",
        endedAtUtc = "2026-11-29T14:00:00Z",
        wallMs = 120000,
        firstTokenMs = 2500,
        finalState = state,
        endReason = if (state == "Done") null else "app_closed_by_system",
        turns = listOf(
            TurnDiagnostic(1, "planner", "deepseek-v4.1-flash-eco", 2500, 5000,
                listOf(ToolCallDiagnostic("phone_observe", "COMPLETED"))),
            TurnDiagnostic(2, "screen", "deepseek-v4.1-flash-eco", 1800, 4000),
        ),
        actions = listOf(ActionDiagnostic("a-1", "tap", "Verified", 120)),
        approvals = listOf(ApprovalDiagnostic("a-2", isSend = true, result = "allowed", origin = "test_hook")),
        usage = usage,
        errors = listOf(ErrorDiagnostic("screen", "Network", 4000,
            "provider rejected api_key=sk-test-123456789 at https://api.test/v1?key=private")),
        evidence = EvidenceDiagnostic(modelTrace = true, observeTrace = false, journal = true),
        taskText = "send https://example.test/path?q=secret now",
    )

    private fun unknownUsage() = UsageDiagnostic(inputTokens = 0, outputTokens = 0, cachedInputTokens = 0,
        reasoningTokens = 0, calls = 4, callsWithoutUsage = 2)

    @Test fun theExportCarriesTheProtocolsFields() {
        val json = DiagnosticExport.buildExport(facts, run(), exportedAtUtc = "2026-11-29T14:05:00Z")
        assertEquals("miodo.run-summary/1", json.getString("schema"))
        assertEquals("2026-11-29T14:05:00Z", json.getString("exportedAtUtc"))
        val app = json.getJSONObject("app")
        assertEquals("dev.pocketagent.appui.proto", app.getString("package"))
        assertEquals("V2405A", app.getString("device"))
        assertEquals(37, app.getInt("api"))
        val r = json.getJSONObject("run")
        assertEquals("m1-abc12345", r.getString("runId"))
        assertEquals("mika", r.getString("engine"))
        assertEquals("Done", r.getString("finalState"))
        assertEquals(120000L, r.getLong("wallMs"))
        assertEquals(2, r.getJSONArray("turns").length())
        assertEquals("phone_observe", r.getJSONArray("turns").getJSONObject(0).getJSONArray("toolCalls")
            .getJSONObject(0).getString("name"))
        assertEquals("Verified", r.getJSONArray("actions").getJSONObject(0).getString("state"))
        assertTrue(r.getJSONArray("approvals").getJSONObject(0).getBoolean("isSend"))
        assertEquals("test_hook", r.getJSONArray("approvals").getJSONObject(0).getString("origin"))
        assertEquals(1, r.getJSONArray("errors").length())
        assertTrue(r.getJSONObject("evidence").getBoolean("modelTrace"))
        assertFalse(r.getJSONObject("evidence").getBoolean("observeTrace"))
    }

    @Test fun anUnknownUsageIsCountedAndNeverZeroed() {
        val r = DiagnosticExport.buildExport(facts, run(), exportedAtUtc = "2026-11-29T14:05:00Z")
            .getJSONObject("run").getJSONObject("usage")
        assertEquals(4, r.getInt("calls"))
        assertEquals(2, r.getInt("callsWithoutUsage"))
        assertEquals(0, r.getInt("inputTokens"))
        assertEquals(0, r.getInt("outputTokens"))
    }

    @Test fun errorsAndQueriesAreRedacted() {
        val r = DiagnosticExport.buildExport(facts, run(), exportedAtUtc = "2026-11-29T14:05:00Z").getJSONObject("run")
        val message = r.getJSONArray("errors").getJSONObject(0).getString("message")
        assertFalse(message.contains("sk-test-123456789"))
        assertFalse(message.contains("private"))
        assertTrue(message.contains("[redacted]"))
        assertEquals("api_key=[redacted]", message.substringAfter("rejected ").substringBefore(" at"))
    }

    @Test fun theTaskTextIsAbsentUnlessContentIsAskedFor() {
        val off = DiagnosticExport.buildExport(facts, run(), includeContent = false,
            exportedAtUtc = "2026-11-29T14:05:00Z").getJSONObject("run")
        assertFalse(off.has("taskText"))
        val on = DiagnosticExport.buildExport(facts, run(), includeContent = true,
            exportedAtUtc = "2026-11-29T14:05:00Z").getJSONObject("run")
        val text = on.getString("taskText")
        assertTrue(text.contains("send"))
        assertFalse(text.contains("secret"))
    }

    @Test fun aStartFailureIsRecordedAsItsOwnField() {
        val failedStart = run().copy(startFailure = "engine not responding after 15006 ms",
            finalState = "Failed", endReason = "aborted")
        val r = DiagnosticExport.buildExport(facts, failedStart, exportedAtUtc = "2026-11-29T14:05:00Z")
            .getJSONObject("run")
        assertEquals("engine not responding after 15006 ms", r.getString("startFailure"))
        assertEquals("Failed", r.getString("finalState"))
    }

    @Test fun writingTheExportLeavesAPullableFile() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = DiagnosticExport.write(context, run(), includeContent = false)
        assertNotNull(file)
        assertTrue(file!!.isFile)
        assertTrue(file.name.startsWith("summary-m1-abc12345-"))
        val parsed = JSONObject(file.readText())
        assertEquals("miodo.run-summary/1", parsed.getString("schema"))
        assertEquals("Done", parsed.getJSONObject("run").getString("finalState"))
        file.delete()
    }
}
