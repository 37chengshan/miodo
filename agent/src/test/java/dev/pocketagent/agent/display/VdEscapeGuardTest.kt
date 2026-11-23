package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.TaskMove
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pulling a task that jumped to the owner's screen back onto the run's display — PhoneGo 6be6d1f (MIT), adapted.
 *
 * The rules under test are the ones a wrong implementation breaks loudly:
 *  - only this run's package is ever moved;
 *  - a task still on the run's display is not "escaped" just because the same app has a page elsewhere;
 *  - a hand-over is never moved;
 *  - the cap counts attempts, not failures: a pull that worked and was undone costs one too.
 */
class VdEscapeGuardTest {

    private val pkg = "com.example.shop"
    private val display = 3

    private fun roots(vararg tasks: TaskMove.RootTask) = tasks.toList()

    private fun root(id: Int, displayId: Int, pkg: String?) = TaskMove.RootTask(id, displayId, pkg)

    private fun guard(
        handover: Boolean = false,
        move: (Int, Int) -> TaskMove.MoveOutcome? = { id, to ->
            TaskMove.MoveOutcome(id, to, refused = false, verified = true, error = null)
        },
        list: () -> List<TaskMove.RootTask>? = { roots(root(77, 0, pkg)) },
        log: (String) -> Unit = {},
        maxAttempts: Int = VdEscapeGuard.MAX_ATTEMPTS,
    ) = VdEscapeGuard(
        pkg = pkg,
        ownDisplay = display,
        listTasks = list,
        moveTask = move,
        handedOver = { handover },
        maxAttempts = maxAttempts,
        log = log,
    )

    @Test
    fun `a task that jumped to the owner's screen is pulled back and verified`() {
        val moves = mutableListOf<Pair<Int, Int>>()
        val lines = mutableListOf<String>()
        val g = guard(log = { lines += it }, move = { id, to -> moves += id to to; TaskMove.MoveOutcome(id, to, false, true, null) })

        assertTrue("the verified pull is reported as done", g.check())
        assertEquals(listOf(77 to display), moves)
        assertEquals(1, g.attempts)
        assertEquals(
            listOf("vd-escape pkg=$pkg attempt=1 outcome=pulled task=77"),
            lines,
        )
    }

    @Test
    fun `another app on the owner's screen is never touched`() {
        val moves = mutableListOf<Int>()
        val g = guard(
            list = {
                roots(
                    root(51, 0, "com.android.settings"), // the owner's own app
                    root(63, display, pkg), // this run's page, still where it belongs
                )
            },
            move = { id, _ -> moves += id; null },
        )
        assertFalse(g.check())
        assertEquals(emptyList<Int>(), moves)
    }

    @Test
    fun `a page still on the run's display is not pulled`() {
        // The same app may have a background task on display 0 while the run is reading its own task. Only "left
        // the display entirely" is an escape.
        val g = guard(
            list = { roots(root(77, 0, pkg), root(88, display, pkg)) },
            move = { _, _ -> error("must not be called") },
        )
        assertFalse(g.check())
        assertEquals(0, g.attempts)
    }

    @Test
    fun `a hand-over is never pulled`() {
        // The owner has that task on their own screen on purpose; moving it would take the screen from them.
        val g = guard(handover = true, move = { _, _ -> error("must not be called") })
        assertFalse(g.check())
        assertEquals(0, g.attempts)
    }

    @Test
    fun `a run on the owner's own screen has nothing to pull`() {
        val g = VdEscapeGuard(
            pkg = pkg,
            ownDisplay = 0,
            listTasks = { roots(root(77, 0, pkg)) },
            moveTask = { _, _ -> error("must not be called") },
        )
        assertFalse(g.check())
    }

    @Test
    fun `a listing that cannot be read does nothing`() {
        val g = guard(list = { null }, move = { _, _ -> error("must not be called") })
        assertFalse(g.check())
        assertEquals(0, g.attempts)
    }

    @Test
    fun `the cap counts attempts even when every pull worked`() {
        // PhoneGo measured a page pulled six times: a successful pull that the app immediately undid was resetting
        // the counter. Two *attempts*, whatever their outcome.
        var moves = 0
        val lines = mutableListOf<String>()
        val g = guard(log = { lines += it }, move = { id, to -> moves++; TaskMove.MoveOutcome(id, to, false, true, null) })

        assertTrue(g.check())
        assertTrue("the app jumped back; the second pull is still allowed", g.check())
        assertFalse("the third is refused", g.check())
        assertEquals(2, moves)
        assertEquals(2, g.attempts)
        assertTrue("the cap is said once: ${lines}", lines.last().endsWith("outcome=capped task=77"))
        // Every attempt was logged, one line each.
        assertEquals(3, lines.size)
        assertTrue(lines[1].contains("attempt=2"))
    }

    @Test
    fun `a failed pull also counts as an attempt and is reported`() {
        val lines = mutableListOf<String>()
        val g = guard(
            log = { lines += it },
            move = { id, to -> TaskMove.MoveOutcome(id, to, refused = true, verified = false, error = "Error: no permission") },
        )
        assertFalse(g.check())
        assertEquals(1, g.attempts)
        assertEquals("vd-escape pkg=$pkg attempt=1 outcome=refused task=77", lines.single())
    }

    @Test
    fun `a move that did not land is not success`() {
        // `am` accepted the command and the fresh listing still shows the task where it was: the run must not
        // believe it is reading its own screen.
        val g = guard(
            move = { id, to -> TaskMove.MoveOutcome(id, to, refused = false, verified = false, error = "not_on_destination") },
        )
        assertFalse(g.check())
        assertEquals(1, g.attempts)
    }

    @Test
    fun `no lease shell is reported without pretending the task moved`() {
        val lines = mutableListOf<String>()
        val g = guard(log = { lines += it }, move = { _, _ -> null })
        assertFalse(g.check())
        assertEquals("vd-escape pkg=$pkg attempt=1 outcome=no_lease_shell task=77", lines.single())
    }
}
