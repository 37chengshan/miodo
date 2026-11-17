package dev.pocketagent.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WavTest {

    @Test
    fun headerIsTheCanonicalFortyFourBytes() {
        val pcm = ShortArray(4) { (it + 1).toShort() }
        val wav = Wav.encode(pcm)
        assertEquals(Wav.HEADER_BYTES + pcm.size * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + pcm.size * 2, intLe(wav, 4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals(16, intLe(wav, 16))
        assertEquals(1, shortLe(wav, 20))      // PCM
        assertEquals(1, shortLe(wav, 22))      // mono
        assertEquals(16_000, intLe(wav, 24))
        assertEquals(32_000, intLe(wav, 28))   // byte rate
        assertEquals(2, shortLe(wav, 32))      // block align
        assertEquals(16, shortLe(wav, 34))     // bits
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(pcm.size * 2, intLe(wav, 40))
        // Samples are little-endian PCM16.
        assertEquals(1, shortLe(wav, 44))
        assertEquals(2, shortLe(wav, 46))
    }

    @Test
    fun encodingAnEmptyRecordingIsJustAHeader() {
        val wav = Wav.encode(ShortArray(0))
        assertEquals(Wav.HEADER_BYTES, wav.size)
        assertEquals(0, intLe(wav, 40))
        assertEquals(0, Wav.decode(wav).pcm.size)
    }

    @Test
    fun decodeRoundTripsTheSamples() {
        val pcm = shortArrayOf(0, 1, -1, 32767, -32768, 1234, -4321)
        val decoded = Wav.decode(Wav.encode(pcm))
        assertArrayEquals(pcm, decoded.pcm)
        assertEquals(16_000, decoded.rate)
        assertEquals(1, decoded.channels)
    }

    @Test
    fun stereoIsMixedDownToMono() {
        val left = shortArrayOf(100, 200, 300)
        val right = shortArrayOf(300, 400, 500)
        val bytes = stereoWav(left, right, rate = 16_000)
        val decoded = Wav.decode(bytes)
        assertEquals(1, decoded.pcm.size * 2 / 2)
        assertArrayEquals(shortArrayOf(200, 300, 400), decoded.pcm)
    }

    @Test
    fun resamplingScalesTheFrameCount() {
        val at8k = ShortArray(8_000) { 1000 }
        val at16k = Wav.resample(at8k, fromRate = 8_000)
        assertEquals(16_000, at16k.size)
        assertTrue(at16k.all { it == 1000.toShort() })
        assertEquals(8_000, Wav.resample(at16k, fromRate = 16_000, toRate = 8_000).size)
    }

    @Test
    fun nonPcmFormatsAreRejected() {
        val wav = Wav.encode(ShortArray(10))
        wav[20] = 3 // IEEE float
        assertThrows(IllegalArgumentException::class.java) { Wav.decode(wav) }
        val notWav = ByteArray(64)
        assertThrows(IllegalArgumentException::class.java) { Wav.decode(notWav) }
    }

    @Test
    fun limitsMatchTheService() {
        assertEquals(1_920_000, AsrLimits.MAX_SAMPLES)
        assertFalse(AsrLimits.tooLong(ShortArray(AsrLimits.MAX_SAMPLES)))
        assertTrue(AsrLimits.tooLong(ShortArray(AsrLimits.MAX_SAMPLES + 1)))
        assertFalse(AsrLimits.tooLarge(8 * 1024 * 1024))
        assertTrue(AsrLimits.tooLarge(8 * 1024 * 1024 + 1))
        // 120 s of 16 kHz mono PCM16 stays well under the byte limit; the limit guards other rates.
        assertTrue(Wav.encode(ShortArray(AsrLimits.MAX_SAMPLES)).size < AsrLimits.MAX_WAV_BYTES)
    }

    private fun stereoWav(left: ShortArray, right: ShortArray, rate: Int): ByteArray {
        val frames = minOf(left.size, right.size)
        val data = ByteArray(frames * 4)
        for (i in 0 until frames) {
            putShortLe(data, i * 4, left[i].toInt())
            putShortLe(data, i * 4 + 2, right[i].toInt())
        }
        val out = ByteArray(44 + data.size)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        putIntLe(out, 4, 36 + data.size)
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "fmt ".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        putIntLe(out, 16, 16)
        putShortLe(out, 20, 1)
        putShortLe(out, 22, 2)
        putIntLe(out, 24, rate)
        putIntLe(out, 28, rate * 4)
        putShortLe(out, 32, 4)
        putShortLe(out, 34, 16)
        "data".toByteArray(Charsets.US_ASCII).copyInto(out, 36)
        putIntLe(out, 40, data.size)
        data.copyInto(out, 44)
        return out
    }

    private fun putIntLe(out: ByteArray, at: Int, value: Int) {
        out[at] = value.toByte()
        out[at + 1] = (value ushr 8).toByte()
        out[at + 2] = (value ushr 16).toByte()
        out[at + 3] = (value ushr 24).toByte()
    }

    private fun putShortLe(out: ByteArray, at: Int, value: Int) {
        out[at] = value.toByte()
        out[at + 1] = (value ushr 8).toByte()
    }

    private fun intLe(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or
            ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or
            ((bytes[at + 3].toInt() and 0xFF) shl 24)

    private fun shortLe(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
}
