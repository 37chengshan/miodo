package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A frame of a display that is drawing nothing — PhoneGo 5283a24 (MIT), adapted.
 *
 * The measurement replaces PhoneGo's helper-side statistics with one pass over the PNG our capture path already
 * writes. The rules are PhoneGo's: a pixel with `r + g + b <= 24` is black, and under 1% non-black is a blank
 * display. The moment after a task is moved between displays is exactly that frame, and the old loop answered it by
 * spending turns on "wait" until the budget ran out.
 */
class BlankFrameTest {

    private fun facts(width: Int, height: Int, colour: (x: Int, y: Int) -> Int) =
        FrameFacts.sample(width, height, colour)

    @Test
    fun `an all-black frame is blank`() {
        val f = facts(100, 100) { _, _ -> 0xFF000000.toInt() }
        assertEquals(0, f.nonBlackPermille)
        assertTrue(f.blank)
        assertTrue("a black capture is one flat colour too", f.singleColour)
    }

    @Test
    fun `a half-drawn frame is not blank`() {
        // Half black, half white: 500 per-mille, far above the 1% line.
        val f = facts(100, 100) { x, _ -> if (x < 50) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        assertEquals(500, f.nonBlackPermille)
        assertFalse(f.blank)
        // Two shades is the edge of the flat-colour rule; three is a page (see below).
        assertTrue("this fixture has exactly two shades", f.singleColour)
    }

    @Test
    fun `a single bright dot on black is still blank`() {
        // One sampled point out of 2400 is 0.4 per-mille: a status LED or a caret on a display that is otherwise
        // not drawing does not make it a page.
        val f = facts(1080, 2400) { x, y -> if (x == 0 && y == 0) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
        assertTrue("permille=${f.nonBlackPermille}", f.blank)
        assertTrue(f.nonBlackPermille < BlankFrame.BLANK_PERMILLE)
    }

    @Test
    fun `the threshold is under one percent`() {
        // Exactly 1% is a page by PhoneGo's rule ("under 1%" is blank), so it is not blank.
        assertTrue(BlankFrame.isBlank(9))
        assertFalse(BlankFrame.isBlank(10))
        // A frame that could not be measured claims neither: guessing "blank" would loop, guessing "secure" would
        // hand a readable page to the owner.
        assertFalse(FrameFacts.UNKNOWN.blank)
        assertFalse(FrameFacts.UNKNOWN.singleColour)
    }

    @Test
    fun `a near-black grey is below the dark threshold`() {
        // r + g + b = 24 is black (PhoneGo's threshold is "> 24 counts"); 25 is not.
        val dark = facts(10, 10) { _, _ -> 0xFF080808.toInt() }
        val justOver = facts(10, 10) { _, _ -> 0xFF090909.toInt() }
        assertEquals(0, dark.nonBlackPermille)
        assertTrue(dark.blank)
        assertEquals(1000, justOver.nonBlackPermille)
        assertFalse(justOver.blank)
    }

    @Test
    fun `three shades of background are a drawn screen`() {
        // The rule the device proved (2026-11-19, 5560): a drawn settings page hit its white background and a faint
        // divider shade, so "all pixels identical" refused a readable page. Three shades is already a page.
        val f = facts(100, 100) { x, _ -> when {
            x < 34 -> 0xFFF0F0F0.toInt()
            x < 67 -> 0xFFE8E8E8.toInt()
            else -> 0xFFF8F8F8.toInt()
        } }
        assertFalse(f.singleColour)
        assertFalse("a light page is not blank", f.blank)
    }
}
