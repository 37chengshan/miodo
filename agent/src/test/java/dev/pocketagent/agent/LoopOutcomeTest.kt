package dev.pocketagent.agent

import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MC-WIRE §8: every way a run can end becomes one line the owner can read.
 *
 * The loop's own words (TURNS, STRANDED, UNCERTAIN) never reach the screen: they say what happened to the
 * machine, not to the task. Each ending must still produce *something*, because a run that stops silently is
 * indistinguishable from one still working.
 */
class LoopOutcomeTest {

    @Test
    fun theStopSummaryCountsTheCardsDoneStepsAndNeverThePlan() {
        // 5f9282f0 review P1-1: the run record holds screens only, so a summary built from it listed every planned
        // step as "not done" under a card that showed them finished.
        val steps = listOf(
            Step("Opened settings", StepState.Done),
            Step("Typed the name", StepState.Done),
            Step("Save", StepState.Current),
        )
        val task = Row.Task(7, "Rename", "Settings", "example.settings", steps, listOf("Confirm"), TaskState.Running, 100)
        val summary = LoopOutcome.stopSummary(AgentUiState(rows = listOf(Row.User(1, "Rename"), task)))!!
        assertEquals(2, summary.didCount)
        assertTrue(summary.notDone.isEmpty())
        assertEquals(listOf("停之前做完了 2 步"), dev.pocketagent.engine.StopSummary.lines(summary, "zh"))
        assertEquals(null, LoopOutcome.stopSummary(AgentUiState(rows = listOf(Row.User(1, "hi")))))
        // 05caeebb review P1: no verified step says nothing, never "it stopped before doing anything".
        val unconfirmed = task.copy(steps = listOf(Step("Save", StepState.Current)))
        assertEquals(null, LoopOutcome.stopSummary(AgentUiState(rows = listOf(unconfirmed))))
    }

    @Test
    fun aDeclineKeepsPartialProgressWithoutCelebrating() {
        val steps = listOf(Step("Opened settings", StepState.Done), Step("Change setting", StepState.Current))
        val task = Row.Task(7, "Check setting", "Settings", "example.settings", steps, listOf("Confirm"), TaskState.Running, 100)
        val running = AgentUiState(rows = listOf(Row.User(1, "Check setting"), task), mood = Mood.Working)
        val stopped = LoopOutcome.finish(running, LoopResult.HandedBack(LoopHandback.DECLINED, "auth_cancel"), 200, "Not allowed")
        val card = stopped.rows.last() as Row.Task
        assertEquals(TaskState.Stopped, card.state)
        assertEquals("Not allowed", card.reason)
        assertEquals(steps, card.steps)
        assertTrue(card.upcoming.isEmpty())
        assertEquals(200L, card.endedAt)
        assertEquals(Mood.Ready, stopped.mood)

        val failed = LoopOutcome.finish(running, LoopResult.HandedBack(LoopHandback.UNCERTAIN), 200, "Could not verify")
        assertEquals(Mood.Tripped, failed.mood)
        assertEquals(StepState.Failed, (failed.rows.last() as Row.Task).steps.last().state)
        val ask = LoopOutcome.finish(running, LoopResult.Ask("Which entry?"), 200, null)
        assertEquals(Mood.Waiting, ask.mood)
        assertEquals("Which entry?", (ask.rows.last() as Row.Task).reason)
        val done = LoopOutcome.finish(running, LoopResult.Done("Sent", receipt = true), 200, null)
        assertEquals(Mood.Done, done.mood)
        assertEquals("Sent", (done.rows.last() as Row.Task).reason)
        assertEquals(StepState.Done, (done.rows.last() as Row.Task).steps.last().state)
    }

    @Test
    fun submittedAlarmKeepsItsVerificationMessageWithoutFailingTheTask() {
        val task = Row.Task(7, "Set alarm", "Clock", "example.clock",
            listOf(Step("Set alarm", StepState.Current)), emptyList(), TaskState.Running, 100)
        val answer = "Alarm request sent. Check Clock before setting it again."
        val submitted = LoopResult.Done(answer, verificationPending = true)
        val ended = LoopOutcome.finish(AgentUiState(rows = listOf(task)), submitted, 200, null)
        val row = ended.rows.single() as Row.Task
        assertEquals(TaskState.Done, row.state)
        assertEquals(answer, row.reason)
        assertEquals(StepState.Waiting, row.steps.single().state)
        assertEquals(null, LoopOutcome.modelWords(submitted))
    }

