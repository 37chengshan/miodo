package dev.pocketagent.appui.mascot

import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.Closeable
import java.nio.IntBuffer

/**
 * The layout of a packed mascot clip (art/tools/pack_mascot.py): one H.264 frame holds the picture on top
 * ([SIDE]×[SIDE], RGB already multiplied by alpha), a [GAP]-pixel black band, and the alpha below it as luma.
 * Full-range BT.601, so a luma value *is* the alpha value and no decoder range expansion is involved.
 *
 * Why a video and not frame files: 64 clips × ~110 frames as per-frame webp is ~140 MB; the same frames as H.264 are
 * ~16 MB, because a video compresses across frames (measured 11-23: one 119-frame clip, 2.7 MB webp vs 183 KB mp4).
 * The band keeps the codec's block prediction from bleeding alpha grey into the picture's bottom row.
 */
internal object StackedAlpha {
    const val SIDE = 320
    const val GAP = 16

    /**
     * Converts one decoded YUV 4:2:0 frame into [out] as premultiplied RGBA, one int per pixel in memory order
     * R, G, B, A (little-endian `0xAABBGGRR`), which is what [Bitmap.copyPixelsFromBuffer] expects for ARGB_8888.
     *
     * The colour is clamped to its alpha: after lossy coding a premultiplied channel can exceed its alpha, and
     * a premultiplied pixel with r > a draws as a bright fringe.
     */
    fun toPremultipliedRgba(
        y: ByteArray, yRowStride: Int,
        u: ByteArray, v: ByteArray, uvRowStride: Int, uvPixelStride: Int,
        side: Int, alphaTop: Int, out: IntArray,
    ) {
        for (row in 0 until side) {
            val yRow = row * yRowStride
            val aRow = (row + alphaTop) * yRowStride
            val uvRow = (row shr 1) * uvRowStride
            val o = row * side
            for (col in 0 until side) {
                val a = y[aRow + col].toInt() and 0xFF
                if (a == 0) { out[o + col] = 0; continue }
                val l = (y[yRow + col].toInt() and 0xFF) shl 10
                val uv = uvRow + (col shr 1) * uvPixelStride
                val cb = (u[uv].toInt() and 0xFF) - 128
                val cr = (v[uv].toInt() and 0xFF) - 128
                val r = ((l + 1436 * cr) shr 10).coerceIn(0, a)
                val g = ((l - 352 * cb - 731 * cr) shr 10).coerceIn(0, a)
                val b = ((l + 1815 * cb) shr 10).coerceIn(0, a)
                out[o + col] = (a shl 24) or (b shl 16) or (g shl 8) or r
            }
        }
    }
}

/**
 * Plays one packed clip frame by frame into ARGB pixels: the asset's H.264 track, decoded in buffer mode (no
 * surface), so the frames land in a Bitmap the existing `Mascot` composable draws, clipped and scaled like any image.
 *
 * Not thread-safe: one caller at a time (the composable's sequential coroutine). Holds a hardware decoder until
 * [close]; see [MascotClips.slots] for how many may be open at once.
 */
