package dev.pocketagent.appui.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM unit tests for the Variant A ASCII mountain envelope, glyph density mapping, and scramble-to-word decoder. */
class AsciiScrambleDecoderJvmTest {

    @Test
    fun scrambleDecoderPreservesPrefixAndConvergesToExactTargetString() {
        val raw = "Remind me to call Maya tomorrow morning"
        val mid = AsciiScrambleDecoder.buildDecodedAnnotatedString(
            rawText = raw,
            settledPrefixLen = 18, // "Remind me to call "
            revealProgress = 0.30f,
            tickSeed = 11,
            primaryColor = Color.White,
            scrambleColor = Color.Gray,
        )
        assertEquals(raw.length, mid.length)
        assertTrue(mid.text.startsWith("Remind me to call "))

        val full = AsciiScrambleDecoder.buildDecodedAnnotatedString(
            rawText = raw,
            settledPrefixLen = 18,
            revealProgress = 1.0f,
            tickSeed = 11,
            primaryColor = Color.White,
            scrambleColor = Color.Gray,
        )
        assertEquals(raw, full.text)
    }

    @Test
    fun scrambleDecoderHandlesChineseAndWhitespaceCleanly() {
        val raw = "帮我打开微信 发消息给妈妈"
        val mid = AsciiScrambleDecoder.buildDecodedAnnotatedString(
            rawText = raw,
            settledPrefixLen = 6,
            revealProgress = 0.2f,
            tickSeed = 3,
            primaryColor = Color.Black,
            scrambleColor = Color.Gray,
        )
        assertEquals(raw.length, mid.length)
        assertTrue(mid.text.startsWith("帮我打开微信"))
        assertEquals(' ', mid.text[6])

        val settled = AsciiScrambleDecoder.buildDecodedAnnotatedString(
            rawText = raw,
            settledPrefixLen = 6,
            revealProgress = 1.0f,
            tickSeed = 3,
            primaryColor = Color.Black,
            scrambleColor = Color.Gray,
        )
        assertEquals(raw, settled.text)
    }

    @Test
    fun mountainEnvelopeAndGlyphDensityFollowExpectedGradient() {
        val centerPeak = AsciiScrambleDecoder.mountainEnvelope(u = 0f, energy = 0.9f, phaseRad = 0.5f)
        val outerSkirt = AsciiScrambleDecoder.mountainEnvelope(u = 0.99f, energy = 0.9f, phaseRad = 0.5f)
        assertTrue("center ($centerPeak) > skirt ($outerSkirt)", centerPeak > 0.5f && outerSkirt < 0.05f)

        val dense = AsciiScrambleDecoder.glyphForIntensity(0.92f, col = 12, row = 0, tick = 4)
        val mist = AsciiScrambleDecoder.glyphForIntensity(0.15f, col = 2, row = 6, tick = 4)
        assertTrue("dense glyph '$dense' comes from dense core", dense in "@#%WMB8&$")
        assertTrue("mist glyph '$mist' comes from outer crest", mist in ":;~-.,/\\|()[]{}")
    }
}
