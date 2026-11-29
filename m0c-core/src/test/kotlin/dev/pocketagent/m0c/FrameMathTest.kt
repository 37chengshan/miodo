package dev.pocketagent.m0c

import dev.pocketagent.selfcheck.FrameMath
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The frame rules the vivo failure hung on: a black or blank picture fails, a moving page differs, and a frame
 * without the self-check page's marker is a mirrored/wrong frame even when it is full of contrast.
 */
class FrameMathTest {
    private val w = 360
    private val h = 800
    private val black = 0xff000000.toInt()
    private val white = 0xffffffff.toInt()
    private val marker = 0xff1e88e5.toInt()

    @Test
    fun allBlackIsBlackAndADarkThemeWithTextIsNot() {
        assertTrue(FrameMath.isBlack(w, h) { _, _ -> black })
        assertTrue(FrameMath.isBlack(w, h) { _, _ -> 0xff070707.toInt() })
        assertFalse(FrameMath.isBlack(w, h) { _, y -> if (y in 300..340) white else black })
        assertFalse(FrameMath.isBlack(w, h) { _, _ -> 0xff202020.toInt() })
    }

    @Test
    fun aUniformWhitePageIsBlankAndAPageWithAColourBlockIsNot() {
        assertTrue(FrameMath.isBlank(w, h) { _, _ -> white })
        assertFalse(FrameMath.isBlank(w, h) { x, y -> if (x in 0..20 && y in 0..20) marker else white })
    }

    @Test
    fun pageChangeDiffersButACursorBlinkDoesNot() {
        val a = FrameMath.lumaGrid(w, h) { _, _ -> white }
        val b = FrameMath.lumaGrid(w, h) { _, y -> if (y < h / 2) black else white }
        assertTrue(FrameMath.differs(a, b))
        val blink = FrameMath.lumaGrid(w, h) { x, y -> if (x in 100..101 && y in 200..240) black else white }
        assertFalse(FrameMath.differs(a, blink))
    }

    @Test
    fun theMarkersColourIsFoundOnlyWhenItIsActuallyThere() {
        assertTrue(FrameMath.containsColor(w, h, marker) { x, y -> if (x in 10..30 && y in 10..30) marker else white })
        assertFalse(FrameMath.containsColor(w, h, marker) { _, y -> if (y < h / 2) black else white })
        assertFalse(FrameMath.containsColor(w, h, marker) { _, _ -> 0xff002200.toInt() }, "a different colour is not the marker")
    }

    @Test
    fun aTinyMarkerBetweenSamplesIsStillFound() {
        // The lattice is 64×128; a 3×3 block can fall between its samples, so the exact pass must find it.
        assertTrue(
            FrameMath.containsColor(w, h, marker) { x, y ->
                if (x in 201..203 && y in 401..403) marker else white
            },
        )
    }

    @Test
    fun degenerateSizesNeverPretendToBeAPicture() {
        assertFalse(FrameMath.containsColor(0, 0, marker) { _, _ -> marker })
        assertTrue(FrameMath.isBlank(0, 0) { _, _ -> marker })
    }
}
