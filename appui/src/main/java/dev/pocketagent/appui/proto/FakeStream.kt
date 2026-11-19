package dev.pocketagent.appui.proto

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.Surface
import dev.pocketagent.agent.LiveStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Gallery video: draws the scripted picture at the owner's frame rate with a small dot sweeping across the bottom,
 * so 30 against 120 fps can be seen on the device. The real stream decodes the helper's video instead.
 */
class FakeStream(override val width: Int = 540, override val height: Int = 1200) : LiveStream {
    @Volatile var picture: Bitmap? = null
    @Volatile private var fps = 60
    private val surfaces = CopyOnWriteArrayList<Surface>()
    private var thread: Thread? = null

    override fun setFps(fps: Int) { this.fps = fps.coerceIn(1, 120) }

    @Synchronized override fun attach(surface: Surface) {
        surfaces += surface
        if (thread == null) thread = Thread(::loop, "fake-stream").also { it.isDaemon = true; it.start() }
    }

    @Synchronized override fun detach(surface: Surface) {
        surfaces -= surface
        if (surfaces.isEmpty()) { thread?.interrupt(); thread = null }
    }

    private fun loop() {
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 122, 255) }
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(160, 0, 0, 0); textSize = 26f }
        val start = System.nanoTime()
        try {
            while (!Thread.currentThread().isInterrupted) {
                val frameStart = System.nanoTime()
                val p = ((frameStart - start) / 1e9 % 1.5 / 1.5).toFloat()
                for (s in surfaces) {
                    if (!s.isValid) continue
                    val c = runCatching { s.lockHardwareCanvas() }.getOrNull() ?: continue
                    try {
                        c.drawColor(Color.BLACK)
                        val dst = Rect(0, 0, c.width, c.height)
                        picture?.let { c.drawBitmap(it, null, dst, null) }
                        c.drawCircle(c.width * (.1f + .8f * p), c.height * .87f, c.width * .025f, dot)
                        label.textSize = c.width * .05f
                        c.drawText("${fps} fps", c.width * .06f, c.height * .83f, label)
                    } finally { runCatching { s.unlockCanvasAndPost(c) } }
                }
                val left = 1_000_000_000L / fps - (System.nanoTime() - frameStart)
                if (left > 0) Thread.sleep(left / 1_000_000, (left % 1_000_000).toInt())
            }
        } catch (_: InterruptedException) { }
    }
}
