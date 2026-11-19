package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MB-S4 review, point 1: opening every package's plan was a safety regression, not a feature.
 *
 * Between opening `supportsPackage` and wiring the loop, a plan for **any** app took the old path: launch
 * that app to the foreground, then send the M0 Inbox `M1-send` scenario — i.e. run the inbox script inside
 * Settings. The loop is what makes another app safe to act on; until it is wired, a plan for anything but the
 * inbox must be refused *before* the target is launched and *before* the engine is asked to start.
 */
class ScriptedScenarioGateTest {

    @Test
    fun onlyTheInboxMayRunTheScriptedScenario() {
        assertTrue("the inbox is the one app the script was written for", AgentLogic.mayRunScriptedScenario("dev.pocketagent.m0target"))
        // Everything else must be refused until the general loop drives it.
        assertFalse(AgentLogic.mayRunScriptedScenario("com.android.settings"))
        assertFalse(AgentLogic.mayRunScriptedScenario("com.tencent.mm"))
        assertFalse(AgentLogic.mayRunScriptedScenario(""))
    }

    @Test
    fun theRefusalSaysWhyAndNamesTheApp() {
        // A silent no-op would look like a hung task; the owner is told what happened and which app it was.
        assertEquals(TextKey.LoopNotReady, AgentLogic.scriptedRefusal("com.android.settings"))
        assertEquals(TextKey.LoopNotReady, AgentLogic.scriptedRefusal("com.tencent.mm"))
    }

    @Test
    fun everyLanguageCanSayIt() {
        // The new reason is copy like any other: it must exist in both resource sets.
        val zh = java.io.File("src/main/res/values/strings.xml").readText()
        val en = java.io.File("src/main/res/values-en/strings.xml").readText()
        assertTrue(zh.contains("agent_loop_not_ready"))
        assertTrue(en.contains("agent_loop_not_ready"))
    }
}