    @Test
    fun everyHandbackHasItsOwnKeyAndBilingualText() {
        val keys = LoopHandback.entries.map { LoopOutcome.reasonKey(it) }
        assertEquals("one key per reason, no sharing", LoopHandback.entries.size, keys.toSet().size)
        LoopHandback.entries.forEach { handback ->
            val key = LoopOutcome.reasonKey(handback)
            // English exists in code; the Chinese side is asserted against values/strings.xml by the copy test.
            val en = FixedTexts.text(key, *LoopOutcome.reasonArgs(handback, "pkg").toTypedArray())
            assertTrue("$key must have an English sentence", en.isNotBlank())
            assertTrue("$key must not show its own name", !en.contains(key.name))
        }
    }

    /** The chat is the model's: the app's own sentences are on the card or a notice. */
    @Test
    fun onlyTheModelsOwnAnswerIsAMessage() {
        assertEquals("wifi is home", LoopOutcome.modelWords(LoopResult.Done("wifi is home")))
        listOf(
            LoopResult.Done("Sent to Alice", receipt = true), LoopResult.Done("ok", ownerFinished = true),
            LoopResult.Done(dev.pocketagent.agent.display.CALENDAR_HANDED_OVER), LoopResult.Done(" "),
            LoopResult.Ask("which account?"), LoopResult.HandedBack(LoopHandback.TIME),
        ).forEach { assertEquals("$it", null, LoopOutcome.modelWords(it)) }
    }

    @Test
    fun doneAskAndHandedBackEachPickTheirOwnLine() {
        val done = LoopOutcome.line(LoopResult.Done("wifi is home"), "pkg")
        val ask = LoopOutcome.line(LoopResult.Ask("which account?"), "pkg")
        val back = LoopOutcome.line(LoopResult.HandedBack(LoopHandback.TIME), "pkg")
        assertTrue(setOf(done, ask, back).size == 3)
        assertTrue(done != back)
    }

    @Test
    fun theArgumentIsTheAnswerTheQuestionOrTheReason() {
        assertTrue(LoopOutcome.arg(LoopResult.Done("wifi is home"), "pkg") == "wifi is home")
        assertTrue(LoopOutcome.arg(LoopResult.Ask("which account?"), "pkg") == "which account?")
        // A handback's reason is its own sentence (reasonKey), not an argument to the headline.
        assertEquals("", LoopOutcome.arg(LoopResult.HandedBack(LoopHandback.STRANDED), "pkg"))
        assertTrue(FixedTexts.text(LoopOutcome.reasonKey(LoopHandback.STRANDED)).isNotBlank())
    }

    @Test
    fun aMergedRowLabelShowsOnlyItsTitleOnTheCard() {
        assertEquals("Network & internet…", LoopOutcome.shortLabel("Network & internet Mobile, Wi-Fi, hotspot"))
        assertEquals("网络和互联网…", LoopOutcome.shortLabel("网络和互联网 移动网络、WLAN、热点、流量"))
        assertEquals("短标签不动", LoopOutcome.shortLabel("短标签不动"))
        // No space inside the limit: cut at the limit, never inside a surrogate pair.
        val emoji = "😀".repeat(30)
        val cut = LoopOutcome.shortLabel(emoji)
        assertEquals(18, cut.removeSuffix("…").codePointCount(0, cut.length - 1))
    }

    @Test
    fun everyLaunchRefusalHasItsOwnBilingualSentence() {
        val keys = LaunchTarget.Refusal.entries.map { LoopOutcome.refusalKey(it) }
        assertEquals(LaunchTarget.Refusal.entries.size, keys.toSet().size)
        LaunchTarget.Refusal.entries.forEach { refusal ->
            assertTrue(FixedTexts.text(LoopOutcome.refusalKey(refusal)).isNotBlank())
        }
    }

}
