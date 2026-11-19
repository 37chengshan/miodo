package dev.pocketagent.appui.proto

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import dev.pocketagent.agent.Tap

/**
 * Pictures for the gallery's live window (`--ez fake true`): a plain, made-up messaging app drawn on a canvas, one
 * picture per scripted step, so the floating window, the viewer and the tap ring can be checked without a device.
 * Not any real app's look.
 */
object FakeFrames {
    private const val W = 540
    private const val H = 1200

    /** The picture after [step] and where the agent tapped to get there (fractions). */
    fun at(step: Int, sc: Script): Pair<Bitmap, Tap?> = when (step) {
        0 -> list(sc) to null
        1 -> chat(sc, typed = null) to Tap(.5f, .245f)
        2 -> popup(sc) to null
        3 -> chat(sc, typed = null) to Tap(.833f, .3f)
        4 -> chat(sc, typed = sc.body) to Tap(.45f, .945f)
        else -> chat(sc, typed = null, sent = sc.body) to Tap(.9f, .945f)
    }

    private fun base(title: String, back: Boolean): Pair<Bitmap, Canvas> {
        val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.rgb(242, 242, 245))
        val bar = Paint().apply { color = Color.WHITE }
        c.drawRect(0f, 0f, W.toFloat(), 120f, bar)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 20, 24); textSize = 30f; isFakeBoldText = true; textAlign = Paint.Align.CENTER }
        c.drawText(title, W / 2f, 92f, text)
        if (back) c.drawText("‹", 34f, 94f, text.apply { textSize = 44f })
        return b to c
    }

    private fun list(sc: Script): Bitmap {
        val (b, c) = base(sc.app, back = false)
        val names = listOf(sc.to, "Alex", "Team", "Lin", "Sam", "Notes")
        val row = Paint().apply { color = Color.WHITE }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        val name = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 20, 24); textSize = 27f }
        val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(140, 140, 150); textSize = 21f }
        names.forEachIndexed { i, n ->
            val top = 240f + i * 118f
            c.drawRect(0f, top, W.toFloat(), top + 116f, row)
            dot.color = listOf(0xFFE9A4B8, 0xFF9CC3F0, 0xFFB7DDB0, 0xFFF3D19A, 0xFFC9B8F0, 0xFFA8D8D8)[i].toInt()
            c.drawCircle(70f, top + 58f, 36f, dot)
            c.drawText(n, 128f, top + 52f, name)
            c.drawText("…", 128f, top + 88f, sub)
        }
        return b
    }

    private fun chat(sc: Script, typed: String?, sent: String? = null): Bitmap {
        val (b, c) = base(sc.to, back = true)
        val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        c.drawRoundRect(RectF(40f, 200f, 360f, 270f), 22f, 22f, bubble)
        c.drawRoundRect(RectF(40f, 290f, 300f, 360f), 22f, 22f, bubble)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 20, 24); textSize = 24f }
        if (sent != null) {
            val mine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(170, 210, 255) }
            c.drawRoundRect(RectF(130f, 400f, 500f, 490f), 22f, 22f, mine)
            c.drawText(sent.take(14), 150f, 455f, text)
        }
        val field = Paint().apply { color = Color.WHITE }
        c.drawRect(0f, 1090f, W.toFloat(), H.toFloat(), field)
        val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(238, 238, 242) }
        c.drawRoundRect(RectF(24f, 1110f, 420f, 1176f), 18f, 18f, box)
        if (typed != null) c.drawText(typed.take(13), 40f, 1152f, text)
        val send = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (typed != null) Color.rgb(0, 122, 255) else Color.rgb(200, 200, 208) }
        c.drawRoundRect(RectF(436f, 1110f, 516f, 1176f), 18f, 18f, send)
        return b
    }

    private fun popup(sc: Script): Bitmap {
        val b = chat(sc, typed = null)
        val c = Canvas(b)
        c.drawColor(Color.argb(140, 0, 0, 0))
        val card = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        c.drawRoundRect(RectF(70f, 380f, 470f, 760f), 28f, 28f, card)
        val ad = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 196, 120) }
        c.drawRoundRect(RectF(100f, 410f, 440f, 640f), 18f, 18f, ad)
        val x = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 40f; textAlign = Paint.Align.CENTER }
        c.drawCircle(450f, 360f, 26f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(60, 60, 66) })
        c.drawText("×", 450f, 374f, x)
        return b
    }
}
