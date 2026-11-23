package dev.pocketagent.agent

import dev.pocketagent.agent.WaitingForOwner.TakeOverFrom
import org.junit.Assert.assertEquals
import org.junit.Test

class TakeOverFromTest {

    @Test
    fun `a run on the owner's screen has nothing to move`() {
        assertEquals(TakeOverFrom.OwnerScreen, WaitingForOwner.takeOverFrom(serviceDisplay = 0, runDisplay = 0))
    }

    @Test
    fun `a hidden screen the service still holds is moved from`() {
        assertEquals(TakeOverFrom.TaskDisplay, WaitingForOwner.takeOverFrom(serviceDisplay = 55, runDisplay = 55))
    }

    @Test
    fun `a rebound service that lost the hidden screen never reads as the owner's screen`() {
        // 11-22 device: the accessibility service was rebound mid-run; the card said "it's on your screen now"
        // while the app sat on display 55.
        assertEquals(TakeOverFrom.LostDisplay, WaitingForOwner.takeOverFrom(serviceDisplay = 0, runDisplay = 55))
    }
}
