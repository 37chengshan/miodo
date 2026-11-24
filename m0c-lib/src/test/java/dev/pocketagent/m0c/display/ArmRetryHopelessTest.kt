package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F6: with wireless debugging off, the second attempt cannot differ from the first. */
class ArmRetryHopelessTest {

    @Test
    fun aHopelessAttemptIsNotRepeatedAndDoesNotSleep() {
        var arms = 0
        var slept = 0L
        val ok = ArmPolicy.retrying(arm = { arms++; false }, sleep = { slept += it }, hopeless = { true })
        assertFalse(ok)
        assertEquals(1, arms)
        assertEquals(0L, slept)
    }

    @Test
    fun aPortThatAppearsLateIsStillWaitedFor() {
        var arms = 0
        val ok = ArmPolicy.retrying(arm = { ++arms == 2 }, sleep = {}, hopeless = { false })
        assertTrue(ok)
        assertEquals(2, arms)
    }

    @Test
    fun aWorkingChannelOutranksTheSwitch() {
        assertTrue(ArmPolicy.retrying(arm = { true }, sleep = {}, hopeless = { true }))
    }
}
