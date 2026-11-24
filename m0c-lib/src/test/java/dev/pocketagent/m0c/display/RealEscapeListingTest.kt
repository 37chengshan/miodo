package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A run's app on the wrong display, in the exact shape the platform printed it.
 *
 * `emulator-5554` (API 34), after `am display move-stack 147 12` put Settings on the agent's display and it was moved
 * back: the rows are copied from `cmd activity stack list`, with 147's display changed to 12 to record the escaped
 * state. This is the listing [dev.pocketagent.agent.display.EscapedApp] judges; the shapes it has to survive are the
 * home container (root 1, child 146) and the unattributable tasks (root 2, children `unknown`).
 */
class RealEscapeListingTest {

    private val escaped = """
            RootTask id=147 bounds=[0,0][1080,1920] displayId=12 userId=0
              taskId=147: com.android.settings/com.android.settings.Settings bounds=[0,0][1080,2400] userId=0 visible=true topActivity=ComponentInfo{com.android.settings/com.android.settings.Settings}
            RootTask id=1 bounds=[0,0][1080,2400] displayId=0 userId=0
              taskId=146: com.google.android.apps.nexuslauncher/com.google.android.apps.nexuslauncher.NexusLauncherActivity bounds=[0,0][1080,2400] userId=0 visible=false topActivity=ComponentInfo{com.google.android.apps.nexuslauncher/com.google.android.apps.nexuslauncher.NexusLauncherActivity}
            RootTask id=2 bounds=[0,0][1080,2400] displayId=0 userId=0
              taskId=3: unknown bounds=[0,0][1080,2400] userId=0 visible=false
              taskId=4: unknown bounds=[0,2400][1080,3600] userId=0 visible=false
    """.trimIndent()

    @Test
    fun theEscapedTaskIsFoundOnTheDisplayItLeftFor() {
        val settings = TaskMove.taskFor(12, "com.android.settings", escaped)
        assertEquals(147, settings?.id)
        assertEquals("and it is not claimed to be home any more", null, TaskMove.taskFor(0, "com.android.settings", escaped))
    }

    @Test
    fun theHomeContainerAndUnattributableTasksAreNotMistakenForTheRun() {
        val roots = TaskMove.rootTasks(escaped)
        assertEquals(listOf(147, 1, 2), roots.map { it.id })
        assertEquals(null, roots.single { it.id == 1 }.pkg)
        assertEquals(null, roots.single { it.id == 2 }.pkg)
    }

    @Test
    fun theMoveCommandTargetsTheTaskThatEscaped() {
        assertEquals("am display move-stack 147 12", TaskMove.moveCommand(147, 12))
    }
}
