package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * VD-1124 §2 / Mika `ShellService.kt:667`: an app the owner is using must not be launched onto another display.
 *
 * The device story is the opposite failure too: the agent launched Taobao, the platform put it in front of the
 * owner, and the agent's display sat empty (VIVO-FINDINGS-1123PM H17). Both are answered by the same question —
 * "is this package in front on the owner's screen right now" — so it is answered once, here, from the shell's own
 * task listing.
 */
class MainScreenUseTest {

    private fun root(id: Int, display: Int, pkg: String?) = TaskMove.RootTask(id, display, pkg)

    @Test
    fun nothingOfTheAppOnTheOwnersScreenMeansFree() {
        val roots = listOf(root(1, 0, "com.android.launcher"), root(2, 3, "com.tencent.mm"))
        assertEquals(MainScreenUse.Verdict.FREE, MainScreenUse.judge(roots, "com.taobao.taobao", mainDisplayId = 0))
    }

    @Test
    fun theAppInFrontOfTheOwnerIsInUse() {
        // Taobao on display 0, on top: launching it elsewhere would move the screen they are reading.
        val roots = listOf(root(1, 0, "com.android.launcher"), root(2, 0, "com.taobao.taobao"))
        assertEquals(MainScreenUse.Verdict.IN_USE, MainScreenUse.judge(roots, "com.taobao.taobao", mainDisplayId = 0))
    }

    @Test
    fun theAppBehindAnotherAppOnTheOwnersScreenIsFree() {
        // Their task exists but the owner is looking at something else: pulling it onto the agent's display cannot
        // take anything away from them.
        val roots = listOf(root(1, 0, "com.taobao.taobao"), root(2, 0, "com.android.settings"))
        assertEquals(MainScreenUse.Verdict.FREE, MainScreenUse.judge(roots, "com.taobao.taobao", mainDisplayId = 0))
    }

    @Test
    fun theAppAlreadyOnTheAgentsDisplayIsFree() {
        // The reuse path: its task is ours, so a normal launch on the agent's display continues it.
        val roots = listOf(root(1, 0, "com.taobao.taobao"), root(2, 7, "com.taobao.taobao"))
        assertEquals(
            MainScreenUse.Verdict.FREE,
            MainScreenUse.judge(roots, "com.taobao.taobao", mainDisplayId = 0, agentDisplayId = 7),
        )
    }

    @Test
    fun aBlankPackageIsNeverInUse() {
        assertEquals(MainScreenUse.Verdict.FREE, MainScreenUse.judge(emptyList(), "", mainDisplayId = 0))
    }

    @Test
    fun aListingWithoutAnyRootTaskOnTheOwnersScreenIsFree() {
        // The shell could read the display and it has no tasks: not a guess, an observation.
        val roots = listOf(root(2, 3, "com.tencent.mm"))
        assertEquals(MainScreenUse.Verdict.FREE, MainScreenUse.judge(roots, "com.tencent.mm", mainDisplayId = 0))
    }
}
