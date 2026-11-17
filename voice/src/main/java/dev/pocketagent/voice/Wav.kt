package dev.pocketagent.voice

/**
 * Canonical 16-bit PCM WAV: what the cloud endpoints accept and what the debug recorder reads.
 * The recorder captures 16 kHz mono, so [encode] with its defaults is the whole upload format.
 */
object Wav {

    const val RATE = 16_000
    const val HEADER_BYTES = 44

    /** 44-byte RIFF/WAVE header + little-endian PCM16 samples. */
    fun encode(pcm: ShortArray, rate: Int = RATE): ByteArray {
        require(rate > 0) { "rate must be positive" }
        val dataBytes = pcm.size * 2
        val out = ByteArray(HEADER_BYTES + dataBytes)
        putAscii(out, 0, "RIFF")
        putIntLe(out, 4, 36 + dataBytes)
        putAscii(out, 8, "WAVE")
        putAscii(out, 12, "fmt ")
        putIntLe(out, 16, 16)          // PCM fmt chunk size
        putShortLe(out, 20, 1)         // format: PCM
        putShortLe(out, 22, 1)         // channels: mono
        putIntLe(out, 24, rate)
        putIntLe(out, 28, rate * 2)    // byte rate
        putShortLe(out, 32, 2)         // block align
        putShortLe(out, 34, 16)        // bits per sample
        putAscii(out, 36, "data")
        putIntLe(out, 40, dataBytes)
        for (i in pcm.indices) putShortLe(out, HEADER_BYTES + i * 2, pcm[i].toInt())
        return out
    }

    /** A decoded WAV: mono PCM16 at [rate] (the file's own rate, not resampled). */
    class Decoded(val pcm: ShortArray, val rate: Int, val channels: Int)

    /**
     * Reads a RIFF/WAVE PCM16 file (mono or stereo; stereo is averaged to mono). Anything else —
     * float, ADPCM, 24-bit — is rejected with a clear message instead of decoded as noise.
     */
    fun decode(bytes: ByteArray): Decoded {
        require(bytes.size >= 12 && ascii(bytes, 0) == "RIFF" && ascii(bytes, 8) == "WAVE") {
            "not a RIFF/WAVE file"
        }
        var cursor = 12
        var format = -1
        var channels = 0
        var rate = 0
        var bits = 0
        var dataAt = -1
        var dataBytes = 0
        while (cursor + 8 <= bytes.size) {
            val id = ascii(bytes, cursor)
            val size = intLe(bytes, cursor + 4)
            val body = cursor + 8
            if (size < 0 || body + size > bytes.size) break
            when (id) {
                "fmt " -> {
                    format = shortLe(bytes, body)
                    channels = shortLe(bytes, body + 2)
                    rate = intLe(bytes, body + 4)
                    bits = shortLe(bytes, body + 14)
                }

                "data" -> {
                    dataAt = body
                    dataBytes = size
                }
            }
            cursor = body + size + (size and 1)
        }
        require(format == 1) { "only PCM WAV is supported (format $format)" }
        require(bits == 16) { "only 16-bit WAV is supported ($bits-bit)" }
        require(channels == 1 || channels == 2) { "unsupported channel count $channels" }
        require(rate > 0) { "missing sample rate" }
        require(dataAt >= 0) { "missing data chunk" }
        val frames = dataBytes / (2 * channels)
        val mono = ShortArray(frames)
        for (frame in 0 until frames) {
            if (channels == 1) {
                mono[frame] = shortLe(bytes, dataAt + frame * 2).toShort()
            } else {
                val left = shortLe(bytes, dataAt + frame * 4)
                val right = shortLe(bytes, dataAt + frame * 4 + 2)
                mono[frame] = ((left + right) / 2).toShort()
            }
        }
        return Decoded(mono, rate, channels)
    }

    /** Nearest-neighbour-free linear resampling; only used for debug files recorded at another rate. */
    fun resample(pcm: ShortArray, fromRate: Int, toRate: Int = RATE): ShortArray {
        if (fromRate == toRate || pcm.isEmpty()) return pcm
        require(fromRate > 0 && toRate > 0) { "rates must be positive" }
        val frames = (pcm.size.toLong() * toRate / fromRate).toInt().coerceAtLeast(1)
        val out = ShortArray(frames)
        for (i in 0 until frames) {
            val position = i.toDouble() * fromRate / toRate
            val left = position.toInt().coerceIn(0, pcm.size - 1)
            val right = (left + 1).coerceAtMost(pcm.size - 1)
            val fraction = position - left
            out[i] = (pcm[left] * (1 - fraction) + pcm[right] * fraction).toInt().toShort()
        }
        return out
    }

    private fun putAscii(out: ByteArray, at: Int, text: String) {
        for (i in text.indices) out[at + i] = text[i].code.toByte()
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

    private fun ascii(bytes: ByteArray, at: Int): String =
        String(bytes, at, 4, Charsets.US_ASCII)

    private fun intLe(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or
            ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or
            ((bytes[at + 3].toInt() and 0xFF) shl 24)

    private fun shortLe(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
}
