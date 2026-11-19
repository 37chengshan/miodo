package dev.pocketagent.agent

import dev.pocketagent.engine.AppBlocklist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MC-WIRE: the gate that used to be "only the inbox" is now "any app the owner actually has".
 *
 * The old gate existed because the only actor the engine had was the inbox script: running it against another
 * app would have driven Settings with the inbox's steps. The general loop is that missing actor, so the question
 * moved from *which package* to *what is true about this phone* — installed, launchable, and not on the blocklist.
 *
 * The blocklist is now the only policy, and it is checked before anything is opened.
 */
class ScriptedScenarioGateTest {

    @Test
    fun anyLaunchableAppTheOwnerHasMayBeDriven() {
        // Settings is a normal app: installed, with a launcher, not blocked.
        assertNull(LaunchTarget.check("com.android.settings", installed = true, launcherActivity = "com.android.settings.Settings"))
        assertNull(LaunchTarget.check("com.tencent.mm", installed = true, launcherActivity = "com.tencent.mm.ui.LauncherUI"))
    }

    @Test
    fun anAppThatIsNotOnThisPhoneIsRefused() {
        assertEquals(
            LaunchTarget.Refusal.NOT_INSTALLED,
            LaunchTarget.check("com.example.nothere", installed = false, launcherActivity = null),
        )
    }

    @Test
    fun aBlockedAppIsRefusedBeforeItIsEvenLookedUp() {
        // A bank is refused on policy, not on whether it happens to be installed.
        assertEquals(
            LaunchTarget.Refusal.BLOCKED,
            LaunchTarget.check("com.icbc", installed = true, launcherActivity = "com.icbc.Launcher"),
        )
        assertTrue(AppBlocklist.blocked("com.icbc"))
        assertFalse(AppBlocklist.blocked("com.android.settings"))
    }

    @Test
    fun theRefusalHasWordsInBothLanguages() {
        // A silent no-op would look like a hung task: every refusal has a sentence in each shipped language.
        val zh = java.io.File("src/main/res/values/strings.xml").readText()
        val en = java.io.File("src/main/res/values-en/strings.xml").readText()
        listOf("agent_refusal_not_installed", "agent_refusal_no_launcher", "agent_refusal_blocked").forEach {
            assertTrue("$it must have Chinese text", zh.contains(it))
            assertTrue("$it must have English text", en.contains(it))
        }
    }
}
