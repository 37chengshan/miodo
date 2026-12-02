package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** V-04/H17: the Mika launch order and its one-line-per-attempt log. */
class LaunchWaysTest {

    private val lines = mutableListOf<String>()

    @Test
    fun mainDisplayRefusalSuppressesShellRelaunch() {
        val lines = mutableListOf<String>()
        val outcome = LaunchWays.run(
            displayId = 9,
            appOptions = { false },
            shellAmStart = { throw AssertionError("do not relaunch onto the owner's display") },
            mayTryShell = { false },
            log = { lines += it },
        )
        assertFalse(outcome.launched)
        assertEquals(listOf("way=app_options display=9 result=refused"), lines)
    }

    @Test
    fun theAppOptionsWayIsTriedFirstAndSuccessStopsThere() {
        var shells = 0
        val outcome = LaunchWays.run(
            displayId = 9,
            appOptions = { true },
            shellAmStart = { shells++; true },
            log = { lines += it },
        )
        assertTrue(outcome.launched)
        assertEquals(LaunchWays.Way.AppOptions, outcome.successfulWay)
        assertEquals("no shell launch after a success", 0, shells)
        assertEquals("one line for the one attempt", 1, lines.size)
        assertEquals("way=app_options display=9 result=ok", lines.single())
    }

    @Test
    fun aRefusedAppOptionsFallsBackToTheShellAndLogsBoth() {
        var first = true
        val outcome = LaunchWays.run(
            displayId = 9,
            appOptions = { first = false; false },
            shellAmStart = { true },
            log = { lines += it },
        )
        assertTrue(outcome.launched)
        assertEquals(LaunchWays.Way.ShellAmStart, outcome.successfulWay)
        assertEquals(
            listOf("way=app_options display=9 result=refused", "way=shell_am_start display=9 result=ok"),
            lines,
        )
    }

    @Test
    fun bothWaysRefusedIsABlockedLaunchNeverMain() {
        val outcome = LaunchWays.run(
            displayId = 4,
            appOptions = { false },
            shellAmStart = { false },
            log = { lines += it },
        )
        assertFalse("the run must not proceed on an unknown screen", outcome.launched)
        assertTrue(outcome.blockedBySystem)
        assertEquals(
            listOf("way=app_options display=4 result=refused", "way=shell_am_start display=4 result=refused"),
            lines,
        )
    }

    @Test
    fun aThrownWayIsAFailedAttemptNotACrash() {
        val outcome = LaunchWays.run(
            displayId = 4,
            appOptions = { error("SecurityException") },
            shellAmStart = { true },
            log = { lines += it },
        )
        assertTrue(outcome.launched)
        assertEquals(LaunchWays.Way.ShellAmStart, outcome.successfulWay)
        assertTrue("the thrown attempt is still logged", lines.first().contains("detail=IllegalStateException"))
        assertEquals("way=shell_am_start display=4 result=ok", lines.last())
    }
}
