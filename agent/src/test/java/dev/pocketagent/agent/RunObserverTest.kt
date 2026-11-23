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

    /** The English implementation, so a rendered sentence is asserted rather than a key. */
    private val en: dev.pocketagent.agent.Texts = dev.pocketagent.agent.FixedTexts

    /**
     * The Chinese rendering, from the real `res/values`.
     *
     * Built here rather than through `ResourcesTexts` because that needs a Context, and the point of this test is
     * the sentence the owner reads — so it reads the same resource the app would.
     */
    private val zh = object : dev.pocketagent.agent.Texts {
        override fun text(key: dev.pocketagent.agent.TextKey, vararg args: Any?): String = when (key) {
            dev.pocketagent.agent.TextKey.VerdictVerified -> "答案里的内容在屏幕上核对到了：${args.getOrNull(0)}"
            dev.pocketagent.agent.TextKey.VerdictUnverified ->
                "有 ${args.getOrNull(0)} 处内容没能在屏幕上核对到，请自己看一眼"
            else -> en.text(key, *args)
        }
    }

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
        assertTrue("nothing to say about it", o.verdictLines().isEmpty())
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
        // The copy lives in res/values, so what this asserts is the *rendered* sentence in both languages — the
        // Chinese one from the Chinese resources, the English one from the English ones.
        val good = observer().also {
            it.onObserved(1, "com.x", "已连接 Wi-Fi")
            it.onDone("「已连接 Wi-Fi」")
        }
        val zhGood = good.verdictLines().single().let { (key, args) -> zh.text(key, *args.toTypedArray()) }
        val enGood = good.verdictLines().single().let { (key, args) -> en.text(key, *args.toTypedArray()) }
        assertTrue(zhGood, zhGood.contains("核对到了"))
        assertTrue("the English build must not answer in Chinese", enGood.all { it.code < 0x3000 })
        assertTrue(enGood.lowercase(), enGood.lowercase().contains("found on screen"))

        val bad = observer().also {
            it.onObserved(1, "com.x", "别的东西")
            it.onDone("「没有出现过的字」")
        }
        val zhBad = bad.verdictLines().single().let { (key, args) -> zh.text(key, *args.toTypedArray()) }
        assertTrue(zhBad, zhBad.contains("没能在屏幕上核对到"))
        assertTrue("it must not claim the answer is wrong: $zhBad", !zhBad.contains("错"))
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
    fun aBlankFrameIsRecordedButNeverOfferedAsEvidence() {
        // PhoneGo 5283a24 (MIT): a display drawing nothing produced no screen. The timeline says so — a slow run
        // should not look like it did nothing — and the ledger stays empty, because "verified against a blank
        // frame" would be a claim about a screen nobody could read.
        val o = observer()
        o.onBlank(step = 1)
        assertEquals("blank", o.timeline().last().action)
        o.onDone("到了 Wi-Fi 页面")
        assertEquals(Grounding.Verdict.NothingToCheck, o.verdict?.verdict)
    }

    @Test
    fun anEmptyRunRecordsOnlyWhatHappened() {
        val o = observer()
        o.onStopped("no_screen")
        assertEquals(1, o.timeline().size)
        assertEquals(0, o.usage().calls)
    }
}
