package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.LeaseLifecycle
import dev.pocketagent.m0c.display.LatestFrameBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lease lifetime: a stale lease can never touch a newer display, a dead helper kills the lease at
 * once, and closing is exactly-once even when several shutdown paths race.
 */
class LeaseLifecycleTest {

    @Test
    fun onlyACreatedLeaseCanBecomeReady() {
        val lease = LeaseLifecycle("lease-a", 4)
        assertEquals(LeaseLifecycle.State.CREATED, lease.current)
        assertFalse("not usable before the helper answered", lease.usable)
        assertTrue(lease.markReady())
        assertTrue(lease.usable)
        // A late second reply must not change anything.
        assertFalse("already ready", lease.markReady())
    }

    @Test
    fun aHelperExitInvalidatesTheLeaseImmediately() {
        val lease = LeaseLifecycle("lease-a", 4)
        lease.markReady()
        assertTrue("the first exit is what kills it", lease.onHelperExit())
        assertEquals(LeaseLifecycle.State.DEAD, lease.current)
        assertFalse("a dead lease is never usable again", lease.usable)
        assertFalse("markReady after death must not revive it", lease.markReady())
        assertFalse("a second exit is a no-op", lease.onHelperExit())
    }

    @Test
    fun closingIsExactlyOnceEvenWhenSeveralShutdownPathsRun() {
        val lease = LeaseLifecycle("lease-a", 4)
        lease.markReady()
        assertTrue("the first close releases", lease.beginClose())
        assertEquals(1, lease.releases)
        assertEquals(LeaseLifecycle.State.CLOSED, lease.current)
        // Owner stop, error path and task teardown can all arrive.
        assertFalse(lease.beginClose())
        assertFalse(lease.beginClose())
        assertEquals("the display must be released exactly once", 1, lease.releases)
        assertTrue(lease.terminal)
    }

    @Test
    fun aCloseAfterTheHelperDiedDoesNotReleaseAgain() {
        val lease = LeaseLifecycle("lease-a", 4)
        lease.markReady()
        assertTrue(lease.onHelperExit())
        // The display id may already belong to another task; a second release would hit theirs.
        assertFalse(lease.beginClose())
        assertEquals(0, lease.releases)
    }

    @Test
    fun aFailedStartAfterTheDisplayWasCreatedStillReleases() {
        val lease = LeaseLifecycle("lease-a", 4)
        lease.failAfterCreation()
        assertEquals(LeaseLifecycle.State.DEAD, lease.current)
        assertEquals(1, lease.releases)
        assertFalse(lease.usable)
        assertFalse("nothing left to close", lease.beginClose())
    }

    @Test
    fun aLeaseThatWasNeverReadyIsNotUsable() {
        val lease = LeaseLifecycle("lease-a", 4)
        assertFalse(lease.usable)
        assertFalse(lease.terminal)
        lease.beginClose()
        assertEquals(1, lease.releases)
        assertFalse(lease.beginClose())
    }

    @Test
    fun theLatestFrameBufferKeepsOneFrameAndCountsWhatItDrops() {
        val buffer = LatestFrameBuffer(maxBytes = 64)
        assertNull(buffer.take())
        assertTrue(buffer.offer(ByteArray(10), keyFrame = true, nowMillis = 1))
        assertTrue(buffer.offer(ByteArray(20), keyFrame = false, nowMillis = 2))
        // Latest only: the first frame is gone.
        val frame = buffer.take()
        assertNotNull(frame)
        assertEquals(20, frame!!.bytes.size)
        assertEquals(2L, frame.seq)
        assertEquals(2L, buffer.seq)
        assertNull("taking twice returns nothing", buffer.take())
    }

    @Test
    fun anOversizedOrEmptyFrameIsNeverKept() {
        val buffer = LatestFrameBuffer(maxBytes = 32)
        assertFalse("larger than the protocol allows", buffer.offer(ByteArray(33), keyFrame = true, nowMillis = 1))
        assertFalse(buffer.offer(ByteArray(0), keyFrame = true, nowMillis = 1))
        assertEquals(2, buffer.dropped)
        assertNull(buffer.take())
        assertEquals(0L, buffer.seq)
    }

    @Test
    fun clearingForgetsTheFrameWithoutLosingTheCounter() {
        val buffer = LatestFrameBuffer(maxBytes = 64)
        buffer.offer(ByteArray(8), keyFrame = true, nowMillis = 1)
        buffer.clear()
        assertNull(buffer.take())
        assertEquals("seq keeps growing across clears", 1L, buffer.seq)
    }
}
