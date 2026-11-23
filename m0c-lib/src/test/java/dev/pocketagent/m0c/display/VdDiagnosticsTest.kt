package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D3: the diagnostics page had a reader and no writer, so 「虚拟屏」 and 「心跳」 showed "—" on every device.
 *
 * The writer is the helper protocol itself: `HB <displayId>` is parsed in one place, and a display that is made
 * again after another is the reconnection the page counts. These tests pin the state the page reads — nothing about
 * how it is drawn.
 */
class VdDiagnosticsTest {

    @Test
    fun nothingHasHappenedOnAFreshProcess() {
        VdDiagnostics.reset()
        val diag = VdDiagnostics.state.value
        assertNull("no display yet", diag.displayId)
        assertNull("no beat yet", diag.lastBeatAtMs)
        assertEquals(0, diag.reconnects)
        assertFalse("the page shows dashes", diag.hasAnything)
    }

    @Test
    fun aHeartbeatFillsTheDisplayAndTheAge() {
        VdDiagnostics.reset()
        VdDiagnostics.beat(displayId = 41, atMs = 1_000L)
        val diag = VdDiagnostics.state.value
        assertEquals("the helper's own display id, not the one the app asked for", 41, diag.displayId)
        assertEquals(1_000L, diag.lastBeatAtMs)
        assertTrue(diag.hasAnything)
    }

    @Test
    fun aSecondHeartbeatMovesTheAgeAndKeepsTheCount() {
        // The page renders "12 s ago" from this number; a beat that did not move it would show a helper as dead.
        VdDiagnostics.reset()
        VdDiagnostics.beat(41, atMs = 1_000L)
        VdDiagnostics.reconnect()
        VdDiagnostics.beat(41, atMs = 3_000L)
        assertEquals(3_000L, VdDiagnostics.state.value.lastBeatAtMs)
        assertEquals("the reconnect is still on the record", 1, VdDiagnostics.state.value.reconnects)
    }

    @Test
    fun aReconnectIsCountedAndTheOldBeatIsDropped() {
        // The display the old helper had is gone: an age carried over from it would describe a helper that no
        // longer exists, which is the one thing the page must not do.
        VdDiagnostics.reset()
        VdDiagnostics.beat(41, atMs = 1_000L)
        VdDiagnostics.reconnect()
        assertEquals(1, VdDiagnostics.state.value.reconnects)
        assertNull(VdDiagnostics.state.value.lastBeatAtMs)
        assertEquals("the display id stays until a new beat names the new one", 41, VdDiagnostics.state.value.displayId)
    }

    @Test
    fun aReleaseClearsTheDisplayAndKeepsTheHistory() {
        VdDiagnostics.reset()
        VdDiagnostics.beat(41, atMs = 1_000L)
        VdDiagnostics.reconnect()
        VdDiagnostics.beat(42, atMs = 2_000L)
        VdDiagnostics.released()
        val diag = VdDiagnostics.state.value
        assertNull(diag.displayId)
        assertNull(diag.lastBeatAtMs)
        assertEquals("how often it reconnected is a fact about this process", 1, diag.reconnects)
    }

    @Test
    fun theHeartbeatLineCarriesTheDisplayTheHelperBelievesItOwns() {
        // The one seam that matters: the protocol line the helper writes is what feeds the page.
        val reply = HelperProtocol.parse("HB 17")
        assertTrue(reply is HelperProtocol.Reply.Heartbeat)
        assertEquals(17, (reply as HelperProtocol.Reply.Heartbeat).displayId)
        // A heartbeat without a usable id is a failure, not a useless beat.
        assertTrue(HelperProtocol.parse("HB") is HelperProtocol.Reply.Failed)
    }
}
