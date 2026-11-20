package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1c: the launch either really brought the app to the front, or the caller is told why not.
 *
 * The failure being prevented is quiet: `am start` exits 0, the app's task already existed elsewhere, and the
 * front is still something else. Without a check every later step observes a screen from the wrong app.
 */
class LaunchVerifyTest {

    @Test
    fun theTargetInFrontIsAVisibleLaunch() {
        assertEquals(LaunchVerify.Verdict.Visible, LaunchVerify.judge("com.x", LaunchVerify.Front.On("com.x")))
    }

    @Test
    fun aLaunchPromptIsNotTheAppComingUp() {
        // Both matter: the permission pair from upstream and the two that matter on Chinese ROMs. Accepting any of
        // them as "launched" is how a task ends up acting on a dialog.
        listOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.intentresolver",
            "com.vivo.permissionmanager",
        ).forEach { host ->
            assertEquals(
                "a prompt from $host must be dismissed, not accepted",
                LaunchVerify.Verdict.Dismiss(host),
                LaunchVerify.judge("com.x", LaunchVerify.Front.On(host)),
            )
        }
    }

    @Test
    fun anotherAppHoldingTheFrontIsUnwound() {
        // Settings handing the screen to com.android.phone is the measured case: the launcher activity is
        // singleTask, so a relaunch is delivered to that same task and nothing moves. Only back unwinds it.
        assertEquals(
            LaunchVerify.Verdict.Unwind("com.android.phone"),
            LaunchVerify.judge("com.x", LaunchVerify.Front.On("com.android.phone")),
        )
    }

    @Test
    fun aValueThatIsNotAPackageIsNotUnwound() {
        // A parse artefact ("unknown", a bare word) is not an app; pressing back against it is pressing back blind.
        assertEquals(
            LaunchVerify.Verdict.Unreadable,
            LaunchVerify.judge("com.x", LaunchVerify.Front.On("unknown")),
        )
    }

    @Test
    fun anUnreadableScreenIsNotALaunchFailure() {
        // "I could not read the tree" is not evidence about the app. The caller reports uncertain, not refused.
        assertEquals(LaunchVerify.Verdict.Unreadable, LaunchVerify.judge("com.x", LaunchVerify.Front.Unknown))
    }

    @Test
    fun thePlanHasTwoLaunchAttemptsAndLooksBetweenThem() {
        val plan = LaunchVerify.plan("com.x", "com.x/.Main")
        val starts = plan.filterIsInstance<LaunchVerify.Step.Start>()
        assertEquals("two attempts, never a third", LaunchVerify.MAX_ATTEMPTS, starts.size)
        assertEquals("com.x/.Main", (starts.first() as LaunchVerify.Step.Start).component)
        assertTrue("there is a look before the retry", plan.indexOf(LaunchVerify.Step.Look) in 0 until plan.indexOf(LaunchVerify.Step.HardStopAndUnwind))
        assertTrue("and a look after it", plan.lastIndexOf(LaunchVerify.Step.Look) > plan.indexOf(LaunchVerify.Step.HardStopAndUnwind))
    }

    @Test
    fun theFocusLineYieldsThePackage() {
        // Both shapes `dumpsys window` actually prints.
        assertEquals(
            "com.tencent.mm",
            LaunchVerify.pkgFromFocusLine(
                "  mCurrentFocus=Window{a1b2c3 u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}",
            ),
        )
        assertEquals(
            "com.android.phone",
            LaunchVerify.pkgFromFocusLine(
                "  mFocusedApp=ActivityRecord{e4f5 u0 com.android.phone/.InCallActivity t7}",
            ),
        )
    }

    @Test
    fun aFocusLineWithoutAnAppYieldsNull() {
        // `mCurrentFocus=null` is a real state (during a transition) and must be "could not read", not "no app".
        assertNull(LaunchVerify.pkgFromFocusLine("  mCurrentFocus=null"))
        assertNull(LaunchVerify.pkgFromFocusLine(""))
        assertNull(LaunchVerify.pkgFromFocusLine("garbage"))
    }

    @Test
    fun theFrontIsReadFromItsOwnDisplayOnly() {
        // The exact shape the review asked to be pinned: display 0 (the owner's screen) shows our own app, and the
        // leased display shows the app we launched. Reading display 0 would say "another package is in front" and
        // the next step would be Back — on the owner's screen, for every launch.
        val dump = """
              Display #0 (activities from top to bottom):
                topResumedActivity=ActivityRecord{a1 u0 dev.pocketagent.appui.proto/.MainActivity t1}
              Display #33 (activities from top to bottom):
                topResumedActivity=ActivityRecord{b2 u0 com.android.settings/com.android.settings.Settings t2}
        """.trimIndent()

        assertEquals("com.android.settings", LaunchVerify.frontOnDisplay(dump, 33))
        assertEquals("dev.pocketagent.appui.proto", LaunchVerify.frontOnDisplay(dump, 0))
    }

    @Test
    fun aDisplayWithNoSectionIsUnreadableNotAnotherDisplay() {
        // Never fall back: a fallback answers about the wrong screen, which is how Back ends up on the owner's.
        val dump = """
              Display #0 (activities from top to bottom):
                topResumedActivity=ActivityRecord{a1 u0 dev.pocketagent.appui.proto/.MainActivity t1}
        """.trimIndent()
        assertNull("no section for 33 must not answer about display 0", LaunchVerify.frontOnDisplay(dump, 33))
        assertNull("a dump with no display headers must not answer at all", LaunchVerify.frontOnDisplay("mCurrentFocus=null", 33))
    }

    @Test
    fun theWindowDumpShapeAlsoWorks() {
        val dump = """
            Display: mDisplayId=33
              mCurrentFocus=Window{c3 u0 com.android.settings/com.android.settings.Settings}
            Display: mDisplayId=0
              mCurrentFocus=Window{d4 u0 dev.pocketagent.appui.proto/.MainActivity}
        """.trimIndent()
        assertEquals("com.android.settings", LaunchVerify.frontOnDisplay(dump, 33))
    }

    @Test
    fun unwindingIsRefusedForOurOwnUiAndForSystemAuth() {
        // Back on our own sheet or on a biometric prompt is an action on the owner's screen.
        assertTrue(LaunchVerify.mayUnwind("com.android.settings"))
        assertTrue(LaunchVerify.mayUnwind("com.android.phone"))
        assertTrue(!LaunchVerify.mayUnwind("dev.pocketagent.appui.proto"))
        assertTrue(!LaunchVerify.mayUnwind("com.android.systemui"))
        assertTrue(!LaunchVerify.mayUnwind("com.android.keyguard"))
    }

    @Test
    fun theChooserBoxIsRecognisedAndTheOriginalIsPreferred() {
        // 「选择要使用的应用」: the app's name appears on both rows, one of them belongs to the clone.
        val controls = listOf(
            LaunchChooser.Control("微信", clickable = true),
            LaunchChooser.Control("微信（分身）", clickable = true),
            LaunchChooser.Control("取消", clickable = true),
        )
        val choice = LaunchChooser.choice("微信", controls, profiles = listOf("分身"))
        assertTrue("the box must be recognised", choice != null)
        assertEquals(2, choice!!.options.size)
        assertEquals("the plain row is the original", 0, LaunchChooser.preferred(choice))
    }

    @Test
    fun aPermissionDialogIsNotAChooser() {
        // Its body names the app; its buttons do not. That is the difference the rule relies on.
        val controls = listOf(
            LaunchChooser.Control("允许 微信 访问你的照片？", clickable = false),
            LaunchChooser.Control("允许", clickable = true),
            LaunchChooser.Control("拒绝", clickable = true),
        )
        assertNull(LaunchChooser.choice("微信", controls))
    }

    @Test
    fun anAmbiguousChooserIsNotGuessed() {
        // Two rows with the identical label: only a badge tells them apart, and the label cannot. Tapping a guess
        // lands the task in a clone with none of the owner's data — which looks like the app working and empty.
        val choice = LaunchChooser.choice(
            "微信",
            listOf(LaunchChooser.Control("微信", clickable = true), LaunchChooser.Control("微信", clickable = true)),
        )
        assertTrue(choice != null)
        assertNull("no option may be chosen when they are indistinguishable", LaunchChooser.preferred(choice!!))
    }
}
