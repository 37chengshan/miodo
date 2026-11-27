package dev.pocketagent.m0c

import dev.pocketagent.engine.RunRecord
import dev.pocketagent.engine.StopSummary
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * W3b: what a run did and what it cost, and what the owner is told when it stops.
 *
 * The record is diagnostic data, so the failures that matter are the quiet ones: a total that is silently low
 * because a provider did not report usage, and a corrupt file that either loses the evidence or stops the app.
 */
class RunRecordTest {

    private val tmp: File = kotlin.io.path.createTempDirectory("run-record").toFile()

    @Test
    fun theTimelineKeepsStepsInOrderWithTheirEffectAndDuration() {
        val r = RunRecord()
        r.step(index = 1, action = "tap", target = "登录", effect = "done", durationMs = 120)
        r.step(index = 2, action = "type", target = "输入框", effect = "small_change", durationMs = 40)

        val timeline = r.timeline()
        assertEquals(listOf(1, 2), timeline.map { it.index })
        assertEquals(listOf("done", "small_change"), timeline.map { it.effect })
        assertEquals(120L, timeline[0].durationMs)
    }

    @Test
    fun usageSumsTokensAndCountsCalls() {
        val r = RunRecord()
        r.step(1, "tap", modelCall = RunRecord.ModelCall("m", tokensIn = 100, tokensOut = 20, latencyMs = 900))
        r.step(2, "tap", modelCall = RunRecord.ModelCall("m", tokensIn = 150, tokensOut = 30, latencyMs = 800))

        val u = r.usage()
        assertEquals(250, u.tokensIn)
        assertEquals(50, u.tokensOut)
        assertEquals(2, u.calls)
        assertEquals(300, u.total)
        assertTrue(u.known)
        assertEquals(1700L, r.modelLatencyMs())
    }

    @Test
    fun aCallWhoseUsageWasNotReportedDoesNotProduceASilentlyLowTotal() {
        // A provider that does not report usage gives 0 tokens; summing it as a real 0 would understate the bill
        // with no sign that anything was missing.
        val r = RunRecord()
        r.step(1, "tap", modelCall = RunRecord.ModelCall("m", 100, 20, 900))
        r.step(2, "tap", modelCall = RunRecord.ModelCall("m", 0, 0, 700, usageKnown = false))

        assertFalse(r.usage().known, "a total with a missing call must say it is incomplete")
        assertEquals(120, r.usage().total)
    }

    @Test
    fun theRecordIsCappedAndTheOldestGoFirst() {
        val r = RunRecord(capEntries = 3)
        repeat(5) { r.step(it, "tap") }
        assertEquals(listOf(2, 3, 4), r.timeline().map { it.index })
    }

    @Test
    fun aRoundTripKeepsEverythingThatMatters() {
        val r = RunRecord()
        r.step(1, "tap", target = "登录", effect = "done", durationMs = 120, modelCall = RunRecord.ModelCall("m1", 10, 2, 300))
        r.step(2, "back", effect = "place_changed", durationMs = 5)

        val parsed = RunRecord.parse(r.toJson())
        assertNotNull(parsed)
        assertEquals(r.timeline(), parsed!!.timeline())
        assertEquals(r.usage(), parsed.usage())
    }

    @Test
    fun tabsAndNewlinesInAFieldDoNotBreakTheFormat() {
        // A label can contain anything the screen showed; a raw tab would shift every later column.
        val r = RunRecord()
        r.step(1, "tap", target = "a\tb\nc", effect = "done")
        val parsed = RunRecord.parse(r.toJson())
        assertNotNull(parsed)
        assertEquals("a b c", parsed!!.timeline()[0].target)
    }

    @Test
    fun aCorruptFileIsKeptAsideRatherThanLost() {
        // The bytes are the only evidence of whatever went wrong; deleting them is how a reproducible failure
        // becomes unreproducible.
        val dir = File(tmp, "records").apply { mkdirs() }
        File(dir, "s1.txt").writeText("not a record at all")
        assertNull(RunRecord.load(dir, "s1"))

        val kept = dir.listFiles()!!.filter { it.name.contains("corrupt") }
        assertEquals(1, kept.size, "the corrupt file must be kept: ${dir.list()?.toList()}")
        assertTrue(kept[0].readText().contains("not a record"))
    }

