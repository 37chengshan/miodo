package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * VD-1124 §2 / Mika `ShellService.kt:667`: an app the owner is looking at must not be pulled out from under them.
 *
 * The rule is answered from the field that means it — the focused window of the owner's display — rather than from
 * the order of a task list. AOSP has printed both orders at different times; a test that pins an order would be
 * pinning a guess. The dumps below are the shape `dumpsys activity activities` prints.
 */
class MainScreenUseTest {

    /** Two display sections, the shape LaunchVerify.frontOnDisplay reads. */
    private fun dump(vararg sections: Pair<Int, String?>): String = buildString {
        sections.forEach { (id, focus) ->
            // One header per display, the shape `dumpsys activity activities` prints and LaunchVerifyTest pins.
            appendLine("Display #$id (activities from top to bottom):")
            // Verbatim shapes from a device dump, because the parser's rule is about where the component sits:
            // `Window{abc u0 pkg/pkg.Activity}` and `ActivityRecord{abc u0 pkg/.Activity t12}`.
            if (focus != null) {
                appendLine("    mCurrentFocus=Window{2f5a1d3 u0 " + focus + "/" + focus + ".MainActivity}")
                appendLine("    mFocusedApp=ActivityRecord{9a1c u0 " + focus + "/.MainActivity t12}")
            } else {
                appendLine("    mCurrentFocus=null")
                appendLine("    mFocusedApp=null")
            }
        }
    }

    @Test
    fun theOwnerLookingAtTheAppIsInUse() {
        val d = dump(0 to "com.taobao.taobao", 5 to "com.android.launcher")
        assertEquals(MainScreenUse.Verdict.IN_USE, MainScreenUse.judge(d, "com.taobao.taobao", mainDisplayId = 0))
    }

    @Test
    fun anotherAppInFrontOnTheOwnersScreenIsFree() {
        val d = dump(0 to "com.android.settings", 5 to "com.taobao.taobao")
        assertEquals(
            "the agent's own display having the app is not the owner using it",
            MainScreenUse.Verdict.FREE,
            MainScreenUse.judge(d, "com.taobao.taobao", mainDisplayId = 0),
        )
    }

    @Test
    fun theAppOnlyOnTheAgentsDisplayIsFree() {
        val d = dump(0 to "com.android.launcher", 5 to "com.taobao.taobao")
        assertEquals(MainScreenUse.Verdict.FREE, MainScreenUse.judge(d, "com.taobao.taobao", mainDisplayId = 0))
    }

    @Test
    fun nothingFocusedOnTheOwnersScreenIsFree() {
        val d = dump(0 to null, 5 to "com.taobao.taobao")
        assertEquals(MainScreenUse.Verdict.FREE, MainScreenUse.judge(d, "com.taobao.taobao", mainDisplayId = 0))
    }

    @Test
    fun anUnreadableDumpIsNotARefusal() {
        // "I could not look" must not become "you are using it": a dropped shell command would stop every launch.
        assertEquals(MainScreenUse.Verdict.FREE, MainScreenUse.judge("", "com.taobao.taobao", mainDisplayId = 0))
        assertEquals(MainScreenUse.Verdict.FREE, MainScreenUse.judge("no such service: activity", "x", 0))
    }

    @Test
    fun aBlankPackageIsNeverInUse() {
        val d = dump(0 to "com.android.settings")
        assertEquals(MainScreenUse.Verdict.FREE, MainScreenUse.judge(d, "", mainDisplayId = 0))
    }

    @Test
    fun theFrontOfTheOwnersDisplayIsReadFromItsOwnSection() {
        // The display scoping is the point: another display's focus must never answer for the owner's.
        val d = dump(0 to "com.android.settings", 5 to "com.tencent.mm")
        assertEquals("com.android.settings", MainScreenUse.frontOnMain(d, 0))
        assertNull("a display the dump does not describe cannot be guessed", MainScreenUse.frontOnMain(d, 9))
    }
}
