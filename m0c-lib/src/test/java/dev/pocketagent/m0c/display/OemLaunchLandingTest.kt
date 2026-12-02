package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OemLaunchLandingTest {
    private val own = "dev.pocketagent.appui.proto"
    private val target = "com.jingdong.app.mall"
    private val prompt = "com.vivo.appfilter"
    private val escaped = TaskMove.RootTask(81, 0, target)

    @Test
    fun newlyEscapedTaskCanBeMovedAfterVivoJumpPrompt() {
        val landing = OemLaunchLanding(own, target, own, emptyList())
        assertTrue(landing.observe(prompt))
        assertFalse(landing.observe(prompt))
        landing.observe(target)
        assertEquals(escaped, landing.escapedTask(target, listOf(escaped)))
    }

    @Test
    fun ownerSwitchToLauncherDuringPromptPreventsPullBack() {
        val landing = OemLaunchLanding(own, target, own, emptyList())
        landing.observe(prompt)
        landing.observe("com.bbk.launcher2")
        landing.observe(target)
        assertNull(landing.escapedTask(target, listOf(escaped)))
    }

    @Test
    fun shortSystemUiTransitionCanLandButLongOneCannot() {
        var now = 0L
        fun landing(): OemLaunchLanding {
            val result = OemLaunchLanding(own, target, own, emptyList(), now = { now })
            result.observe(prompt)
            result.observe("com.android.systemui")
            return result
        }
        val brief = landing()
        now += 80
        brief.observe(target)
        assertEquals(escaped, brief.escapedTask(target, listOf(escaped)))

        val long = landing()
        now += 400
        long.observe(target)
        assertNull(long.escapedTask(target, listOf(escaped)))
    }

    @Test
    fun taskThatDisappearsOrLosesForegroundBeforeMoveDoesNotQualify() {
        val landing = OemLaunchLanding(own, target, own, emptyList())
        landing.observe(prompt)
        landing.observe(target)
        assertEquals(escaped, landing.escapedTask(target, listOf(escaped)))
        assertNull(landing.escapedTask(target, emptyList()))
        assertNull(landing.escapedTask("com.bbk.launcher2", listOf(escaped)))
    }

    @Test
    fun existingMainTaskAndUnverifiedLandingCannotBeMoved() {
        val existing = OemLaunchLanding(own, target, own, listOf(escaped))
        existing.observe(prompt)
        existing.observe(target)
        assertNull(existing.escapedTask(target, listOf(escaped)))

        val noPrompt = OemLaunchLanding(own, target, own, emptyList())
        noPrompt.observe(target)
        assertNull(noPrompt.escapedTask(target, listOf(escaped)))
        assertEquals(OemLaunchLanding.MainLanding.Unverified, noPrompt.mainLanding(target, listOf(escaped)))
        assertEquals(OemLaunchLanding.MainLanding.Unverified, existing.mainLanding(target, listOf(escaped)))
        assertEquals(OemLaunchLanding.MainLanding.ForegroundChanged, noPrompt.mainLanding(own, listOf(escaped)))

        val unknownRoots = OemLaunchLanding(own, target, own, null)
        unknownRoots.observe(prompt)
        unknownRoots.observe(target)
        assertNull(unknownRoots.escapedTask(target, listOf(escaped)))
        assertEquals(OemLaunchLanding.MainLanding.Unverified, unknownRoots.mainLanding(target, null))
    }

    @Test
    fun briefPermissionControllerTransitionCanLandWhileLauncherStillRefuses() {
        for (transientPkg in listOf("com.vivo.permissionmanager", "com.android.permissioncontroller")) {
            var now = 0L
            val brief = OemLaunchLanding(own, target, own, emptyList(), now = { now })
            brief.observe(prompt)
            brief.observe(transientPkg)
            now += 90
            brief.observe(target)
            assertEquals(escaped, brief.escapedTask(target, listOf(escaped)))

            now = 0L
            val long = OemLaunchLanding(own, target, own, emptyList(), now = { now })
            long.observe(prompt)
            long.observe(transientPkg)
            now += 350
            long.observe(target)
            assertNull(long.escapedTask(target, listOf(escaped)))
        }

        var now = 0L
        val viaLauncher = OemLaunchLanding(own, target, own, emptyList(), now = { now })
        viaLauncher.observe(prompt)
        viaLauncher.observe("com.android.systemui")
        now += 50
        viaLauncher.observe("com.bbk.launcher2")
        now += 50
        viaLauncher.observe(target)
        assertNull(viaLauncher.escapedTask(target, listOf(escaped)))
    }
}
