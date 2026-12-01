package dev.pocketagent.appui.mascot

import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The layout of a packed mascot clip (art/tools/pack_mascot.py): one H.264 frame holds the picture on top
 * ([SIDE]×[SIDE], RGB already multiplied by alpha), a [GAP]-pixel black band, and the alpha below it as luma.
 * Full-range BT.601, so a luma value *is* the alpha value and no decoder range expansion is involved.
 *
 * Runtime playback uses zero-copy GPU surface decoding ([MascotSurfaceClip]) rendered to Compose
 * `AndroidEmbeddedExternalSurface` with stacked-alpha shader compositing; [toPremultipliedRgba] remains for
 * frame-0 still extraction fallback and unit tests.
 */
internal object StackedAlpha {
    const val SIDE = 320
    const val GAP = 16
    const val TOTAL_HEIGHT = SIDE * 2 + GAP

    /**
     * AGSL RuntimeShader source for RenderEffect-based stacked-alpha compositing (Android 13+/14+, API 34 minSdk).
     */
    const val AGSL_SHADER = """
        uniform shader image;
        uniform float topRatio;
        uniform float alphaOffset;
        half4 main(float2 coord) {
            float2 rgbCoord = float2(coord.x, coord.y * topRatio);
            float2 alphaCoord = float2(coord.x, alphaOffset + coord.y * topRatio);
            half3 rgb = image.eval(rgbCoord).rgb;
            half a = image.eval(alphaCoord).r;
            return half4(min(rgb, half3(a)), a);
        }
    """

    /**
     * Converts one decoded YUV 4:2:0 frame into [out] as premultiplied RGBA, one int per pixel in memory order
     * R, G, B, A (little-endian `0xAABBGGRR`), which is what [Bitmap.copyPixelsFromBuffer] expects for ARGB_8888.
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
 * Zero-copy hardware mascot player: [MediaCodec] decodes directly into a GPU [SurfaceTexture], and an OES GLES
 * stacked-alpha fragment shader composites premultiplied RGB + alpha onto the Compose surface at up to 120Hz.
 */
internal class MascotSurfaceClip private constructor(
    private val afd: AssetFileDescriptor,
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    private val renderer: StackedAlphaGlRenderer,
    private val decoderSurface: Surface,
    private val surfaceTexture: SurfaceTexture,
) : Closeable {
    private val info = MediaCodec.BufferInfo()
    private val frameAvailable = AtomicBoolean(false)
    private var inputDone = false
    var broken = false
        private set

    init {
        surfaceTexture.setOnFrameAvailableListener {
            frameAvailable.set(true)
        }
    }

    /** Advances decoder by one frame; renders to surface only when [render] is true. */
    fun step(render: Boolean): Boolean {
        if (broken) return false
        return try {
            stepInternal(render)
        } catch (failed: Exception) {
            android.util.Log.w("MascotClip", "surface decoder failed; stopping clip", failed)
            broken = true
            false
        }
    }

    private fun stepInternal(render: Boolean): Boolean {
        repeat(160) {
            if (!inputDone) feed()
            val index = codec.dequeueOutputBuffer(info, 8_000)
            if (index >= 0) {
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0) {
                    if (render) frameAvailable.set(false)
                    codec.releaseOutputBuffer(index, render)
                    if (render) {
                        // Spin-wait briefly for SurfaceTexture frame latch on the same GPU pipeline (usually immediate).
                        var spins = 0
                        while (!frameAvailable.get() && spins < 20) {
                            Thread.sleep(1)
                            spins++
                        }
                        surfaceTexture.updateTexImage()
                        renderer.draw(surfaceTexture)
                    }
                    return true
                }
                codec.releaseOutputBuffer(index, false)
                if (end) return false
            }
        }
        return false
    }

    fun resize(width: Int, height: Int) {
        if (!broken) renderer.resize(width, height)
    }