internal class MascotClip private constructor(
    private val afd: AssetFileDescriptor,
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
) : Closeable {
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var y = ByteArray(0)
    private var u = ByteArray(0)
    private var v = ByteArray(0)

    /**
     * Decodes the next frame; converts it into [out] unless [out] is null (a frame skipped to catch up).
     * False at the end of the clip, and from then on whenever the decoder fails: the platform may reclaim a decoder
     * from an app at any time (CodecException on the next call), and a mascot that stops moving is the right outcome,
     * a crash is not.
     */
    fun next(out: IntArray?): Boolean = !broken && try { step(out) } catch (failed: Exception) {
        android.util.Log.w("MascotClip", "decoder failed; the clip stops here", failed); broken = true; false
    }

    /** True once the decoder has failed; the clip is finished for good. */
    var broken = false
        private set

    private fun step(out: IntArray?): Boolean {
        // A stuck decoder must not hold the caller forever: ~2 s of empty polls ends the clip.
        repeat(200) {
            if (!inputDone) feed()
            val index = codec.dequeueOutputBuffer(info, 10_000)
            if (index >= 0) {
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0) {
                    if (out != null) {
                        val image = codec.getOutputImage(index)
                        if (image == null) {
                            // No flexible-YUV view of this decoder's output: stale pixels would freeze silently.
                            codec.releaseOutputBuffer(index, false)
                            throw IllegalStateException("decoder gives no YUV image (format ${codec.outputFormat})")
                        }
                        image.use { convert(it, out) }
                    }
                    codec.releaseOutputBuffer(index, false)
                    return true
                }
                codec.releaseOutputBuffer(index, false)
                if (end) return false
            }
        }
        return false
    }

    /** Back to the first frame, for a loop. */
    fun rewind() {
        try {
            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            codec.flush()
            inputDone = false
        } catch (failed: Exception) {
            broken = true
        }
    }

    private fun feed() {
        val index = codec.dequeueInputBuffer(0)
        if (index < 0) return
        val buffer = codec.getInputBuffer(index) ?: return
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputDone = true
        } else {
            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
            extractor.advance()
        }
    }

    private fun convert(image: Image, out: IntArray) {
        val crop = image.cropRect
        val (yp, up, vp) = image.planes
        y = copy(yp.buffer, y); u = copy(up.buffer, u); v = copy(vp.buffer, v)
        // The crop's offset (normally 0) moves every plane; the chroma planes move by half.
        val yOff = crop.top * yp.rowStride + crop.left
        val cOff = (crop.top / 2) * up.rowStride + (crop.left / 2) * up.pixelStride
        if (yOff != 0) y = y.copyOfRange(yOff, y.size)
        if (cOff != 0) { u = u.copyOfRange(cOff, u.size); v = v.copyOfRange(cOff, v.size) }
        StackedAlpha.toPremultipliedRgba(
            y, yp.rowStride, u, v, up.rowStride, up.pixelStride,
            StackedAlpha.SIDE, StackedAlpha.SIDE + StackedAlpha.GAP, out,
        )
    }

    private fun copy(buffer: java.nio.ByteBuffer, into: ByteArray): ByteArray {
        val b = buffer.duplicate().apply { rewind() }
        val dst = if (into.size >= b.remaining()) into else ByteArray(b.remaining())
        b.get(dst, 0, b.remaining())
        return dst
    }

    override fun close() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { extractor.release() }
        runCatching { afd.close() }
    }

    companion object {
        /** Opens [path] (an uncompressed asset: `noCompress += "mp4"`). Throws when no decoder can be had. */
        fun open(assets: AssetManager, path: String, software: Boolean = false): MascotClip {
            val afd = assets.openFd(path)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                val track = (0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                }
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                val mime = format.getString(MediaFormat.KEY_MIME)!!
                val codec = if (software) MediaCodec.createByCodecName(softwareDecoder(mime)) else MediaCodec.createDecoderByType(mime)
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                } catch (refused: RuntimeException) {
                    runCatching { codec.release() }
                    throw refused
                }
                return MascotClip(afd, extractor, codec)
            } catch (failed: Throwable) {
                runCatching { extractor.release() }
                runCatching { afd.close() }
                throw failed
            }
        }

        private fun softwareDecoder(mime: String): String = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .first { !it.isEncoder && it.isSoftwareOnly && mime in it.supportedTypes }.name

        /** A fresh bitmap the clip's frames can be copied into. */
        fun bitmap(): Bitmap = Bitmap.createBitmap(StackedAlpha.SIDE, StackedAlpha.SIDE, Bitmap.Config.ARGB_8888)

        fun Bitmap.fill(pixels: IntArray) = copyPixelsFromBuffer(IntBuffer.wrap(pixels))
    }
}
