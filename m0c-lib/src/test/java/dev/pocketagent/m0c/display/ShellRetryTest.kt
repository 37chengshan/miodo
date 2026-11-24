package dev.pocketagent.m0c.display

import java.io.IOException
import java.net.SocketException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ShellRetryTest {
    private var calls = 0
    private val slept = mutableListOf<Long>()

    private fun run(stillThere: Boolean = true, fails: Int, error: Exception = SocketException("Connection reset")) =
        ShellRetry.run({ stillThere }, { slept += it }) { if (calls++ < fails) throw error else "ok" }

    @Test fun aLaunchAdbdHungUpOnIsAskedAgain() {
        assertEquals("ok", run(fails = 2))
        assertEquals(3, calls)
        assertEquals(listOf(400L, 1_200L), slept)
    }

    @Test fun itGivesUpAfterThree() {
        assertThrows(IOException::class.java) { run(fails = 9) }
        assertEquals(3, calls)
    }

    @Test fun nothingIsLaunchedOnAScreenThatIsGone() {
        assertThrows(IOException::class.java) { run(stillThere = false, fails = 9) }
        assertEquals(1, calls)
    }

    @Test fun onlyAHangUpIsAskedAgain() {
        assertThrows(SecurityException::class.java) { run(fails = 9, error = SecurityException("not our adbd")) }
        assertEquals(1, calls)
    }
}