    fun rewind() {
        try {
            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            codec.flush()
            inputDone = false
        } catch (_: Exception) {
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

    override fun close() {
        runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { extractor.release() }
        runCatching { afd.close() }
        runCatching { decoderSurface.release() }
        runCatching { surfaceTexture.release() }
        runCatching { renderer.release() }
    }

    companion object {
        fun open(
            assets: AssetManager,
            path: String,
            outputSurface: Surface,
            width: Int,
            height: Int,
            software: Boolean = false,
        ): MascotSurfaceClip {
            val afd = assets.openFd(path)
            val extractor = MediaExtractor()
            var renderer: StackedAlphaGlRenderer? = null
            var surfaceTexture: SurfaceTexture? = null
            var decoderSurface: Surface? = null
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                val track = (0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                }
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val mime = format.getString(MediaFormat.KEY_MIME)!!
                val vidW = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else StackedAlpha.SIDE
                val vidH = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else StackedAlpha.TOTAL_HEIGHT

                renderer = StackedAlphaGlRenderer(outputSurface, width, height, vidW, vidH)
                surfaceTexture = SurfaceTexture(renderer.oesTextureId).apply {
                    setDefaultBufferSize(vidW, vidH)
                }
                decoderSurface = Surface(surfaceTexture)
                codec = if (software) MediaCodec.createByCodecName(softwareDecoder(mime)) else MediaCodec.createDecoderByType(mime)
                codec.configure(format, decoderSurface, null, 0)
                codec.start()
                return MascotSurfaceClip(afd, extractor, codec, renderer, decoderSurface, surfaceTexture)
            } catch (failed: Throwable) {
                runCatching { codec?.release() }
                runCatching { decoderSurface?.release() }
                runCatching { surfaceTexture?.release() }
                runCatching { renderer?.release() }
                runCatching { extractor.release() }
                runCatching { afd.close() }
                throw failed
            }
        }

        private fun softwareDecoder(mime: String): String =
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .first { !it.isEncoder && it.isSoftwareOnly && mime in it.supportedTypes }.name
    }
}

/**
 * Minimal EGL14 + GLES 2.0 OES renderer that unpacks StackedAlpha (top RGB premultiplied + gap + bottom luma alpha)
 * directly on the GPU without any CPU YUV readback or Bitmap allocation.
 */
internal class StackedAlphaGlRenderer(
    outputSurface: Surface,
    private var viewWidth: Int,
    private var viewHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
) {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    val oesTextureId: Int

    private var program = 0
    private var aPosLoc = 0
    private var aTexLoc = 0
    private var uTexMatrixLoc = 0
    private var uTopRatioLoc = 0
    private var uAlphaOffsetLoc = 0
    private var uTexLoc = 0

    private val texMatrix = FloatArray(16)
    private val topRatio: Float
    private val alphaOffset: Float

    private val vertexBuf: FloatBuffer
    private val texCoordBuf: FloatBuffer

    init {
        val h = videoHeight.coerceAtLeast(StackedAlpha.SIDE * 2)
        val side = videoWidth.coerceAtLeast(StackedAlpha.SIDE).toFloat()
        topRatio = side / h.toFloat()
        alphaOffset = (side + StackedAlpha.GAP) / h.toFloat()

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("eglGetDisplay failed")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) error("eglInitialize failed")

        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            error("eglChooseConfig failed")
        }
        val config = configs[0]!!
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) error("eglCreateContext failed")

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, outputSurface, surfAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) error("eglCreateWindowSurface failed")

        makeCurrent()

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val vertShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertShader)
        GLES20.glAttachShader(program, fragShader)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertShader)
        GLES20.glDeleteShader(fragShader)

        aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTopRatioLoc = GLES20.glGetUniformLocation(program, "uTopRatio")
        uAlphaOffsetLoc = GLES20.glGetUniformLocation(program, "uAlphaOffset")
        uTexLoc = GLES20.glGetUniformLocation(program, "uTexture")

        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        // Normalized quad UVs (0=top of mascot, 1=bottom of mascot)
        val uvs = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        vertexBuf = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(quad).apply { position(0) }
        texCoordBuf = ByteBuffer.allocateDirect(uvs.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(uvs).apply { position(0) }
    }

    fun resize(width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
    }

    fun draw(surfaceTexture: SurfaceTexture) {
        makeCurrent()
        surfaceTexture.getTransformMatrix(texMatrix)
        GLES20.glViewport(0, 0, viewWidth.coerceAtLeast(1), viewHeight.coerceAtLeast(1))
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(uTexLoc, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES20.glUniform1f(uTopRatioLoc, topRatio)
        GLES20.glUniform1f(uAlphaOffsetLoc, alphaOffset)

        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)
        GLES20.glEnableVertexAttribArray(aTexLoc)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosLoc)
        GLES20.glDisableVertexAttribArray(aTexLoc)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun makeCurrent() {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            error("eglMakeCurrent failed")
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (program != 0) runCatching { GLES20.glDeleteProgram(program) }
            if (oesTextureId != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0) }
            if (eglSurface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
            if (eglContext != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
            runCatching { EGL14.eglTerminate(eglDisplay) }
        }
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vNormUv;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vNormUv = aTexCoord;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vNormUv;
            uniform samplerExternalOES uTexture;
            uniform mat4 uTexMatrix;
            uniform float uTopRatio;
            uniform float uAlphaOffset;
            void main() {
                float rgbY = 1.0 - vNormUv.y * uTopRatio;
                float alphaY = 1.0 - (uAlphaOffset + vNormUv.y * uTopRatio);
                vec2 uvRgb = (uTexMatrix * vec4(vNormUv.x, rgbY, 0.0, 1.0)).xy;
                vec2 uvAlpha = (uTexMatrix * vec4(vNormUv.x, alphaY, 0.0, 1.0)).xy;
                vec3 rgb = texture2D(uTexture, uvRgb).rgb;
                float a = texture2D(uTexture, uvAlpha).r;
                if (a <= 0.004) {
                    gl_FragColor = vec4(0.0);
                } else {
                    gl_FragColor = vec4(min(rgb, vec3(a)), a);
                }
            }
        """
    }
}

/**
 * Single-frame buffer decoder retained ONLY for pre-extracting frame-0 still bitmaps when `still.png` is missing
 * and for offline unit-test verification; continuous animation uses [MascotSurfaceClip].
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

    fun next(out: IntArray?): Boolean = !broken && try { step(out) } catch (failed: Exception) {
        android.util.Log.w("MascotClip", "decoder failed; the clip stops here", failed); broken = true; false
    }

    var broken = false
        private set

    private fun step(out: IntArray?): Boolean {
        repeat(200) {
            if (!inputDone) feed()
            val index = codec.dequeueOutputBuffer(info, 10_000)
            if (index >= 0) {
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0) {
                    if (out != null) {
                        val image = codec.getOutputImage(index)
                        if (image == null) {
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

    fun rewind() {
        try {
            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            codec.flush()
            inputDone = false
        } catch (_: Exception) {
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
        val yOff = crop.top * yp.rowStride + crop.left
        val cOff = (crop.top / 2) * up.rowStride + (crop.left / 2) * up.pixelStride
        if (yOff != 0) y = y.copyOfRange(yOff, y.size)
        if (cOff != 0) { u = u.copyOfRange(cOff, u.size); v = v.copyOfRange(cOff, v.size) }
        StackedAlpha.toPremultipliedRgba(
            y, yp.rowStride, u, v, up.rowStride, up.pixelStride,
            StackedAlpha.SIDE, StackedAlpha.SIDE + StackedAlpha.GAP, out,
        )
    }

    private fun copy(buffer: ByteBuffer, into: ByteArray): ByteArray {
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

        private fun softwareDecoder(mime: String): String =
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .first { !it.isEncoder && it.isSoftwareOnly && mime in it.supportedTypes }.name

        fun bitmap(): Bitmap = Bitmap.createBitmap(StackedAlpha.SIDE, StackedAlpha.SIDE, Bitmap.Config.ARGB_8888)

        fun Bitmap.fill(pixels: IntArray) = copyPixelsFromBuffer(IntBuffer.wrap(pixels))

        /** Zero-copy GPU SurfaceTexture + AndroidEmbeddedExternalSurface path is active on API 34+. */
        fun usesHardwareSurface(): Boolean = true
    }
}
