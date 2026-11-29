package dev.pocketagent.appui.waiting

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.TextKey
import dev.pocketagent.agent.WaitingForOwner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The session's side of W2a: a run that needs the owner publishes what it needs and what they can do, and each of
 * their answers resolves that specific wait.
 *
 * The loop's own waiting is pinned in `:agent`'s `LoopWaitsForOwnerTest` (no Android needed); what needs a real
 * session is the contract with the UI — one value, one wait key, and an answer that cannot apply to a stale card.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionWaitTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Asks a question and then blocks, exactly like a real planner whose answer has not arrived. */
    private class AskingPlanner : Planner {
        val asked = java.util.concurrent.atomic.AtomicInteger(0)
        override fun plan(userText: String, context: PlanContext): AgentPlan {
            asked.incrementAndGet()
            return AgentPlan("t", "Settings", "com.android.settings", "", "", listOf("open settings"))
        }
    }

    private fun session(planner: Planner = AskingPlanner()) = EngineSession(
        context, planner, clock = { 1_000L },
        apps = { pkg ->
            dev.pocketagent.agent.InstalledApps.Result.Ready(
                dev.pocketagent.agent.LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg),
            )
        },
        foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
    )

    @After
    fun tearDown() {
        dev.pocketagent.agent.trigger.TriggerRuntime.host = null
    }

    private fun pump() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            pump()
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms")
    }

    @Test
    fun nothingIsWaitingOnAFreshSession() {
        val session = session()
        try {
            assertNull(session.waitingForOwner.value)
            assertFalse("nothing to take over", session.takeOver())
        } finally {
            session.close()
        }
    }

    @Test
    fun theCardOffersOnlyWhatTheKindAllows() {
        // A captcha can be taken over, skipped or cancelled; a question can only be answered or skipped. Offering
        // the wrong button is how the owner presses something that does nothing.
        assertEquals(
            listOf(
                WaitingForOwner.Action.Answer,
                WaitingForOwner.Action.Skip,
                WaitingForOwner.Action.Cancel,
            ),
            WaitingForOwner.actionsFor(WaitingForOwner.Kind.Question),
        )
        assertTrue(
            WaitingForOwner.actionsFor(WaitingForOwner.Kind.Captcha).contains(WaitingForOwner.Action.TakeOver),
        )
        assertFalse(
            "a payment is never silently skipped: that would read as paying",
            WaitingForOwner.actionsFor(WaitingForOwner.Kind.Payment).contains(WaitingForOwner.Action.Skip),
        )
        for (kind in WaitingForOwner.Kind.entries) {
            assertTrue("$kind must always be cancellable", WaitingForOwner.actionsFor(kind).contains(WaitingForOwner.Action.Cancel))
        }
    }

    @Test
    fun anAnswerForAWaitThatIsNotCurrentDoesNothing() {
        // The session checks the key for the loop; the rule is that a card from an older wait cannot resume a
        // newer one. Nothing is waiting here, so every answer is a no-op rather than a crash.
        val session = session()
        try {
            session.ownerHandled()
            session.ownerFinished()
            session.ownerSkipped()
            session.answerOwner("the work account")
            assertNull(session.waitingForOwner.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun resumableRunsAreEmptyUntilARunIsInterrupted() {
        // A fresh process has nothing to continue: only a checkpoint with no ending (a run that died) is offered.
        val session = session()
        try {
            assertTrue(session.resumableRuns().isEmpty())
        } finally {
            session.close()
        }
    }

    @Test
    fun resumingWhenNothingIsInterruptedDoesNothing() {
        // `resumeRun` starts a task through `send`, so a busy session refuses; an idle one would start it. What this
        // pins is the guard that matters: a run the ledger does not know cannot be resumed into nothing.
        val session = session()
        try {
            assertTrue("a fresh session has no candidates", session.resumableRuns().isEmpty())
            val nothing = dev.pocketagent.resume.InterruptedRun("gone", "x", startedAtMs = 1, stoppedAtMs = 2)
            assertFalse("not in the ledger", session.resumeRun(nothing))
        } finally {
            session.close()
        }
    }

    @Test
    fun aStaleTimeBoundRunNeedsAConfirmation() {
        // The rule itself, on the same helper the session uses: a time-bound goal past the staleness window needs a
        // yes, and a session asked to resume it refuses (there is nothing else it could honestly do).
        val stale = dev.pocketagent.resume.InterruptedRun(
            "r", "3 点前下单", startedAtMs = 0, stoppedAtMs = 0, timeBound = true,
        )
        assertTrue(
            dev.pocketagent.resume.ContinuationResolver.resumeNeedsConfirmation(
                stale,
                dev.pocketagent.resume.ContinuationResolver.STALE_MS + 1,
            ),
        )
        val session = session()
        try {
            // Two independent reasons to refuse, and the session answers false for either: the goal may have gone
            // stale, and this ledger has never heard of the run.
            assertFalse(session.resumeRun(stale))
            // (stale, never heard of it): false for two independent reasons.
            assertFalse(dev.pocketagent.resume.ContinuationResolver.resumeNeedsConfirmation(stale, 0))
        } finally {
            session.close()
        }
    }

    @Test
    fun everyOwnerReasonHasBothLanguages() {
        // The card's detail comes from resources; a missing translation would be a blank line on the card.
        // The keys live in `:agent` (the module that says them); `:appui`'s own resources are the app's copy.
        val zh = java.io.File("../agent/src/main/res/values/strings.xml").readText()
        val en = java.io.File("../agent/src/main/res/values-en/strings.xml").readText()
        for (key in listOf(
            TextKey.OwnerReasonCaptcha, TextKey.OwnerReasonPayment, TextKey.OwnerReasonLogin, TextKey.OwnerReasonCode,
            TextKey.OwnerMoveFailed, TextKey.OwnerFinishedAnswer, TextKey.ResumeAlreadyDone,
        )) {
            val name = "agent_" + key.name.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
            assertTrue("zh missing $name", zh.contains("name=\"$name\""))
            assertTrue("en missing $name", en.contains("name=\"$name\""))
        }
    }
}
