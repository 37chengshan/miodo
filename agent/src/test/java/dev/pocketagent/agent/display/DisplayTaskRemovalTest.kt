package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.DebugConnectionId
import dev.pocketagent.m0c.display.DisplayCreation
import dev.pocketagent.m0c.display.DisplayLaunch
import dev.pocketagent.m0c.display.DisplayMode
import dev.pocketagent.m0c.display.DisplaySpec
import dev.pocketagent.m0c.display.DisplayTaskMove
import dev.pocketagent.m0c.display.DisplayTaskRemoval
import dev.pocketagent.m0c.display.LaunchComponent
import dev.pocketagent.m0c.display.ShellSession
import dev.pocketagent.m0c.display.ShellTransport
import dev.pocketagent.m0c.display.TaskDisplay
import dev.pocketagent.m0c.display.TaskDisplayStart
import dev.pocketagent.m0c.display.TaskMoveDirection
import dev.pocketagent.m0c.display.VirtualDisplayDevice
import dev.pocketagent.m0c.display.VirtualDisplayLease
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The finding this closes: releasing a virtual display migrates its tasks to display 0, so a task that
 * has just finished puts its app in front of the owner.
 *
 * Two independent defences, so each is tested alone:
 *  - the helper asks the platform to destroy the content (`DESTROY_CONTENT_ON_REMOVAL`) — the only one
 *    that survives an app being killed, since nothing of ours is left to run a command;
 *  - the release removes the display's tasks first, through the shell, while the display still exists.
 *
 * The parsing is where a wrong answer is worst: an off-by-one on the display id would remove the
 * owner's own task, and a silent parse failure would look like "the platform did it".
 */
class DisplayTaskRemovalTest {

    /** Real `cmd activity stack list` shape, trimmed. */
    private val listing = """
        RootTask id=51 bounds=[0,0][1080,2400] displayId=0 userId=0
         configuration={1.0 ...}
          taskId=51: com.android.settings/com.android.settings.Settings bounds=[0,0][1080,2400] userId=0 visible=true
        RootTask id=63 bounds=[0,0][1080,2400] displayId=2 userId=0
          taskId=63: com.android.settings/com.android.settings.Settings bounds=[0,0][1080,2400] userId=0 visible=true
        RootTask id=64 bounds=[0,0][1080,2400] displayId=2 userId=0
          taskId=64: com.android.chrome/com.google.android.apps.chrome.Main bounds=[0,0][1080,2400] userId=0
        RootTask id=1 bounds=[0,0][1080,2400] displayId=0 userId=0
    """.trimIndent()

    @Test
    fun onlyRootTasksOnThatDisplayAreChosen() {
        assertEquals(listOf(63, 64), DisplayTaskRemoval.rootTasksOn(2, listing))
        assertEquals(listOf(51, 1), DisplayTaskRemoval.rootTasksOn(0, listing))
        assertTrue("a display with nothing on it removes nothing", DisplayTaskRemoval.rootTasksOn(9, listing).isEmpty())
    }

    @Test
    fun theDisplayScreensOwnTaskIsNeverTouched() {
        // Reading a listing is pure and works for any display (the tests need display 0 to check the
        // parser), but *removing* is refused for the owner's screen: a cleanup bug must never be able
        // to remove what the person is looking at.
        assertTrue("the parser can still read display 0", DisplayTaskRemoval.rootTasksOn(0, listing).isNotEmpty())
        var ran = false
        val result = DisplayTaskRemoval.removeAllOn(0) { ran = true; listing }
        assertEquals("refused_main_display", result.error)
        assertTrue(result.removed.isEmpty())
        assertFalse("and nothing was executed at all", ran)
        assertTrue(DisplayTaskRemoval.rootTasksOn(-1, listing).isEmpty())
    }

    @Test
    fun aRemovalRunsTheListThenOneRemovePerTask() {
        val ran = mutableListOf<String>()
        val result = DisplayTaskRemoval.removeAllOn(2) { command ->
            ran += command
            if (command == DisplayTaskRemoval.listCommand()) listing else ""
        }
        assertEquals(listOf(63, 64), result.removed)
        assertTrue(result.ok)
        assertEquals(
            listOf(
                DisplayTaskRemoval.listCommand(),
                DisplayTaskRemoval.removeCommand(63),
                DisplayTaskRemoval.removeCommand(64),
            ),
            ran,
        )
    }

