package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MB-S4 review, follow-up: the belt check must survive `resolvePackage`.
 *
 * In the single-APK build the inbox lives in our own package, so after `resolvePackage` an inbox plan
 * carries `context.packageName`. A check written for the *planned* package therefore rejected the inbox
 * itself once it had been resolved — and the belt check runs exactly there, which meant M0 Inbox was never
 * brought to the front and the main path was dead.
 *
 * The predicate is resolution-aware instead: it answers the same for the planned package and for the
 * resolved one, so neither call site can be "the one that got it wrong".
 */
class ScriptedScenarioResolutionTest {

    private val ownPackage = "dev.pocketagent.appui.proto"

    @Test
    fun theInboxIsTheSameAnswerBeforeAndAfterResolution() {
        // Before: the plan names the standalone test app.
        assertTrue(AgentLogic.mayRunScriptedScenario("dev.pocketagent.m0target", ownPackage, bundledInbox = true))
        // After: it has been resolved to our own package, which is where the inbox really lives.
        assertTrue(AgentLogic.mayRunScriptedScenario(ownPackage, ownPackage, bundledInbox = true))
    }

    @Test
    fun anotherAppIsRefusedAtEitherStage() {
        assertFalse(AgentLogic.mayRunScriptedScenario("com.android.settings", ownPackage, bundledInbox = true))
        // Resolution leaves a foreign package alone, so it must still be refused.
        assertFalse(AgentLogic.mayRunScriptedScenario("com.android.settings", ownPackage, bundledInbox = true))
    }

    @Test
    fun withoutTheBundledInboxTheTestAppStaysItself() {
        // No inbox in this build: our package is just another app, and the standalone test app is the target.
        assertFalse(AgentLogic.mayRunScriptedScenario(ownPackage, ownPackage, bundledInbox = false))
        assertTrue(AgentLogic.mayRunScriptedScenario("dev.pocketagent.m0target", ownPackage, bundledInbox = false))
    }

    @Test
    fun theResolvedInboxStillHasALaunchTarget() {
        // This is the regression itself: after resolvePackage the inbox carries our package, and the launch
        // decision must still name it. Before the fix this returned null and nothing was ever opened.
        val component = AgentLogic.scriptedLaunchComponent(ownPackage, ownPackage, bundledInbox = true)
        assertTrue("the resolved inbox must be launchable", component != null)
        assertEquals("and in our own package", ownPackage, component!!.pkg)
        assertNull("its activity is resolved by the caller", component.activity)
    }

    @Test
    fun theStandaloneTestAppKeepsItsOwnMainActivity() {
        val component = AgentLogic.scriptedLaunchComponent("dev.pocketagent.m0target", ownPackage, bundledInbox = false)
        assertEquals("dev.pocketagent.m0target", component!!.pkg)
        assertEquals("dev.pocketagent.m0target.MainActivity", component.activity)
    }

    @Test
    fun aForeignAppHasNoLaunchTargetAtEitherStage() {
        assertNull(AgentLogic.scriptedLaunchComponent("com.android.settings", ownPackage, bundledInbox = true))
        // Our own package without the bundled inbox is just an app: nothing may be launched by the script.
        assertNull(AgentLogic.scriptedLaunchComponent(ownPackage, ownPackage, bundledInbox = false))
        assertNull(AgentLogic.scriptedLaunchComponent("", ownPackage, bundledInbox = true))
    }

    @Test
    fun theOldOneArgumentFormStillAnswersForAPlannedPackage() {
        // Callers that pass the plan as written keep working (tests, previews, the pre-resolution check).
        assertTrue(AgentLogic.mayRunScriptedScenario("dev.pocketagent.m0target"))
        assertFalse(AgentLogic.mayRunScriptedScenario("com.android.settings"))
        assertFalse(AgentLogic.mayRunScriptedScenario(""))
    }
}
