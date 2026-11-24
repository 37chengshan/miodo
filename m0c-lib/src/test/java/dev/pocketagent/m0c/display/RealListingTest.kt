package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The parser against a listing a real device actually printed.
 *
 * The fixture is `cmd activity stack list` from emulator-5554 (API 34), copied verbatim. The hand-written fixtures in
 * TaskMoveTest are the shapes we expect; this one is the shape the platform emitted, including the rows
 * (unknown tasks, a home task behind Settings) that a tidy fixture leaves out.
 */
class RealListingTest {

    private val listing = """
RootTask id=147 bounds=[0,0][1080,2400] displayId=0 userId=0
 configuration={1.0 310mcc260mnc [en_US] ldltr sw360dp w360dp h732dp 480dpi nrml long port finger -keyb/v/h -nav/h winConfig={ mBounds=Rect(0, 0 - 1080, 2400) mAppBounds=Rect(0, 132 - 1080, 2328) mMaxBounds=Rect(0, 0 - 1080, 2400) mDisplayRotation=ROTATION_0 mWindowingMode=fullscreen mDisplayWindowingMode=fullscreen mActivityType=standard mAlwaysOnTop=undefined mRotation=ROTATION_0} as.3 s.60 fontWeightAdjustment=0}
  taskId=147: com.android.settings/com.android.settings.Settings bounds=[0,0][1080,2400] userId=0 visible=true topActivity=ComponentInfo{com.android.settings/com.android.settings.Settings}

RootTask id=1 bounds=[0,0][1080,2400] displayId=0 userId=0
 configuration={1.0 310mcc260mnc [en_US] ldltr sw360dp w360dp h732dp 480dpi nrml long port finger -keyb/v/h -nav/h winConfig={ mBounds=Rect(0, 0 - 1080, 2400) mAppBounds=Rect(0, 132 - 1080, 2328) mMaxBounds=Rect(0, 0 - 1080, 2400) mDisplayRotation=ROTATION_0 mWindowingMode=fullscreen mDisplayWindowingMode=fullscreen mActivityType=home mAlwaysOnTop=undefined mRotation=ROTATION_0} as.3 s.60 fontWeightAdjustment=0}
  taskId=146: com.google.android.apps.nexuslauncher/com.google.android.apps.nexuslauncher.NexusLauncherActivity bounds=[0,0][1080,2400] userId=0 visible=false topActivity=ComponentInfo{com.google.android.apps.nexuslauncher/com.google.android.apps.nexuslauncher.NexusLauncherActivity}

RootTask id=2 bounds=[0,0][1080,2400] displayId=0 userId=0
 configuration={1.0 310mcc260mnc [en_US] ldltr sw360dp w360dp h732dp 480dpi nrml long port finger -keyb/v/h -nav/h winConfig={ mBounds=Rect(0, 0 - 1080, 2400) mAppBounds=Rect(0, 132 - 1080, 2328) mMaxBounds=Rect(0, 0 - 1080, 2400) mDisplayRotation=ROTATION_0 mWindowingMode=fullscreen mDisplayWindowingMode=fullscreen mActivityType=undefined mAlwaysOnTop=undefined mRotation=ROTATION_0} as.3 s.60 fontWeightAdjustment=0}
  taskId=3: unknown bounds=[0,0][1080,2400] userId=0 visible=false
  taskId=4: unknown bounds=[0,2400][1080,3600] userId=0 visible=false
""".trimIndent()

    @Test
    fun theRealListingParsesIntoTheTasksItShows() {
        val roots = TaskMove.rootTasks(listing)
        assertEquals(
            "three root tasks, each with its own display",
            listOf(147 to 0, 1 to 0, 2 to 0),
            roots.map { it.id to it.displayId },
        )
    }

    @Test
    fun thePackageComesFromTheChildRowWithTheSameId() {
        val settings = TaskMove.taskFor(0, "com.android.settings", listing)
        assertNotNull("Settings is a task on display 0", settings)
        assertEquals(147, settings!!.id)
    }

    @Test
    fun aHomeRootWhoseChildHasAnotherNumberIsNotAttributedAPackage() {
        // Measured, not assumed: the launcher's root task is id=1 and its child row is `taskId=146`. The parser
        // requires the numbers to match, so root 1 has no package. That is the safe direction — a move addressed by
        // this listing is only ever made for a task whose package the run drives, and root 1 is the home container,
        // never a run's target (a run's app gets its own root whose id *does* match, as 147 does above).
        //
        // If it ever needed to read the launcher, this test is where the rule change would be argued.
        assertNull(TaskMove.rootTasks(listing).single { it.id == 1 }.pkg)
    }

    @Test
    fun aRootWithOnlyUnknownChildrenHasNoPackageRatherThanAGuess() {
        val roots = TaskMove.rootTasks(listing)
        val id2 = roots.single { it.id == 2 }
        assertEquals("unknown children never become a package", null, id2.pkg)
    }

    @Test
    fun aPackageThatIsNotInTheListingIsNotInvented() {
        assertEquals(null, TaskMove.taskFor(0, "com.example.nowhere", listing))
    }

    @Test
    fun theFullConfigurationLineDoesNotConfuseTheDisplayRead() {
        // The configuration blob contains `mDisplayRotation=` and `mDisplayWindowingMode=`; the displayId must come
        // from the RootTask row, and the word boundary in the regex is what keeps it from matching those.
        assertEquals(listOf(0, 0, 0), TaskMove.rootTasks(listing).map { it.displayId })
    }
}