    @Test
    fun aTaskThatVanishedBetweenTheListAndTheRemoveIsNotCounted() {
        // `cmd activity stack remove` reports "Error: ..." on a task that is already gone and still
        // exits 0, so the text is the only signal.
        val result = DisplayTaskRemoval.removeAllOn(2) { command ->
            when {
                command == DisplayTaskRemoval.listCommand() -> listing
                command.contains("63") -> "Error: Task not found"
                else -> ""
            }
        }
        assertEquals(listOf(64), result.removed)
    }

    @Test
    fun aListingThatCannotBeReadIsReportedInsteadOfGuessed() {
        val result = DisplayTaskRemoval.removeAllOn(2) { throw IllegalStateException("shell closed") }
        assertEquals("list_failed", result.error)
        assertFalse(result.ok)
        assertTrue(result.removed.isEmpty())
    }

    @Test
    fun aChildTaskLineIsNotReadAsASeparateRootTask() {
        // A child `taskId=` line carries the *same* id as its root task, so including it looks harmless
        // — until a build reports a child id that differs from its parent's (split tasks do). Then the
        // cleanup removes a task it never listed from the root, or removes the same one twice.
        val withChildIds = """
            RootTask id=63 bounds=[0,0] displayId=2 userId=0
              taskId=63: com.android.settings/com.android.settings.Settings bounds=[0,0] displayId=2
            RootTask id=64 bounds=[0,0] displayId=2 userId=0
              taskId=77: com.android.chrome/com.google.android.apps.chrome.Main bounds=[0,0] displayId=2
        """.trimIndent()
        assertEquals("only root ids, and each once", listOf(63, 64), DisplayTaskRemoval.rootTasksOn(2, withChildIds))
        // The set hides a duplicate id, so the evidence has to be the *commands*: reading a child line
        // as a root task produces a third removal (the child's own id 77).
        val commands = mutableListOf<String>()
        DisplayTaskRemoval.removeAllOn(2) { command ->
            commands += command
            if (command == DisplayTaskRemoval.listCommand()) withChildIds else ""
        }
        assertEquals(
            "one list and one remove per root task, and nothing for the child line",
            listOf(
                DisplayTaskRemoval.listCommand(),
                DisplayTaskRemoval.removeCommand(63),
                DisplayTaskRemoval.removeCommand(64),
            ),
            commands,
        )
    }

    @Test
    fun aLineThatIsNotARootTaskNeverBecomesOne() {
        // Two guards in the parser (the RootTask prefix and the numeric id) are redundant on purpose:
        // this pins the *behaviour* both exist for, so removing either one still cannot let a child
        // `taskId=` line, a header or a garbled row turn into a remove command.
        val odd = "taskId=77 displayId=2\nRootTask id=xx displayId=2\n  taskId=78: x bounds displayId=2"
        assertEquals(emptyList<Int>(), DisplayTaskRemoval.rootTasksOn(2, odd))
        val commands = mutableListOf<String>()
        DisplayTaskRemoval.removeAllOn(2) { command ->
            commands += command
            if (command == DisplayTaskRemoval.listCommand()) odd else ""
        }
        assertEquals("nothing was executed beyond the listing", listOf(DisplayTaskRemoval.listCommand()), commands)
    }

    @Test
    fun aTaskWithAnUnreadableLineIsSkipped() {
        val damaged = """
            RootTask id=xx bounds=[0,0] displayId=2 userId=0
            RootTask id=70 bounds=[0,0] userId=0
            RootTask id=71 bounds=[0,0] displayId=2 userId=0
        """.trimIndent()
        assertEquals(listOf(71), DisplayTaskRemoval.rootTasksOn(2, damaged))
    }

