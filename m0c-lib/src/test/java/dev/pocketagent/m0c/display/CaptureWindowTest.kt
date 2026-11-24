package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * VD-1124 E1: photograph one window, not the screen.
 *
 * The ball must not be in the picture, and hiding it made it blink on every step (and crashed: a Compose view was
 * touched from the loop's thread). A window screenshot has neither problem — it cannot contain anything outside the
 * window — but it introduces two things to get right: which window, and how its pixels map back to the screen.
 */
class CaptureWindowTest {

    private fun win(id: Int, pkg: String?, app: Boolean = true, at: Int) =
        CaptureWindow.Candidate(windowId = id, pkg = pkg, isApplication = app, index = at)

    private val settings = "com.android.settings"
    private val intelligence = "com.google.android.settings.intelligence"
    private val ball = "dev.pocketagent.appui.proto"

    @Test
    fun theWindowIsTheTopmostApplicationWindowOfAnAllowedPackage() {
        val chosen = CaptureWindow.choose(
            listOf(
                win(1, settings, at = 0),
                win(2, ball, app = false, at = 1),
                win(3, intelligence, at = 2),
            ),
            allowed = setOf(settings, intelligence),
        )
        assertEquals("the topmost allowed application window", 3, chosen?.windowId)
    }

    @Test
    fun ourOwnOverlayIsNeverTheTarget() {
        // It is the one window we must never photograph: it is ours, and it is what the whole exercise avoids.
        val chosen = CaptureWindow.choose(
            listOf(win(1, settings, at = 0), win(2, ball, app = false, at = 1)),
            allowed = setOf(settings, ball),
        )
        assertEquals("a non-application window is not a page", 1, chosen?.windowId)
    }

    @Test
    fun aWindowOfAPackageThisRunMayNotActOnIsSkipped() {
        val chosen = CaptureWindow.choose(
            listOf(win(1, settings, at = 0), win(2, "com.example.other", at = 1)),
            allowed = setOf(settings),
        )
        assertEquals(1, chosen?.windowId)
    }

    @Test
    fun aWindowWithNoPackageCannotBeAttributedAndIsSkipped() {
        val chosen = CaptureWindow.choose(
            listOf(win(1, null, at = 0), win(2, settings, at = 1)),
            allowed = setOf(settings),
        )
        assertEquals(2, chosen?.windowId)
        assertNull(
            "nothing attributable means no capture, not a guess",
            CaptureWindow.choose(listOf(win(1, null, at = 0)), allowed = setOf(settings)),
        )
    }

    @Test
    fun theChosenWindowIsRecheckedBeforeTheShot() {
        val chosen = win(3, intelligence, at = 2)
        val fresh = listOf(win(1, settings, at = 0), win(3, intelligence, at = 2), win(4, ball, app = false, at = 3))
        assertNull(
            "still the right window",
            CaptureWindow.verify(chosen, fresh, allowed = setOf(settings, intelligence), cardVisible = false),
        )
    }

    @Test
    fun aWindowThatWentAwayOrChangedOwnerIsRefused() {
        val chosen = win(3, intelligence, at = 2)
        // Gone, and something else is now on top.
        assertEquals(
            CaptureWindow.Refusal.WINDOW_CHANGED,
            CaptureWindow.verify(
                chosen,
                listOf(win(1, settings, at = 0)),
                allowed = setOf(settings, intelligence),
                cardVisible = false,
            ),
        )
        // Same id, different owner: ids are reused, so the package has to match too.
        assertEquals(
            CaptureWindow.Refusal.WINDOW_CHANGED,
            CaptureWindow.verify(
                win(3, settings, at = 0),
                listOf(win(3, intelligence, at = 0)),
                allowed = setOf(settings, intelligence),
                cardVisible = false,
            ),
        )
    }

    @Test
    fun theApprovalCardKeepsThePictureFromBeingTaken() {
        // The card is not in a window screenshot, but it covers the page: whatever is captured would be the card's
        // rectangle of the target, not the page the model expects. The owner also has to answer it, so the ball stays
        // and there is no picture this turn.
        assertEquals(
            CaptureWindow.Refusal.BLOCKED_BY_CARD,
            CaptureWindow.verify(
                win(1, settings, at = 0),
                listOf(win(1, settings, at = 0)),
                allowed = setOf(settings),
                cardVisible = true,
            ),
        )
    }

    @Test
    fun aPointInsideThePictureMovesBackToScreenCoordinates() {
        // A dialog 400 px down and 60 px right: a line recognised at (120, 80) in the picture is at (180, 480) on the
        // screen, which is where the tap has to land.
        val frame = CapturedFrame(png = ByteArray(0), originX = 60, originY = 400, windowId = 7)
        assertEquals(180, frame.toScreenX(120))
        assertEquals(480, frame.toScreenY(80))
    }

    @Test
    fun aFullScreenWindowNeedsNoTranslation() {
        val frame = CapturedFrame(png = ByteArray(0), originX = 0, originY = 0, windowId = 7)
        assertEquals(120, frame.toScreenX(120))
        assertEquals(80, frame.toScreenY(80))
    }

    @Test
    fun aCandidateWithoutBoundsCannotBePhotographed() {
        // G4/J5: bounds are nullable, not a sentinel. A negative coordinate is a legitimate place (a window partly off
        // the top of the screen); "unknown" is null.
        val noBounds = CaptureWindow.Candidate(windowId = 5, pkg = settings, isApplication = true, index = 0)
        assertEquals("no bounds, no picture", false, noBounds.hasBounds)
        val withBounds = CaptureWindow.Candidate(
            5, settings, true, 0,
            bounds = CaptureWindow.Bounds(left = 60, top = 400, width = 960, height = 700),
        )
        assertEquals(true, withBounds.hasBounds)
        assertEquals(60, withBounds.bounds?.left)
        assertEquals(400, withBounds.bounds?.top)
        assertEquals(960, withBounds.bounds?.width)
        assertEquals(700, withBounds.bounds?.height)
    }

    @Test
    fun aWindowPartlyOffTheTopOfTheScreenStillHasBounds() {
        // J5: top = -40 is a real place. The old sentinel (-1) made it "unknown", so a legitimately off-screen window
        // was refused; and a real left = -1 could not be expressed at all.
        val offscreen = CaptureWindow.Candidate(
            6, settings, true, 0,
            bounds = CaptureWindow.Bounds(left = -1, top = -40, width = 500, height = 300),
        )
        assertEquals("negative coordinates are data, not an error", true, offscreen.hasBounds)
        assertEquals(-40, offscreen.bounds?.top)
    }

    @Test
    fun aZeroSizedWindowIsNotAUsableBound() {
        val empty = CaptureWindow.Candidate(
            7, settings, true, 0,
            bounds = CaptureWindow.Bounds(left = 10, top = 10, width = 0, height = 0),
        )
        assertEquals("a picture with no area cannot be mapped", false, empty.hasBounds)
    }

    @Test
    fun theOriginIsTheCandidatesOwnBoundsNotASecondLookup() {
        // Two windows, one of them chosen: the picture's origin must be the chosen one's bounds. A second lookup by id
        // against the current display's list is how a virtual display's window got (0,0) and a dialog's tap missed.
        val chosen = CaptureWindow.choose(
            listOf(
                CaptureWindow.Candidate(1, settings, true, 0, CaptureWindow.Bounds(0, 0, 1080, 2400)),
                CaptureWindow.Candidate(2, settings, true, 1, CaptureWindow.Bounds(60, 400, 960, 700)),
            ),
            allowed = setOf(settings),
        )
        assertEquals(2, chosen?.windowId)
        assertEquals(400, chosen?.bounds?.top)
    }
}
