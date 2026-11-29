package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6: no ADB port at all is not "adbd is still coming up".
 *
 * On vivo the pairing transport had no port and the task still waited the full 8 s arm budget (three attempts and
 * two 2 s pauses). A port that does not exist cannot appear because the code slept; the first attempt is the answer.
 */
class ArmNoPortTest {

    @Test
    fun aMissingPortEndsTheRetriesAfterTheFirstAttempt() {
        var attempts = 0
        var slept = 0L
        var noPort = true
        val ok = ArmPolicy.retrying(
            arm = { attempts++; false },
            sleep = { slept += it },
            // The same fact M0cService records inside `armOnce`: discoverAdbPort answered null.
            hopeless = { ArmPolicy.hopeless(noPort, wirelessDebuggingOn = true) },
            now = { 0L },
        )
        assertFalse(ok)
        assertEquals("one discovery, not three", 1, attempts)
        assertEquals("and no backoff on a port that is not there", 0L, slept)
    }

    @Test
    fun aPortThatAppearsLateIsStillWaitedFor() {
        // The behaviour this must not break: a failure for another reason (a connect that timed out while adbd was
        // coming up) is not hopeless, so the second attempt still runs. Only a *missing port* stops the retries.
        var attempts = 0
        var noPort = false
        val ok = ArmPolicy.retrying(
            arm = {
                attempts++
                noPort = false
                attempts == 2
            },
            sleep = {},
            hopeless = { ArmPolicy.hopeless(noPort, wirelessDebuggingOn = true) },
            now = { 0L },
        )
        assertTrue(ok)
        assertEquals(2, attempts)
    }

    @Test
    fun wirelessDebuggingOffIsStillHopeless() {
        assertTrue(ArmPolicy.hopeless(noAdbPort = false, wirelessDebuggingOn = false))
        assertFalse(ArmPolicy.hopeless(noAdbPort = false, wirelessDebuggingOn = true))
    }
}
