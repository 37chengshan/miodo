package dev.pocketagent.appui.mascot

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

/** tt 11-24: the mascot stopped moving for good, because a cancelled player never gave its decoder permit back. */
class IoToTheEndTest {
    @Test
    fun aCancelledPlayerStillGivesItsPlaceBack() = runBlocking {
        var closed = false
        var released = false
        val player = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally {
                ioToTheEnd { closed = true }
                released = true
            }
        }
        player.cancelAndJoin()
        assertTrue(closed)
        assertTrue("what comes after the close has to run", released)
    }
}
