package dev.pocketagent.appui.gate

import androidx.compose.ui.geometry.Offset
import dev.pocketagent.appui.ui.HomeMotion
import dev.pocketagent.appui.ui.pageLocal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BCD-D regressions the JVM can hold (LOOP v2 L1). D6's cause is a pure rule — "a fixed wait belongs to the first
 * move only" — so it is asserted on the motion token itself, no pixels needed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MotionGateTest {

    /**
     * D6: toggling home → chat → home queued a fresh 300 ms wait on every retarget, so two quick taps showed
     * nothing for 300 ms twice. The wait now belongs to the first move; an interrupting move starts at once.
     */
    @Test fun onlyTheFirstMoveWaits() {
        assertEquals("the first move keeps its 300 ms wait",
            HomeMotion.returnDelay, HomeMotion.delayOf(HomeMotion.pills(home = true, settled = true)))
        assertEquals("a move that interrupts another starts at once",
            0, HomeMotion.delayOf(HomeMotion.pills(home = true, settled = false)))
        assertEquals("the name capsule keeps its 300 ms on the first move",
            HomeMotion.returnDelay, HomeMotion.delayOf(HomeMotion.landing(home = false, settled = true)))
        assertEquals("and starts at once when interrupted",
            0, HomeMotion.delayOf(HomeMotion.landing(home = false, settled = false)))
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

    /** The wait is all that may change: an interrupted move must take exactly as long as the first one. */
    @Test fun interrupptionKeepsTheDuration() {
        val first = HomeMotion.pills(home = true, settled = true) as androidx.compose.animation.core.TweenSpec<Float>
        val next = HomeMotion.pills(home = true, settled = false) as androidx.compose.animation.core.TweenSpec<Float>
        assertEquals("the tween duration must not shrink just because the wait did", first.durationMillis, next.durationMillis)
        val firstLanding = HomeMotion.landing(home = false, settled = true) as androidx.compose.animation.core.TweenSpec<Float>
        val nextLanding = HomeMotion.landing(home = false, settled = false) as androidx.compose.animation.core.TweenSpec<Float>
        assertEquals(firstLanding.durationMillis, nextLanding.durationMillis)
    }
}
