package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.ArmPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-PROD-A item 2: how an arming attempt behaves.
 *
 * Three rules, each one a bug that has happened on this phone: a shell round trip on Main, a single
 * attempt that fails while adbd is still coming up after a pairing, and "the socket answered" being
 * mistaken for "this is a shell".
 */
class ArmPolicyTest {

    @Test
    fun onlyUid2000IsAShell() {
        assertTrue(ArmPolicy.isShellIdentity("uid=2000(shell) gid=2000(shell) groups=2000(shell) context=u:r:shell:s0"))
        // The acceptance line is the exact token, not "the command ran": an app uid that answered the
        // shell service (a relay, or a broken fd) is not a shell.
        assertFalse(ArmPolicy.isShellIdentity("uid=10123(u0_a123) gid=10123(u0_a123)"))
        assertFalse(ArmPolicy.isShellIdentity("uid=2001(radio)"))
        assertFalse(ArmPolicy.isShellIdentity(""))
    }

    @Test
    fun aFailureIsRetriedUpToThreeTimesAndThenGivenUpOn() {
        var attempts = 0
        val ok = ArmPolicy.retrying(
            arm = { attempts++; false },
            sleep = {},
        )
        assertFalse(ok)
        assertEquals("a phone with no adbd must not be retried forever", 3, attempts)
    }

    @Test
    fun theFirstSuccessEndsTheRetries() {
        var attempts = 0
        val sleeps = mutableListOf<Long>()
        val ok = ArmPolicy.retrying(
            arm = { attempts++; attempts == 2 },
            sleep = { sleeps += it },
        )
        assertTrue(ok)
        assertEquals("a success must not be followed by another attempt", 2, attempts)
        assertEquals("one backoff between two attempts", listOf(ArmPolicy.BACKOFF_MS), sleeps)
    }

    @Test
    fun anAttemptThatThrowsIsAFailedAttemptNotACrash() {
        var attempts = 0
        val ok = ArmPolicy.retrying(
            arm = { attempts++; if (attempts < 3) throw IllegalStateException("shell closed") else true },
            sleep = {},
        )
        assertTrue("a throwing attempt is retried like any other failure", ok)
        assertEquals(3, attempts)
    }

    @Test
    fun theBackoffIsBoundedSoAPhoneWithoutAdbdStillAnswers() {
        // 3 attempts with one 2 s pause between each pair: the whole arming stays under seven seconds,
        // which matters because it runs before the first step of a task.
        assertEquals(2_000L, ArmPolicy.BACKOFF_MS)
        assertEquals(3, ArmPolicy.ATTEMPTS)
    }

    @Test
    fun anAttemptIsNotStartedPastTheDeadline() {
        // AUTO-STALL: attempts were the only limit, and each one measured 27–44 s, so "three attempts" was two
        // minutes of a task frozen on its first step. The deadline is what bounds it now: a clock that has
        // already passed means no attempt runs at all.
        var attempts = 0
        var now = 1_000L
        val ok = ArmPolicy.retrying(
            arm = { attempts++; false },
            sleep = {},
            deadlineAtMs = 1_000L,
            now = { now },
        )
        assertFalse(ok)
        assertEquals("nothing may run once the budget is spent", 0, attempts)
    }

    @Test
    fun theSleepAfterAFailedAttemptIsChargedToTheBudget() {
        // The bug this pins: a deadline that only stops the *next* attempt still spends a full backoff, so a
        // caller waits for a call it had already given up on. Attempt 1 runs at 0–3 s, the sleep is then capped
        // to the 2 s that are left, and attempt 2 therefore starts at 5 s — where the check says stop.
        val slept = mutableListOf<Long>()
        var attempts = 0
        var now = 0L
        val ok = ArmPolicy.retrying(
            arm = { attempts++; now += 3_000; false },
            sleep = { slept += it; now += it },
            deadlineAtMs = 5_000,
            now = { now },
        )
        assertFalse(ok)
        assertEquals("the pause is clipped to the time that is actually left", listOf(2_000L), slept)
        assertEquals("and no attempt starts at or after the deadline", 1, attempts)
    }

    @Test
    fun aSuccessInsideTheBudgetStillWins() {
        var now = 0L
        val ok = ArmPolicy.retrying(
            arm = { now += 500; true },
            sleep = { now += it },
            deadlineAtMs = 8_000,
            now = { now },
        )
        assertTrue("a shell that arrives in time must be used", ok)
    }

    @Test
    fun theMainThreadIsRecognisedByItsLooperNotByItsName() {
        val main = Any()
        val worker = Any()
        assertTrue("the UI looper is the one to refuse", ArmPolicy.isMainThread(main, main))
        assertFalse("another looper is a worker", ArmPolicy.isMainThread(worker, main))
        assertFalse("no looper at all is not the main thread", ArmPolicy.isMainThread(null, main))
        assertFalse("and a missing main looper cannot make anyone main", ArmPolicy.isMainThread(main, null))
    }
}
