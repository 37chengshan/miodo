package dev.pocketagent.agent

import dev.pocketagent.agent.display.RunObserver
import dev.pocketagent.engine.Grounding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3a/W3b attached to a run: the answer is checked against the screens the run read, and the run is recorded.
 *
 * The verdict is deliberately narrow. It can prove "the screen said this"; it cannot prove "this is the right
 * answer", so `Unverified` means the phone never showed the claim — never that the claim is false.
 */
class RunObserverTest {

    private fun observer() = RunObserver()

    @Test
    fun anAnswerWhoseClaimsWereOnScreenIsVerified() {
        val o = observer()
        o.onObserved(step = 1, pkg = "com.android.settings", text = "已连接到 AndroidWifi")
        o.onDone("已连接的是「AndroidWifi」。")

        assertEquals(Grounding.Verdict.Verified, o.verdict?.verdict)
        // And the citation points at the screen it came from, which is what makes the verdict useful.
        assertEquals("com.android.settings", o.verdict?.sources?.firstOrNull()?.pkg)
        assertEquals(1, o.verdict?.sources?.firstOrNull()?.step)
    }

    @Test
    fun anAnswerSayingSomethingTheScreenNeverShowedIsUnverified() {
        val o = observer()
        o.onObserved(step = 1, pkg = "com.android.settings", text = "已连接到 AndroidWifi")
        o.onDone("已连接的是「Office5G」。")

        assertEquals(Grounding.Verdict.Unverified, o.verdict?.verdict)
        assertEquals(listOf("Office5G"), o.verdict?.ungrounded?.map { it.text })
    }

    @Test
    fun anAnswerWithNothingCheckableIsNotMarkedEitherWay() {
        // "Which message should I send?" asserts nothing about a screen; calling it unverified would train
        // everyone to ignore the mark.
        val o = observer()
        o.onDone("要发哪一条？")
        assertEquals(Grounding.Verdict.NothingToCheck, o.verdict?.verdict)
        assertTrue("nothing to say about it", o.verdictLines("zh").isEmpty())
    }

    @Test
    fun aRunThatNeverAnsweredHasNoVerdictAtAll() {
        // `unverified` would claim the phone did not show something — but the run simply stopped.
        val o = observer()
        o.onObserved(step = 1, pkg = "com.x", text = "anything")
        o.onStopped("budget")
        assertNull(o.verdict)
        assertEquals("stopped", o.timeline().last().action)
    }

    @Test
    fun theTextTheAssistantTypedCannotVerifyItsOwnAnswer() {
        // The ledger excludes it; this pins that the observer is fed through the ledger rather than around it.
        val o = RunObserver(
            ledger = dev.pocketagent.engine.EvidenceLedger().also { it.noteTyped("今晚七点到家") },
        )
        o.onObserved(step = 1, pkg = "com.tencent.mm", text = "今晚七点到家\n发送")
        o.onDone("内容是「今晚七点到家」。")
        assertEquals(Grounding.Verdict.Unverified, o.verdict?.verdict)
    }

    @Test
    fun everyObservedScreenReachesTheRecord() {
        val o = observer()
        o.onObserved(step = 1, pkg = "com.a", text = "a")
        o.onObserved(step = 2, pkg = "com.b", text = "b")
        o.onDone("Done")

        val timeline = o.timeline()
        assertEquals(listOf("observe", "observe", "done"), timeline.map { it.action })
        assertEquals(listOf("com.a", "com.b"), timeline.take(2).map { it.target })
    }

    @Test
    fun theDoneStepCarriesTheVerdictSoATimelineCanShowIt() {
        val o = observer()
        o.onObserved(1, "com.android.settings", "已连接到 AndroidWifi")
        o.onDone("「AndroidWifi」")
        assertEquals("verified", o.timeline().last().effect)
    }

    @Test
    fun theVerdictLinesSayWhatTheCheckCanProveAndNoMore() {
        // Verified names where it was found; unverified says the screen did not show it. Neither says "correct".
        val good = observer().also {
            it.onObserved(1, "com.x", "已连接 Wi-Fi")
            it.onDone("「已连接 Wi-Fi」")
        }
        assertTrue(good.verdictLines("zh").single().contains("核对到了"))
        assertTrue(good.verdictLines("en").single().lowercase().contains("found on screen"))

        val bad = observer().also {
            it.onObserved(1, "com.x", "别的东西")
            it.onDone("「没有出现过的字」")
        }
        val line = bad.verdictLines("zh").single()
        assertTrue(line, line.contains("没能在屏幕上核对到"))
        assertTrue("it must not claim the answer is wrong: $line", !line.contains("错"))
    }

    @Test
    fun theVerdictIsReportedThroughTheCallbackAsWell() {
        // The UI marks an answer when it arrives, not by polling afterwards.
        var seen: Grounding.Record? = null
        val o = RunObserver(onVerdict = { seen = it })
        o.onObserved(1, "com.x", "hello")
        o.onDone("「hello」")
        assertNotNull(seen)
        assertEquals(Grounding.Verdict.Verified, seen?.verdict)
    }

    @Test
    fun aFinishedRunIsWrittenAndCanBeReadBack() {
        // W3b's persistence half: the record survives the process, which is the whole point of writing it.
        val dir = kotlin.io.path.createTempDirectory("run-store").toFile()
        val store = dev.pocketagent.agent.display.RunRecordStore(dir)
        val o = RunObserver(store = store, runId = "run-1")
        o.onObserved(1, "com.x", "hello")
        o.onDone("「hello」")

        assertTrue("a run that finished must leave a record", store.sessions().contains("run-1"))
        val loaded = store.load("run-1")!!
        assertEquals(o.timeline(), loaded.timeline())
        assertEquals(o.usage(), loaded.usage())
    }

    @Test
    fun theLatestFlowPublishesTheRunThatJustFinished() {
        // What a page observes instead of polling.
        val dir = kotlin.io.path.createTempDirectory("run-flow").toFile()
        val store = dev.pocketagent.agent.display.RunRecordStore(dir)
        assertNull(store.latest.value)
        RunObserver(store = store, runId = "run-2").apply {
            onObserved(1, "com.x", "hi")
            onDone("「hi」")
        }
        assertNotNull("the latest run must be observable", store.latest.value)
        assertEquals("done", store.latest.value?.timeline()?.last()?.action)
    }

    @Test
    fun aRunThatNeverFinishedLeavesNoRecord() {
        // Written at the end, so a killed run has none — which is the honest outcome, not a gap to paper over.
        val dir = kotlin.io.path.createTempDirectory("run-killed").toFile()
        val store = dev.pocketagent.agent.display.RunRecordStore(dir)
        RunObserver(store = store, runId = "run-3").onObserved(1, "com.x", "hi")
        assertTrue(store.sessions().isEmpty())
    }

    @Test
    fun theStoreKeepsABoundedNumberOfRuns() {
        val dir = kotlin.io.path.createTempDirectory("run-prune").toFile()
        val store = dev.pocketagent.agent.display.RunRecordStore(dir, keep = 3)
        repeat(6) { i ->
            store.save("run-$i", dev.pocketagent.engine.RunRecord().apply { step(1, "observe") })
        }
        assertEquals("only the newest are kept", 3, store.sessions().size)
    }

    @Test
    fun anEmptyRunRecordsOnlyWhatHappened() {
        val o = observer()
        o.onStopped("no_screen")
        assertEquals(1, o.timeline().size)
        assertEquals(0, o.usage().calls)
    }
}
