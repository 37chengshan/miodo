package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * VD-MC-WIRE §2: the loop may open any app the owner has, so the gate is facts about the phone, not a list.
 *
 * The blocklist case is the one that matters most: a plan that names a bank must open nothing at all — the
 * refusal happens before any launch, so there is no screen to observe and no chance to act inside it.
 */
class LaunchTargetTest {

    private val settings = "com.android.settings"
    private val launcher = "com.android.settings.Settings"

    @Test
    fun anInstalledAppWithALauncherIsOpenable() {
        assertNull(LaunchTarget.check(settings, installed = true, launcherActivity = launcher))
        assertEquals(
            LaunchTarget.Resolved(settings, launcher, "Settings"),
            LaunchTarget.resolve(settings, installed = true, launcherActivity = launcher, label = "Settings"),
        )
    }

    @Test
    fun aBlockedAppIsRefusedEvenWhenItIsInstalledAndLaunchable() {
        // A bank is installed and has a launcher; it must still never be opened.
        assertEquals(
            LaunchTarget.Refusal.BLOCKED,
            LaunchTarget.check("com.icbc", installed = true, launcherActivity = "com.icbc.Launcher"),
        )
        assertNull(LaunchTarget.resolve("com.icbc", installed = true, launcherActivity = "com.icbc.Launcher", label = "ICBC"))
    }

    @Test
    fun theBlocklistIsCheckedBeforeAnythingElse() {
        // A blocked package that is *not* installed must still report BLOCKED, not NOT_INSTALLED: the reason the
        // owner reads should be about policy, not about this phone's contents.
        assertEquals(
            LaunchTarget.Refusal.BLOCKED,
            LaunchTarget.check("com.icbc", installed = false, launcherActivity = null),
        )
    }

    @Test
    fun anAppThatIsNotInstalledIsRefused() {
        assertEquals(
            LaunchTarget.Refusal.NOT_INSTALLED,
            LaunchTarget.check("com.example.absent", installed = false, launcherActivity = null),
        )
    }

    @Test
    fun anInstalledAppWithoutALauncherIsRefused() {
        assertEquals(
            LaunchTarget.Refusal.NO_LAUNCHER,
            LaunchTarget.check(settings, installed = true, launcherActivity = null),
        )
        assertEquals(
            LaunchTarget.Refusal.NO_LAUNCHER,
            LaunchTarget.check(settings, installed = true, launcherActivity = "  "),
        )
    }

    @Test
    fun aBlankPackageIsRefused() {
        assertEquals(LaunchTarget.Refusal.NOT_INSTALLED, LaunchTarget.check("", installed = true, launcherActivity = launcher))
    }

    @Test
    fun theComponentIsPackageSlashActivity() {
        val resolved = LaunchTarget.resolve(settings, installed = true, launcherActivity = launcher, label = null)!!
        assertEquals("com.android.settings/com.android.settings.Settings", LaunchTarget.component(resolved))
    }
}
