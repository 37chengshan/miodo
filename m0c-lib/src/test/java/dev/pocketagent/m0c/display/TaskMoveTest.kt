package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `am display move-stack` and its listing.
 *
 * The parsing is where a wrong answer is worst: a task id read wrong moves somebody else's app, and a move
 * reported as done when it was refused leaves the run believing its task is where it can see it. PhoneGo's
 * `pull_back` (MIT) is the source of the commands and of the "prove it with a fresh listing" idea; the retry and
 * the 1.2 s sleep were dropped deliberately (see TaskMove's header).
 */
class TaskMoveTest {

    /** Real `cmd activity stack list` shape, as DisplayTaskRemovalTest already records it. */
    private val listing = """
        RootTask id=51 bounds=[0,0][1080,2400] displayId=0 userId=0
         configuration={1.0 ...}
          taskId=51: com.android.settings/com.android.settings.Settings bounds=[0,0][1080,2400] userId=0 visible=true
        RootTask id=63 bounds=[0,0][1080,2400] displayId=2 userId=0
          taskId=63: com.example.shop/com.example.shop.Main bounds=[0,0][1080,2400] userId=0 visible=true
        RootTask id=77 bounds=[0,0][1080,2400] displayId=0 userId=0
          taskId=77: com.example.shop/com.example.shop.Main bounds=[0,0][1080,2400] userId=0 visible=true
        RootTask id=1 bounds=[0,0][1080,2400] displayId=0 userId=0
    """.trimIndent()

    @Test
    fun rootTasksCarryTheirDisplayAndPackage() {
        val tasks = TaskMove.rootTasks(listing)
        assertEquals(listOf(51, 63, 77, 1), tasks.map { it.id })
        assertEquals(2, tasks.first { it.id == 63 }.displayId)
        assertEquals("com.example.shop", tasks.first { it.id == 63 }.pkg)
        assertEquals("com.android.settings", tasks.first { it.id == 51 }.pkg)
        assertNull("a root with no child row has no package", tasks.first { it.id == 1 }.pkg)
    }

    @Test
    fun aChildRowOfAnotherTaskDoesNotBecomeTheRootsPackage() {
        // Garbled output must not attribute somebody else's package to this root: that is how a move would take
        // the wrong app to the owner's screen.
        val odd = """
            RootTask id=9 bounds=[0,0][100,100] displayId=3 userId=0
              taskId=10: com.other/com.other.Main bounds=[0,0][100,100]
        """.trimIndent()
        assertNull(TaskMove.rootTasks(odd).single().pkg)
    }

    @Test
    fun theTaskOnADisplayIsTheTopmostMatch() {
        assertEquals(63, TaskMove.taskFor(2, "com.example.shop", listing)?.id)
        assertEquals(77, TaskMove.taskFor(0, "com.example.shop", listing)?.id)
        assertNull(TaskMove.taskFor(9, "com.example.shop", listing))
        assertEquals(listOf(51, 77, 1), TaskMove.tasksOn(0, listing).map { it.id })
    }

    @Test
    fun theMoveCommandRefusesANegativeId() {
        assertNull(TaskMove.moveCommand(-1, 0))
        assertNull(TaskMove.moveCommand(63, -1))
        assertEquals("am display move-stack 63 0", TaskMove.moveCommand(63, 0))
        assertEquals("am display move-stack 63 5", TaskMove.moveCommand(63, 5))
    }

    @Test
    fun aRefusalIsReadFromTheTextNotTheExitCode() {
        // `am` exits 0 on these, and the task has not moved.
        assertTrue(TaskMove.refused("Error: No display with id 5"))
        assertTrue(TaskMove.refused("Exception occurred while executing 'move-stack'"))
        assertTrue(TaskMove.refused("Unknown command: display"))
        assertFalse(TaskMove.refused(""))
        assertFalse(TaskMove.refused("Moving task 63 to display 0"))
    }

    @Test
    fun aMoveIsVerifiedFromAFreshListing() {
        // The system answers nothing useful; only the listing after it says whether the task landed.
        val moved = listing.replace(
            "RootTask id=63 bounds=[0,0][1080,2400] displayId=2 userId=0",
            "RootTask id=63 bounds=[0,0][1080,2400] displayId=0 userId=0",
        )
        var calls = 0
        val outcome = TaskMove.move(63, 0) { command ->
            calls++
            if (command == TaskMove.listCommand()) moved else ""
        }
        assertTrue("the move and its verification are two commands", calls == 2)
        assertEquals(63, outcome.taskId)
        assertTrue(outcome.ok)
        assertEquals(null, outcome.error)
    }

    @Test
    fun anAcceptedCommandThatDidNotMoveTheTaskIsNotSuccess() {
        // `am` said nothing, the task is still on display 2: reporting success here would leave the run acting on a
        // screen the owner cannot see.
        val outcome = TaskMove.move(63, 0) { command ->
            if (command == TaskMove.listCommand()) listing else ""
        }
        assertFalse(outcome.ok)
        assertFalse(outcome.refused)
        assertEquals("not_on_destination", outcome.error)
    }

    @Test
    fun aRefusedMoveIsReportedAndNeverRetried() {
        var commands = mutableListOf<String>()
        val outcome = TaskMove.move(63, 0) { command ->
            commands += command
            "Error: no permission to move tasks"
        }
        assertFalse(outcome.ok)
        assertTrue(outcome.refused)
        // Exactly one attempt: a move whose outcome is unknown must not be sent twice.
        assertEquals(listOf(TaskMove.moveCommand(63, 0)), commands)
    }

    @Test
    fun aShellThatThrowsIsReportedAsRefused() {
        val outcome = TaskMove.move(63, 0) { error("no shell") }
        assertTrue(outcome.refused)
        assertEquals("IllegalStateException", outcome.error)
    }
}