    @Test
    fun theLogLineSaysWhatHappened() {
        assertEquals("display=2 removed=2 tasks=[63, 64]", DisplayTaskRemoval.Result(2, listOf(63, 64), null).toString())
        assertEquals("display=2 removed=0 error=list_failed", DisplayTaskRemoval.Result(2, emptyList(), "list_failed").toString())
        assertEquals("display=9 removed=0", DisplayTaskRemoval.Result(9, emptyList(), null).toString())
    }

    // ---------------------------------------------------------------- ordering in the release

    private val spec = DisplaySpec(1080, 2400, 420)

    private class Device : VirtualDisplayDevice {
        var closed = 0
        override suspend fun create(connection: DebugConnectionId, spec: DisplaySpec): DisplayCreation =
            DisplayCreation.Created(VirtualDisplayLease(7, "lease-7", connection))
        override suspend fun launch(lease: VirtualDisplayLease, component: LaunchComponent): DisplayLaunch =
            DisplayLaunch.Visible(null)
        override suspend fun moveTask(
            lease: VirtualDisplayLease,
            task: dev.pocketagent.m0c.display.DisplayAppTask,
            direction: TaskMoveDirection,
        ): DisplayTaskMove = DisplayTaskMove.Refused
        override suspend fun capturePreviewPng(lease: VirtualDisplayLease): ByteArray? = null
        override suspend fun close(lease: VirtualDisplayLease) {
            closed++
        }
    }

    private class Transport : ShellTransport {
        override fun exec(command: String, timeoutMs: Int): String = ""
        override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
        override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
        override fun open(command: String, timeoutMs: Int): ShellSession = error("not used")
    }

    @Test
    fun theTasksAreRemovedBeforeTheDisplayIsClosed() = runBlocking {
        val order = mutableListOf<String>()
        val display = TaskDisplay(
            mode = DisplayMode.Auto,
            armTransport = { true },
            currentTransport = { Transport() },
            newDevice = { Device() },
            register = { _, _, _ -> true },
            unregister = { _, _ -> order += "unregister" },
            spec = spec,
            removeTasks = { id, _ -> order += "remove:$id" },
            log = { order += it },
        )
        val started = display.start() as TaskDisplayStart.OnVirtual
        started.release()
        // The removal has to come first: once the display is unregistered/closed the platform has
        // already moved the tasks, and "remove" would aim at a display that no longer exists.
        assertEquals(listOf("remove:7", "unregister"), order.filter { !it.startsWith("task-display") })
        assertTrue("the release still happened", order.any { it.startsWith("task-display released") })
    }

    @Test
    fun aFailureInTheRemovalStillReleasesTheDisplay() = runBlocking {
        val device = Device()
        val display = TaskDisplay(
            mode = DisplayMode.Auto,
            armTransport = { true },
            currentTransport = { Transport() },
            newDevice = { device },
            register = { _, _, _ -> true },
            unregister = { _, _ -> },
            spec = spec,
            removeTasks = { _, _ -> throw IllegalStateException("shell closed") },
        )
        (display.start() as TaskDisplayStart.OnVirtual).release()
        assertEquals("a display that cannot be cleaned is still given back", 1, device.closed)
    }

    @Test
    fun theRemovalRunsOnceHoweverManyPathsEndTheTask() = runBlocking {
        var removals = 0
        val display = TaskDisplay(
            mode = DisplayMode.Auto,
            armTransport = { true },
            currentTransport = { Transport() },
            newDevice = { Device() },
            register = { _, _, _ -> true },
            unregister = { _, _ -> },
            spec = spec,
            removeTasks = { _, _ -> removals++ },
        )
        val started = display.start() as TaskDisplayStart.OnVirtual
        started.release()
        started.release()
        assertEquals("stop racing a clean finish must not run it twice", 1, removals)
    }

    @Test
    fun aTaskWithNoDisplayNeverRemovesAnything() = runBlocking {
        var removals = 0
        val display = TaskDisplay(
            mode = DisplayMode.Foreground,
            armTransport = { true },
            currentTransport = { Transport() },
            newDevice = { Device() },
            register = { _, _, _ -> true },
            unregister = { _, _ -> },
            spec = spec,
            removeTasks = { _, _ -> removals++ },
        )
        assertTrue(display.start() is TaskDisplayStart.OnMain)
        assertEquals(0, removals)
        assertNull(null)
    }
}
