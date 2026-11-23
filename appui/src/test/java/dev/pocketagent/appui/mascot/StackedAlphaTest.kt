package dev.pocketagent.appui.mascot

import org.junit.Assert.assertEquals
import org.junit.Test

/** The packed clip's frame → premultiplied RGBA conversion (art/tools/pack_mascot.py writes the other side). */
class StackedAlphaTest {
    private val side = 2
    private val alphaTop = side + 1 // a one-row band between picture and alpha, like the real 16-pixel gap

    /** A 2x2 picture whose every pixel has luma [l], chroma [cb]/[cr], and alpha [a]; strides wider than the frame. */
    private fun convert(l: Int, cb: Int, cr: Int, a: Int): IntArray {
        val stride = 4
        val y = ByteArray(stride * (alphaTop + side))
        for (r in 0 until side) for (c in 0 until side) { y[r * stride + c] = l.toByte(); y[(alphaTop + r) * stride + c] = a.toByte() }
        val u = ByteArray(stride) { cb.toByte() }
        val v = ByteArray(stride) { cr.toByte() }
        return IntArray(side * side).also { StackedAlpha.toPremultipliedRgba(y, stride, u, v, stride, 1, side, alphaTop, it) }
    }

    private fun rgba(p: Int) = listOf(p and 0xFF, (p shr 8) and 0xFF, (p shr 16) and 0xFF, (p ushr 24) and 0xFF)

    @Test fun anOpaqueGreyKeepsItsLevelAndIsPackedRgbaInMemoryOrder() =
        assertEquals(listOf(200, 200, 200, 255), rgba(convert(200, 128, 128, 255)[0]))

    @Test fun fullRangeRedComesBackRed() {
        // BT.601 full range for (255, 0, 0): Y 76, Cb 85, Cr 255.
        val (r, g, b, a) = rgba(convert(76, 85, 255, 255)[3])
        assertEquals(255, a); check(r >= 250) { "r=$r" }; check(g <= 3) { "g=$g" }; check(b <= 3) { "b=$b" }
    }

    @Test fun transparentIsZeroWhateverTheColourPlaneSays() =
        assertEquals(0, convert(180, 40, 220, 0)[1])

    @Test fun aPremultipliedChannelNeverExceedsItsAlpha() {
        // Codec noise can leave colour above alpha; drawn premultiplied that is a bright fringe.
        val (r, g, b, a) = rgba(convert(120, 128, 128, 90)[2])
        assertEquals(90, a); assertEquals(listOf(90, 90, 90), listOf(r, g, b))
    }
}
