package dev.pocketagent.m0c

import dev.pocketagent.selfcheck.SelfCheckTarget
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The self-check surface is on only during a run; a crashed run's marker expires instead of haunting the inbox. */
class SelfCheckTargetTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun theMarkerIsActiveAfterEnablingAndGoneAfterDisabling() {
        SelfCheckTarget.disable(dir)
        assertFalse(SelfCheckTarget.active(dir, now = 1_000))
        SelfCheckTarget.enable(dir, now = 1_000)
        assertTrue(SelfCheckTarget.active(dir, now = 1_500))
        SelfCheckTarget.disable(dir)
        assertFalse(SelfCheckTarget.active(dir, now = 1_500))
    }

    @Test
    fun aMarkerOlderThanTenMinutesDoesNotTurnTheInboxIntoATestPage() {
        SelfCheckTarget.enable(dir, now = 1_000)
        assertTrue(SelfCheckTarget.active(dir, now = 1_000 + SelfCheckTarget.MAX_AGE_MS))
        assertFalse(SelfCheckTarget.active(dir, now = 1_000 + SelfCheckTarget.MAX_AGE_MS + 1))
    }

    @Test
    fun aClockThatJumpedBackwardsDoesNotMakeTheMarkerPermanent() {
        SelfCheckTarget.enable(dir, now = 10_000)
        assertFalse(SelfCheckTarget.active(dir, now = 9_000), "a marker from the future is not valid forever")
    }

    @Test
    fun theMarkerOnlyTurnsTheInboxIntoATestPageOnTheRecordedDisplay() {
        SelfCheckTarget.enable(dir, displayId = 7, now = 1_000)
        assertTrue(SelfCheckTarget.active(dir, displayId = 7, now = 1_500))
        assertFalse(SelfCheckTarget.active(dir, displayId = 0, now = 1_500), "the owner's main inbox stays normal")
        assertTrue(SelfCheckTarget.active(dir, now = 1_500), "no display in the query keeps the time-only answer")
    }
}
