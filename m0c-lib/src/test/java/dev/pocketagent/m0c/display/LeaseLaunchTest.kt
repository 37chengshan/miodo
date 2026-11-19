package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The refusals a virtual-display launch must make.
 *
 * Each case here is one that used to be silent: the launch either did not happen at all, or happened
 * on the main display while the task kept observing the virtual one. The test asserts the refusal is
 * chosen *before* anything is executed, because a refusal that still reaches the shell is not one.
 */
class LeaseLaunchTest {

    private val own = "dev.pocketagent.appui.proto"

    private fun command(
        displayId: Int = 2,
        leaseDisplayId: Int? = 2,
        hasTransport: Boolean = true,
        pkg: String = own,
        activity: String = "$own.inbox.InboxActivity",
    ) = LeaseLaunch.command(
        displayId = displayId,
        mainDisplayId = 0,
        leaseDisplayId = leaseDisplayId,
        hasTransport = hasTransport,
        pkg = pkg,
        activity = activity,
        ownPackage = own,
    )

    @Test
    fun aLeasedDisplayWithAShellLaunchesThere() {
        val (cmd, refusal) = command()
        assertNull("a properly leased display must launch", refusal)
        assertEquals("am start --display 2 --activity-clear-task -n $own/$own.inbox.InboxActivity", cmd)
        assertTrue("the task must be cleared off the other display", cmd.contains("--activity-clear-task"))
    }

    @Test
    fun noShellMeansNoLaunchAtAll() {
        // The whole point: without a shell the launch must stop here, not move to the main display.
        val (cmd, refusal) = command(hasTransport = false)
        assertEquals(LeaseLaunch.Refusal.NO_TRANSPORT, refusal)
        assertEquals("", cmd)
    }

    @Test
    fun aDisplayWithNoLeaseIsRefusedRatherThanLaunchedOnMain() {
        val (cmd, refusal) = command(leaseDisplayId = null)
        assertEquals(LeaseLaunch.Refusal.NO_LEASE, refusal)
        assertEquals("", cmd)
    }

    @Test
    fun aLeaseThatChangedUnderTheTaskIsRefused() {
        // The engine re-checks the binding before the commit; a launch must use the same verdict.
        val (cmd, refusal) = command(displayId = 3, leaseDisplayId = 2)
        assertEquals(LeaseLaunch.Refusal.BINDING_CHANGED, refusal)
        assertEquals("", cmd)
    }

    @Test
    fun theChannelIsGeneralSoTheLoopCanReuseIt() {
        // The loop launches whatever the plan names; only the shape is checked here. What a *script* may
        // name is enforced where the plan is built, so this must not become an inbox-only special case.
        val (cmd, refusal) = command(pkg = "com.android.settings", activity = "com.android.settings.Settings")
        assertNull(refusal)
        assertEquals("am start --display 2 --activity-clear-task -n com.android.settings/com.android.settings.Settings", cmd)
    }

    @Test
    fun theBundledTargetIsAllowed() {
        val (_, refusal) = command(pkg = "dev.pocketagent.m0target", activity = "dev.pocketagent.m0target.MainActivity")
        assertNull(refusal)
    }

    @Test
    fun aShellMetacharacterIsRefusedEvenOnTheOwnPackage() {
        // The class name comes from the plan, but a malformed one must not become a second shell argument.
        val (cmd, refusal) = command(activity = "$own.inbox.InboxActivity; id")
        assertEquals(LeaseLaunch.Refusal.COMPONENT_NOT_ALLOWED, refusal)
        assertEquals("", cmd)
    }

    @Test
    fun theMainDisplayIsNotAVirtualDisplayLaunch() {
        val (_, refusal) = command(displayId = 0, leaseDisplayId = null)
        assertEquals(LeaseLaunch.Refusal.NO_LEASE, refusal)
    }

    @Test
    fun onlyPlainComponentCharactersAreSafe() {
        assertTrue(LeaseLaunch.isSafePart("dev.pocketagent.appui.inbox.InboxActivity"))
        assertTrue(LeaseLaunch.isSafePart("dev.pocketagent.m0target"))
        assertTrue(!LeaseLaunch.isSafePart("a b"))
        assertTrue(!LeaseLaunch.isSafePart("a;b"))
        assertTrue(!LeaseLaunch.isSafePart("a&b"))
        assertTrue(!LeaseLaunch.isSafePart("a|b"))
        assertTrue(!LeaseLaunch.isSafePart("a`b"))
        assertTrue(!LeaseLaunch.isSafePart(""))
    }
}