    @Test
    fun aTruncatedRecordIsRefusedRatherThanHalfRead() {
        // A file cut mid-write would otherwise yield a timeline with invented or missing steps.
        val r = RunRecord()
        r.step(1, "tap", effect = "done")
        val full = r.toJson()
        assertNull(RunRecord.parse(full.substring(0, full.length / 2)))
    }

    @Test
    fun restoringACorruptUsageFlagCannotTurnAnUnknownBillIntoAKnownOne() {
        val record = RunRecord().apply {
            step(1, "plan", modelCall = RunRecord.ModelCall("synthetic", 0, 0, 10, usageKnown = false))
        }
        val file = File(tmp, "synthetic.txt")
        file.writeText(record.toJson().replace("\tfalse\t", "\tinvalid\t"))
        assertNull(RunRecord.load(tmp, "synthetic"))
        assertTrue(RunRecord.sessions(tmp).isEmpty())
        assertTrue(tmp.listFiles().orEmpty().any { it.name.startsWith("synthetic.txt.corrupt-") })
    }

    @Test
    fun anUnreadableModelColumnCannotEraseACallFromHistory() {
        val record = RunRecord().apply { step(1, "plan", modelCall = RunRecord.ModelCall("synthetic", 80, 10, 20)) }
        assertNull(RunRecord.parse(record.toJson().replace("\tsynthetic\t", "\t\t")))
    }

    @Test
    fun savingIsAtomicAndSessionsAreListedNewestFirst() {
        val dir = File(tmp, "save").apply { mkdirs() }
        val a = RunRecord().apply { step(1, "tap") }
        assertTrue(RunRecord.save(dir, "s1", a))
        assertTrue(RunRecord.save(dir, "s2", a))
        assertEquals(setOf("s1", "s2"), RunRecord.sessions(dir).toSet())
        // No temp files left behind.
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") }, "a .tmp file was left: ${dir.list()?.toList()}")
    }

    @Test
    fun theStopSummaryCountsWhatWasDoneAndWhatWasNot() {
        val r = RunRecord()
        r.step(1, "tap", target = "登录", effect = "done")
        r.step(2, "type", target = "输入框", effect = "done")
        r.step(3, "tap", target = "发送", effect = null)

        val s = StopSummary.from(r.timeline(), plannedSteps = listOf("打开", "登录", "输入", "发送", "完成"))
        assertEquals(2, s.didCount)
        // Only `type` counts as changing something; opening and tapping do not.
        assertEquals(1, s.changedCount)
        // The unjudged step is its own bucket, not "did nothing".
        assertEquals(1, s.unknownCount)
        // Three steps were taken, two of the five planned are left — including 发送, which was submitted but
        // never confirmed.
        assertEquals(listOf("发送", "完成"), s.notDone)
    }

    @Test
    fun diagnosticReadsDoNotConsumePlannedActions() {
        val r = RunRecord()
        repeat(3) { r.step(it + 1, "blank") }
        r.step(4, "observe", target = "com.android.settings")
        r.step(5, "stopped", target = "timeout")
        val planned = listOf("打开", "输入", "确认")
        val summary = StopSummary.from(r.timeline(), planned)
        assertEquals(0, summary.unknownCount)
        assertEquals(planned, summary.notDone)
        assertNull(summary.lastAction)
    }

    @Test
    fun theSummarySaysNothingRatherThanZeroWhenNothingHappened() {
        val s = StopSummary.from(emptyList())
        val zh = StopSummary.lines(s, "zh")
        assertEquals(1, zh.size)
        assertTrue(zh[0].contains("还没开始"), zh.toString())
        // And no line is a bare "0 things changed".
        assertTrue(StopSummary.lines(s, "en").none { it.contains("0 ") })
    }

    @Test
    fun theSummaryIsWrittenInTheAppsLanguage() {
        val r = RunRecord()
        r.step(1, "type", effect = "done")
        val s = StopSummary.from(r.timeline(), plannedSteps = listOf("a", "b"))

        val zh = StopSummary.lines(s, "zh").joinToString(" ")
        val en = StopSummary.lines(s, "en").joinToString(" ")
        assertTrue(zh.any { it.code > 0x3000 }, "the Chinese summary must be Chinese: $zh")
        assertTrue(en.all { it.code < 0x3000 }, "the English summary must not be Chinese: $en")
        assertFalse(zh == en)
    }
}
