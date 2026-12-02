package dev.pocketagent.appui.gate

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import dev.pocketagent.appui.ui.HomeMotion
import dev.pocketagent.appui.ui.Physics
import dev.pocketagent.appui.ui.RisingSheet
import dev.pocketagent.appui.ui.pageLocal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * BCD-D regressions the JVM can hold (LOOP v2 L1). D6's cause is a pure rule — "a fixed wait belongs to the first
 * move only" — so it is asserted on the motion token itself, no pixels needed.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class MotionGateTest {
    @get:Rule val compose = createComposeRule()

    /**
     * D6: toggling home → chat → home queued a fresh 300 ms wait on every retarget, so two quick taps showed
     * nothing for 300 ms twice. There is no wait to queue any more: the pills and the name capsule are gated on
     * where the picture is (feel: position, not time), so the answer depends only on the present, never on history.
     */
    @Test fun pillsAndCapsuleFollowThePictureNotAClock() {
        // Going home: the pills wait for the picture to be nearly home, then come back.
        assertFalse("not while the picture is still up", HomeMotion.pillsWanted(home = true, imeUp = false, flight = 0.9f))
        assertTrue("once it is nearly home", HomeMotion.pillsWanted(home = true, imeUp = false, flight = HomeMotion.pillsBackAt))
        // An interrupted trip (home → chat → home before the picture moved far) brings them back at once.
        assertTrue("a quick toggle back finds the picture still home", HomeMotion.pillsWanted(home = true, imeUp = false, flight = 0.1f))
        assertTrue("the keyboard on home keeps them over the field", HomeMotion.pillsWanted(home = true, imeUp = true, flight = 1f))
        assertFalse("a chat never shows them", HomeMotion.pillsWanted(home = false, imeUp = false, flight = 0f))
        // Going to a chat: the capsule lands as the picture arrives in the bar, and leaves the moment home is asked for.
        assertFalse("not while the picture is on its way", HomeMotion.capsuleWanted(home = false, flight = 0.5f))
        assertTrue("once it has arrived", HomeMotion.capsuleWanted(home = false, flight = HomeMotion.capsuleAt))
        assertFalse("home takes it away at once", HomeMotion.capsuleWanted(home = true, flight = 1f))
    }

    /** Dropping the keyboard on home: the pills were out and stay out while the picture settles back (no blink). */
    @Test fun keyboardDownOnHomeKeepsThePills() {
        val up = HomeMotion.pillsWanted(home = true, imeUp = true, flight = 1f)
        assertTrue(up)
        assertTrue("still out right after the keyboard drops", HomeMotion.pillsWanted(home = true, imeUp = false, flight = 1f, showing = up))
        assertFalse("but a trip from a chat still waits", HomeMotion.pillsWanted(home = true, imeUp = false, flight = 1f, showing = false))
    }

    /**
     * D9: closing the drawer left the home picture off to the right. The drawer translates the whole page, and an
     * anchor read in root coordinates carried that translation; re-expressing it against the page's own origin
     * must make the answer independent of how far the page has been pushed.
     */
    @Test fun anchorDoesNotMoveWithThePage() {
        val atRest = Offset(0f, 0f)
        val pushedRight = Offset(308f, 0f)      // the drawer's translationX at its end
        val homeAtRest = Offset(405f, 620f)
        val homePushed = homeAtRest + pushedRight
        assertEquals("the drawer's translation must cancel out",
            pageLocal(homeAtRest, atRest), pageLocal(homePushed, pushedRight))
        assertFalse("a placed anchor must still be a real point", pageLocal(homePushed, pushedRight).x.isNaN())
    }

    /** An anchor cannot be placed before the page itself has been measured. */
    @Test fun anchorNeedsBothPoints() {
        assertEquals(Offset.Unspecified, pageLocal(Offset(10f, 10f), Offset.Unspecified))
        assertEquals(Offset.Unspecified, pageLocal(Offset.Unspecified, Offset(0f, 0f)))
    }

    /** Both are springs (feel: no hand-picked durations), so an interrupted move carries its velocity instead of restarting a clock. */
    @Test fun pillsAndCapsuleAreSprings() {
        assertTrue(HomeMotion.pills() is androidx.compose.animation.core.SpringSpec<Float>)
        assertTrue(HomeMotion.landing() is androidx.compose.animation.core.SpringSpec<Float>)
    }

    /** feel's release rule: a flick is decided by where it would coast, a still release at halfway by position. */
    @Test fun releaseIsDecidedByProjection() {
        assertEquals("a still release stays where it is", 0.5f, dev.pocketagent.appui.ui.Physics.project(0.5f, 0f), 1e-6f)
        assertTrue("a short flick open from near shut still opens", dev.pocketagent.appui.ui.Physics.project(0.2f, 1.5f) > 0.5f)
        assertTrue("a flick back from nearly open closes", dev.pocketagent.appui.ui.Physics.project(0.8f, -1.5f) < 0.5f)
    }

    /** Motion fix: drawer settle must be critically damped (ζ >= 1) so closing never overshoots past 0. */
    @Test fun drawerSpringDoesNotOvershoot() {
        val spec = Physics.drawer<Float>()
        assertTrue("drawer settle must not under-damp (was ${spec.dampingRatio})", spec.dampingRatio >= 1f)
    }

    /** Motion fix: RisingSheet must read Animatable only in draw/graphicsLayer phases, never recomposing its body per frame. */
    @Test fun risingSheetDoesNotRecomposeContentWhileSliding() {
        compose.mainClock.autoAdvance = false
        val visible = mutableStateOf(false)
        var bodyCompositions = 0
        compose.setContent {
            RisingSheet(visible = visible.value, onDismiss = {}, onSettled = {}) {
                bodyCompositions++
            }
        }
        compose.mainClock.advanceTimeBy(32)
        assertEquals(0, bodyCompositions)

        visible.value = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        repeat(24) { compose.mainClock.advanceTimeBy(16) }
        assertTrue("content must compose at most twice during the whole slide, not per frame (was $bodyCompositions)", bodyCompositions in 1..2)
    }

    /** Motion fix: thread item placement during card expand/collapse uses critical damping so lower rows do not bounce. */
    @Test fun conversationPlacementIsCriticallyDamped() {
        val listSrc = java.io.File("src/main/java/dev/pocketagent/appui/ui/ConversationList.kt").readText()
        assertTrue(
            "placementSpec must use dampingRatio = 1f to avoid overshoot bounce when task cards expand/collapse",
            listSrc.contains("spring(1f, THREAD_STIFFNESS, IntOffset.VisibilityThreshold)"),
        )
    }
}
