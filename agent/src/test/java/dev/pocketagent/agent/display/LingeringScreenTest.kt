package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.DebugConnectionId
import dev.pocketagent.m0c.display.VirtualDisplayLease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G6: a finished task's screen stays for the next sentence, and never leaks a helper.
 *
 * The device story (tt, 11-23): "打开 Notion" ended, the run released its display, Notion vanished with it, and the
 * follow-up "整理笔记" ran on a brand-new display where Notion was not open — so the model asked where. The other
 * half is the risk: a display nobody releases is a shell process and a hidden window alive forever.
 */
class LingeringScreenTest {

    private val released = mutableListOf<String>()
    private val logs = mutableListOf<String>()
    private var now = 1_000L
    private var healthyAnswer = true

    private fun lease(id: String) = VirtualDisplayLease(
        displayId = 41,
        leaseId = id,
        connection = DebugConnectionId(id),
    )

    private fun screen() = LingeringScreen(
        healthy = { _, _ -> healthyAnswer },
        clock = { now },
        idleTimeoutMs = 10 * 60 * 1000L,
        launch = { block -> kotlinx.coroutines.runBlocking { block() } },
        log = { logs += it },
    )

    private fun held(id: String = "lease-a", pkg: String = "notion.id", label: String = "Notion") =
        LingeringScreen.Held(lease(id), pkg, label, now, close = { released += id })

    @Test
    fun aDoneRunWithAnAppInFrontKeepsItsScreen() {
        val subject = screen()
        assertTrue(subject.keep(held()))
        assertEquals("the screen the next task will reuse", "Notion", subject.state.value?.label)
        assertEquals("notion.id", subject.state.value?.pkg)
        assertEquals("the helper's display id", 41, subject.state.value?.lease?.displayId)
        assertTrue("nothing is released yet: the screen is the point", released.isEmpty())
    }

    @Test
    fun theNextTaskReusesItAndItStopsLingering() {
        val subject = screen()
        subject.keep(held())
        val taken = subject.take()
        assertNotNull("the next run gets the same lease", taken)
        assertEquals("lease-a", taken!!.lease.leaseId)
        assertNull("while a run drives it, the UI is not showing a lingering screen", subject.state.value)
        assertTrue("a taken screen is not released", released.isEmpty())
    }

    @Test
    fun aTakenScreenThatEndsDoneLingersAgain() {
        val subject = screen()
        subject.keep(held())
        val taken = subject.take()!!
        // The run ended done with Notion still in front.
        assertTrue(subject.giveBack(taken, label = "Notion"))
        assertEquals("lease-a", subject.state.value?.lease?.leaseId)
        assertEquals("nothing was released in between", 0, released.size)
    }

    @Test
    fun anUnhealthyLeaseIsNotKept() {
        // The helper died while the phone sat there: keeping it would hand a dead display to the next task.
        val subject = screen()
        healthyAnswer = false
        assertFalse(subject.keep(held()))
        assertNull(subject.state.value)
        assertEquals("and it is released, not leaked", listOf("lease-a"), released)
    }

    @Test
    fun anUnhealthyLeaseIsNotReused() {
        val subject = screen()
        subject.keep(held())
        healthyAnswer = false
        assertNull("a dead helper is not reused", subject.take())
        assertEquals(listOf("lease-a"), released)
        assertNull(subject.state.value)
    }

    @Test
    fun theOwnerClosingItReleasesIt() {
        val subject = screen()
        subject.keep(held())
        assertTrue(subject.releaseNow(LingeringScreen.ReleaseReason.OWNER))
        assertEquals(listOf("lease-a"), released)
        assertNull(subject.state.value)
    }

    @Test
    fun theIdleTimeoutReleasesIt() {
        val subject = screen()
        subject.keep(held())
        now += 9 * 60 * 1000L
        assertFalse("nine minutes is not idle", subject.tick(now))
        now += 2 * 60 * 1000L
        assertTrue("eleven minutes is", subject.tick(now))
        assertEquals(listOf("lease-a"), released)
        assertTrue("the reason is on the record: ${logs.last()}", logs.last().contains("idle"))
    }

    @Test
    fun aScreenARunIsDrivingIsNeverIdle() {
        // A long task holds the lease; the timer must not take the display out from under it.
        val subject = screen()
        subject.keep(held())
        subject.take()
        now += 60 * 60 * 1000L
        assertFalse(subject.tick(now))
        assertTrue(released.isEmpty())
    }

    @Test
    fun aFailedRunDiscardsTheScreen() {
        val subject = screen()
        subject.keep(held())
        val taken = subject.take()!!
        subject.discard(taken, LingeringScreen.ReleaseReason.PROCESS_GONE)
        assertEquals(listOf("lease-a"), released)
        assertNull(subject.state.value)
    }

    @Test
    fun pairingLossReleasesIt() {
        val subject = screen()
        subject.keep(held())
        assertTrue(subject.releaseNow(LingeringScreen.ReleaseReason.PAIRING_LOST))
        assertEquals(listOf("lease-a"), released)
    }

    @Test
    fun closingTheSessionReleasesIt() {
        val subject = screen()
        subject.keep(held())
        assertTrue(subject.releaseNow(LingeringScreen.ReleaseReason.SESSION_CLOSED))
        assertEquals(listOf("lease-a"), released)
    }

    @Test
    fun aLeaseIsNeverReleasedTwice() {
        // The owner's close, the idle timer and a session close can all arrive; one display, one release.
        val subject = screen()
        subject.keep(held())
        subject.releaseNow(LingeringScreen.ReleaseReason.OWNER)
        subject.releaseNow(LingeringScreen.ReleaseReason.OWNER)
        subject.tick(now + 60 * 60 * 1000L)
        assertEquals("released exactly once", listOf("lease-a"), released)
    }

    @Test
    fun aReplacedScreenIsReleasedButTheNewOneIsKept() {
        val subject = screen()
        subject.keep(held("lease-a", pkg = "notion.id", label = "Notion"))
        assertTrue(subject.keep(held("lease-b", pkg = "com.tencent.mm", label = "微信")))
        assertEquals("only the replaced one", listOf("lease-a"), released)
        assertEquals("lease-b", subject.state.value?.lease?.leaseId)
    }

    @Test
    fun aLeaseThatDiedByItselfIsForgottenWithoutASecondClose() {
        // The helper process ended: the display is already gone, so the release path must not aim at it.
        val subject = screen()
        subject.keep(held())
        subject.forget("lease-a")
        assertNull(subject.state.value)
        assertTrue(released.isEmpty())
        assertFalse(subject.releaseNow(LingeringScreen.ReleaseReason.OWNER))
    }

    @Test
    fun aReleaseFailureIsLoggedAndDoesNotThrow() {
        val subject = LingeringScreen(
            healthy = { _, _ -> true },
            clock = { now },
            launch = { block -> kotlinx.coroutines.runBlocking { block() } },
            log = { logs += it },
        )
        val broken = LingeringScreen.Held(lease("lease-a"), "notion.id", "Notion", now, close = { error("shell is gone") })
        subject.keep(broken)
        assertTrue(subject.releaseNow(LingeringScreen.ReleaseReason.PAIRING_LOST))
        assertTrue("the failure is visible: $logs", logs.any { it.contains("release-failed") })
    }

    @Test
    fun theIdleTimeoutIsTenMinutes() {
        assertEquals(10 * 60 * 1000L, LingeringScreen.IDLE_TIMEOUT_MS)
    }
}
