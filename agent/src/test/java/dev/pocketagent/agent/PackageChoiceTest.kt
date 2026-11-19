package dev.pocketagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MB-S4: the engine no longer refuses every package but M0 Inbox.
 *
 * The old rule existed because a plan could only ever be the one scripted inbox task. S4's loop reads any
 * app's screen and acts there, so the refusal would now be the bug: "打开设置看看连的是哪个 Wi-Fi" would be
 * answered with "I can only do this in the test app".
 *
 * What replaces it is not "anything goes": the app blocklist and own-UI rules still refuse targets, and they
 * are checked elsewhere (AppBlocklist, DispatchGate).
 */
class PackageChoiceTest {

    @Test
    fun anyInstalledAppMayBePlanned() {
        // A plan naming a real app is what the loop needs; the engine can open it.
        assertTrue(AgentLogic.supportsPackage("com.android.settings"))
        assertTrue(AgentLogic.supportsPackage("com.tencent.mm"))
        // …including our own inbox, which is a normal app to the loop now.
        assertTrue(AgentLogic.supportsPackage("dev.pocketagent.m0target"))
    }

    @Test
    fun aPlanWithoutAPackageIsStillRefused() {
        // The one thing that is not a target: an empty package means the model produced nothing usable.
        assertFalse(AgentLogic.supportsPackage(""))
        assertFalse(AgentLogic.supportsPackage("   "))
    }

    @Test
    fun theBlocklistIsWhatStillStopsAnApp() {
        // The rule moved, it did not disappear: a bank is refused by the blocklist, not by "not M0 Inbox".
        assertTrue(dev.pocketagent.engine.AppBlocklist.blocked("com.icbc"))
        assertTrue(AgentLogic.supportsPackage("com.icbc"))
    }
}
