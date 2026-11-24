package dev.pocketagent.agent.display

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.withoutBlockedApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 A1–A3: the packages one run may act on, and the evidence a switch needs.
 *
 * The failure this exists for (5560, 11-24) is in the header of [AllowedPackages]: a tap in Settings handed the
 * frame to `settings.intelligence`, and the loop refused 30 readable reads as "no screen" before telling the owner
 * the screen could not be read. The tests below are the rules that let the loop follow that hand-off without letting
 * it follow an owner's own app switch on the main screen.
 */
class AllowedPackagesTest {

    private val target = "com.android.settings"
    private val own = "dev.pocketagent.appui.proto"
    private var now = 1_000_000L

    private fun allowed(ownPkg: String? = own) = AllowedPackages(target, ownPkg, clock = { now })

    private fun observation(
        pkg: String,
        displayId: Int = 4,
        elements: Int = 3,
        generation: Long = 1,
    ): Observation = Observation(
        taskId = "t", epoch = 1, capturedAt = now, generation = generation, contentVersion = generation,
        incarnation = "lease", displayId = displayId,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = displayId)),
        elements = (0 until elements).map {
            Element(
                "e$it", ElementRole.BUTTON, "Label $it", pkg = pkg, windowId = 7,
                bounds = Bounds(0, it * 10, 100, it * 10 + 10), displayId = displayId,
            )
        },
    )

    @Test
    fun theTargetIsAlwaysAllowed() {
        val set = allowed()

        assertTrue(set.allows(target))
        assertFalse(set.allows("com.other"))
        assertEquals(setOf(target), set.current())
    }

    @Test
    fun anOwnerSwitchWithNoActionOfOursIsNotAdopted() {
        // The owner's own screen, and the front changed without us touching it: it is theirs. The run must refuse
        // and say "another app is in front" rather than silently following them into their bank.
        val set = allowed()

        assertNull(set.adoptable(observation("com.owner.picked", displayId = 0), displayId = 0))
        assertFalse(set.allows("com.owner.picked"))
    }

    @Test
    fun anActionThenASwitchOnTheSameDisplayIsAdopted() {
        // The measured hand-off: our tap, then a different package in front on the same display.
        val set = allowed()

        set.noteDispatched("tap", displayId = 4)
        now += 400
        val pkg = set.adoptable(observation("com.google.android.settings.intelligence", displayId = 4), displayId = 4)

        assertEquals("com.google.android.settings.intelligence", pkg)
        assertTrue(set.adopt(pkg!!))
        assertTrue(set.allows("com.google.android.settings.intelligence"))
    }

    @Test
    fun theSameSwitchOnTheOwnerScreenInsideTheWindowIsAdopted() {
        // A tap of ours on the owner's screen that opens a settings sub-app is the same gesture continuing.
        val set = allowed()

        set.noteDispatched("tap", displayId = 0)
        now += 800

        assertEquals(
            "com.google.android.settings.intelligence",
            set.adoptable(observation("com.google.android.settings.intelligence", displayId = 0), displayId = 0),
        )
    }

    @Test
    fun anOwnerScreenSwitchAfterTheWindowIsNotAdopted() {
        // The window is what separates "our tap caused this" from "they had time to switch on their own".
        val set = allowed()

        set.noteDispatched("tap", displayId = 0)
        // The first look still showed the app we tapped in, so the tap opened nothing.
        assertNull(set.needsSwitchTo(observation(target, displayId = 0), 0, activePkg = target))
        now += AllowedPackages.ADOPT_WINDOW_MS + 1

        assertNull(set.needsSwitchTo(observation("com.owner.picked", displayId = 0), 0, activePkg = target))
    }

    @Test
    fun theFirstLookAfterOurTapIsAboutOurTapHoweverLongThePhoneSettled() {
        // 5560: the tap that opened Settings' search was read back 2.1 s later, 0.1 s after the window had closed.
        val set = allowed()
        set.noteDispatched("tap", displayId = 0)
        now += 2_100
        assertEquals("com.search", set.needsSwitchTo(observation("com.search", displayId = 0), 0, activePkg = target))
        // One look, not a standing permission.
        assertNull(set.needsSwitchTo(observation("com.other", displayId = 0), 0, activePkg = target))
        // Nor an unlimited one.
        val late = allowed()
        late.noteDispatched("tap", displayId = 0)
        now += AllowedPackages.FIRST_LOOK_MS + 1
        assertNull(late.needsSwitchTo(observation("com.search", displayId = 0), 0, activePkg = target))
    }

    @Test
    fun theWindowBoundaryItselfIsInside() {
        // Off-by-one at the boundary, pinned: exactly the window is still ours (the deadline is inclusive) and one
        // millisecond past it is not. Without this the constant's meaning is a guess.
        val inside = allowed()
        inside.noteDispatched("tap", displayId = 0)
        now += AllowedPackages.ADOPT_WINDOW_MS
        assertEquals(
            "com.a", inside.adoptable(observation("com.a", displayId = 0), displayId = 0),
        )

        now += 1
        assertNull(inside.adoptable(observation("com.b", displayId = 0), displayId = 0))
    }

    @Test
    fun anActionOnAnotherDisplayDoesNotAuthoriseThisOne() {
        // The owner's screen and a virtual display are two different places; a tap on one is not evidence for a
        // switch on the other.
        val set = allowed()

        set.noteDispatched("tap", displayId = 4)
        now += 100

        assertNull("a vd tap must not authorise an owner-screen switch", set.adoptable(observation("com.x", 0), 0))
        assertNull("nor the other way", set.adoptable(observation("com.y", 4), 0))
    }

    @Test
    fun aWaitIsNotEvidenceOfAnything() {
        // `wait` and `done` touch nothing; using one as the cause would adopt whatever the owner did next.
        val set = allowed()

        set.noteDispatched("wait", displayId = 0)
        set.noteDispatched("done", displayId = 0)
        now += 100

        assertNull(set.adoptable(observation("com.owner.picked", displayId = 0), displayId = 0))
    }

    @Test
    fun launcherSystemUiAndImeAreNeverAdopted() {
        // Even with our own action right before it: these are the phone, not an app the task walked into.
        listOf(
            "com.google.android.apps.nexuslauncher",
            "com.android.systemui",
            "com.google.android.inputmethod.latin",
        ).forEach { pkg ->
            val set = allowed()
            set.noteDispatched("back", displayId = 0)
            now += 100

            assertNull("$pkg must never be adopted", set.adoptable(observation(pkg, displayId = 0), displayId = 0))
            assertFalse("$pkg must never be adoptable directly either", set.adopt(pkg))
        }
    }

    @Test
    fun ourOwnPackageIsNeverAdopted() {
        // Adopting ourselves would let the agent act on its own UI, which is what every own-UI refusal prevents.
        val set = allowed()

        set.noteDispatched("tap", displayId = 4)
        now += 100

        assertNull(set.adoptable(observation(own, displayId = 4), displayId = 4))
        assertFalse(set.adopt(own))
    }

    @Test
    fun aBlockedPackageIsNeverAdopted() {
        // `com.icbc` is on the device blocklist. Evidence or not, the run does not follow into a bank.
        //
        // The mechanism is admission, not a second rule: `withoutBlockedApp` drops the bank's elements, so there is
        // nothing actionable in the window and the content test refuses. That is deliberate (TOOLS-1124 A1–A3 item 3
        // says to reuse `ObservationAdmission`/`blockedApp` rather than invent a parallel rule), and it is why this
        // test passes against the real device blocklist rather than a list of its own.
        val set = allowed()

        set.noteDispatched("tap", displayId = 4)
        now += 100

        val bank = observation("com.icbc", displayId = 4)
        assertTrue("the read is the blocked one", bank.withoutBlockedApp().blockedApp)
        assertNull("a blocked read is not adopted", set.adoptable(bank, displayId = 4))
    }

    @Test
    fun anEmptyWindowIsNotAdopted() {
        // Nothing to read is not "another app in front"; it is a screen that has not drawn yet, and the loop's own
        // loading path handles it.
        val set = allowed()
        set.noteDispatched("tap", displayId = 4)
        now += 100

        assertNull(set.adoptable(observation("com.loading", displayId = 4, elements = 0), displayId = 4))
    }

    @Test
    fun openAppAdoptsExactlyThePackageItOpened() {
        // The loop asked for this app by name; there is no switch to infer and no window to wait for.
        val set = allowed()

        assertTrue(set.adopt("notion.id"))
        assertTrue(set.allows("notion.id"))
        assertEquals(setOf(target, "notion.id"), set.current())
    }

    @Test
    fun goingBackToTheOriginalPackageIsStillAllowed() {
        // After a switch, the app the task started in is still the task's: it is never dropped from the set.
        val set = allowed()
        set.adopt("notion.id")

        assertTrue(set.allows(target))
        assertNull("already allowed, so not newly adoptable", set.adoptable(observation(target, 4), 4))
    }

    @Test
    fun aWindowThatIsNotAnApplicationIsNotAdopted() {
        // A permission dialog or a system overlay is drawn over the task. It is an interruption (the loop reports
        // it separately); it is not an app the run may go and work in.
        val set = allowed()
        set.noteDispatched("tap", displayId = 0)
        now += 100
        val dialog = observation("com.android.permissioncontroller", displayId = 0).copy(
            windows = listOf(
                Window("com.android.permissioncontroller", WindowType.SYSTEM, windowId = 9, displayId = 0),
            ),
            elements = emptyList(),
        )

        assertNull(set.adoptable(dialog, displayId = 0))
    }
}
