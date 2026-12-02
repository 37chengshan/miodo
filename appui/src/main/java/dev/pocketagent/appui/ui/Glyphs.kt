package dev.pocketagent.appui.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Small line glyphs standing in for the SF Symbols the iOS app uses (no icon font dependency). */
enum class Glyph {
    Menu, Compose, Plus, Minus, ArrowUp, ArrowDown, Pencil, Stop, Wave, Check, Cross, Back, Chevron, Gear,
    Mic, MicOff, Retry, Phone, Photo, Camera, Document,
    // AUDIT-H-FIX1: the bubble menu gets its own four, so Reply is not also Share and Copy is not "edit".
    /** A bent arrow turning back to the left: reply. */
    Reply,
    /** Two sheets, one behind the other: copy. */
    Copy2,
    /** An I-beam text cursor: select text. */
    TextCursor,
    /** An arrow leaving a box: share. */
    Share,
    /** A clock face at ten past: scheduled tasks. */
    Clock,
    // F9: settings row icons.
    /** A shield with a tick: connection and permissions. */
    Shield,
    /** A key: model and key. */
    Key,
    /** A painter's palette: appearance. */
    Palette,
    /** A padlock: confirm before sending. */
    Lock,
    /** A phone outline: how a task runs (its own screen). */
    Screen,
    /** Two chain links: wireless debugging. */
    Link,
    /** An i in a circle: about. */
    Info,
    /** A lightning bolt: while a task runs. */
    Bolt,
    /** A four-pointed star: the model thinking (Figma A thought block). */
    Sparkle,
    /** A speaker with two waves: read aloud. */
    Speaker,
    /** An eye: the model sees images. */
    Eye,
    /** A magnifier: search. */
    Search,
    /** Three stacked sheets: providers. */
    Layers,
    /** U25: a play triangle: carry a stopped task on from where it was. */
    Play,
    /** U25: a raised hand: "I'll do it" (the owner takes the step over). */
    Hand,
}

@Composable
fun GlyphIcon(glyph: Glyph, color: Color, modifier: Modifier = Modifier, size: Dp = IconSize.regular, weight: Dp = IconStroke.regular) {
    Canvas(modifier.size(size)) {
        val w = this.size.width; val s = weight.toPx()
        // Kubai's line set (MIT) where it has the icon: one drawing hand for the whole app.
        val grid = w / 24f
        val kubai = KubaiLine.layers(glyph, s / grid)
        if (kubai != null) {
            val line = Stroke(s / grid, cap = StrokeCap.Round, join = StrokeJoin.Round)
            scale(grid, grid, pivot = Offset.Zero) {
                kubai.forEach { if (it.solid) drawPath(it.path, color) else drawPath(it.path, color, style = line) }
            }
            return@Canvas
        }
        val stroke = Stroke(s, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (glyph) {
            Glyph.Photo, Glyph.Camera, Glyph.Document -> {
                val isFile = glyph == Glyph.Document
                val top = w * if (isFile) .12f else .23f
                val left = w * if (isFile) .23f else .12f
                drawRoundRect(color, Offset(left, top), androidx.compose.ui.geometry.Size(w - left * 2, w - top * 2),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .09f), style = stroke)
                when (glyph) {
                    Glyph.Photo -> {
                        drawCircle(color, w * .055f, Offset(w * .32f, w * .41f))
                        drawLine(color, Offset(w * .22f, w * .67f), Offset(w * .55f, w * .46f), s, StrokeCap.Round)
                        drawLine(color, Offset(w * .55f, w * .46f), Offset(w * .78f, w * .64f), s, StrokeCap.Round)
                    }
                    Glyph.Camera -> {
                        drawCircle(color, w * .15f, Offset(w * .5f, w * .5f), style = stroke)
                        drawLine(color, Offset(w * .38f, w * .14f), Offset(w * .62f, w * .14f), s, StrokeCap.Round)
                    }
                    else -> for (line in 0..1) {
                        val y = w * (.43f + line * .17f)
                        drawLine(color, Offset(w * .36f, y), Offset(w * .64f, y), s, StrokeCap.Round)
                    }
                }
            }
            Glyph.Menu -> for (i in 0..2) { val y = w * (0.25f + i * 0.25f); drawLine(color, Offset(w * .15f, y), Offset(w * .85f, y), s, StrokeCap.Round) }
            Glyph.Compose -> {
                drawPath(Path().apply { moveTo(w * .5f, w * .15f); lineTo(w * .2f, w * .15f); quadraticTo(w * .12f, w * .15f, w * .12f, w * .23f)
                    lineTo(w * .12f, w * .8f); quadraticTo(w * .12f, w * .88f, w * .2f, w * .88f); lineTo(w * .77f, w * .88f); quadraticTo(w * .85f, w * .88f, w * .85f, w * .8f); lineTo(w * .85f, w * .5f) }, color, style = stroke)
                drawPath(Path().apply { moveTo(w * .42f, w * .58f); lineTo(w * .45f, w * .45f); lineTo(w * .78f, w * .12f); lineTo(w * .91f, w * .25f); lineTo(w * .58f, w * .58f); close() }, color, style = stroke)
            }
            Glyph.Plus -> { drawLine(color, Offset(w * .5f, w * .18f), Offset(w * .5f, w * .82f), s, StrokeCap.Round); drawLine(color, Offset(w * .18f, w * .5f), Offset(w * .82f, w * .5f), s, StrokeCap.Round) }
            Glyph.Minus -> drawLine(color, Offset(w * .2f, w * .5f), Offset(w * .8f, w * .5f), s, StrokeCap.Round)
            Glyph.ArrowUp -> { drawLine(color, Offset(w * .5f, w * .85f), Offset(w * .5f, w * .18f), s, StrokeCap.Round)
                drawPath(Path().apply { moveTo(w * .2f, w * .46f); lineTo(w * .5f, w * .16f); lineTo(w * .8f, w * .46f) }, color, style = stroke) }
            Glyph.ArrowDown -> { drawLine(color, Offset(w * .5f, w * .15f), Offset(w * .5f, w * .82f), s, StrokeCap.Round)
                drawPath(Path().apply { moveTo(w * .2f, w * .54f); lineTo(w * .5f, w * .84f); lineTo(w * .8f, w * .54f) }, color, style = stroke) }
            Glyph.Pencil -> {
                drawLine(color, Offset(w * .22f, w * .78f), Offset(w * .68f, w * .32f), s, StrokeCap.Round)
                drawPath(Path().apply { moveTo(w * .74f, w * .14f); lineTo(w * .86f, w * .26f); lineTo(w * .4f, w * .72f); lineTo(w * .28f, w * .6f); close() }, color, style = stroke)
            }
            Glyph.Stop -> drawRoundRect(color, Offset(w * .25f, w * .25f), Size(w * .5f, w * .5f), CornerRadius(w * .08f))
            Glyph.Wave -> listOf(.3f, .6f, .9f, .6f, .3f).forEachIndexed { i, h -> val x = w * (.18f + i * .16f); drawLine(color, Offset(x, w * (.5f - h * .35f)), Offset(x, w * (.5f + h * .35f)), s, StrokeCap.Round) }
            Glyph.Check -> drawPath(Path().apply { moveTo(w * .2f, w * .52f); lineTo(w * .42f, w * .74f); lineTo(w * .8f, w * .28f) }, color, style = stroke)
            Glyph.Back -> drawPath(Path().apply { moveTo(w * .62f, w * .18f); lineTo(w * .3f, w * .5f); lineTo(w * .62f, w * .82f) }, color, style = stroke)
            Glyph.Mic, Glyph.MicOff -> {
                drawRoundRect(color, Offset(w * .37f, w * .12f), Size(w * .26f, w * .46f), CornerRadius(w * .13f), style = stroke)
                drawPath(Path().apply { moveTo(w * .24f, w * .46f); quadraticTo(w * .24f, w * .72f, w * .5f, w * .72f); quadraticTo(w * .76f, w * .72f, w * .76f, w * .46f) }, color, style = stroke)
                drawLine(color, Offset(w * .5f, w * .72f), Offset(w * .5f, w * .88f), s, StrokeCap.Round)
                if (glyph == Glyph.MicOff) drawLine(color, Offset(w * .18f, w * .14f), Offset(w * .82f, w * .86f), s, StrokeCap.Round)
            }
            // A handset: the spoken conversation's own entry. Drawn as the usual earpiece outline, tilted.
            Glyph.Phone -> {
                drawPath(Path().apply {
                    moveTo(w * .22f, w * .30f); lineTo(w * .30f, w * .20f); lineTo(w * .44f, w * .26f)
                    lineTo(w * .40f, w * .40f); lineTo(w * .60f, w * .60f); lineTo(w * .74f, w * .56f)
                    lineTo(w * .80f, w * .70f); lineTo(w * .70f, w * .80f); lineTo(w * .56f, w * .74f)
                    lineTo(w * .60f, w * .60f)
                }, color, style = stroke)
                drawPath(Path().apply {
                    moveTo(w * .22f, w * .30f); quadraticTo(w * .14f, w * .42f, w * .30f, w * .58f)
                    quadraticTo(w * .44f, w * .74f, w * .60f, w * .60f)
                }, color, style = stroke)
            }
            Glyph.Retry -> {
                drawArc(color, -60f, 300f, false, Offset(w * .2f, w * .2f), Size(w * .6f, w * .6f), style = stroke)
                drawPath(Path().apply { moveTo(w * .66f, w * .12f); lineTo(w * .66f, w * .3f); lineTo(w * .84f, w * .3f) }, color, style = stroke)
            }
            // A reply arrow: a horizontal line that turns down and back, head pointing left.
            Glyph.Reply -> {
                drawPath(Path().apply {
                    moveTo(w * .85f, w * .26f); lineTo(w * .44f, w * .26f)
                    quadraticTo(w * .24f, w * .26f, w * .24f, w * .46f)
                    lineTo(w * .24f, w * .72f)
                }, color, style = stroke)
                drawPath(Path().apply { moveTo(w * .12f, w * .58f); lineTo(w * .24f, w * .74f); lineTo(w * .36f, w * .58f) }, color, style = stroke)
            }
            // Two stacked sheets: the back one offset up and right, the front one complete.
            Glyph.Copy2 -> {
                drawRoundRect(color, Offset(w * .30f, w * .12f), Size(w * .52f, w * .58f), CornerRadius(w * .08f), style = stroke)
                drawRoundRect(color, Offset(w * .16f, w * .30f), Size(w * .52f, w * .58f), CornerRadius(w * .08f), style = stroke)
            }
            // An I-beam: two serifs and a stem.
            Glyph.TextCursor -> {
                drawLine(color, Offset(w * .5f, w * .18f), Offset(w * .5f, w * .82f), s, StrokeCap.Round)
                drawLine(color, Offset(w * .34f, w * .18f), Offset(w * .66f, w * .18f), s, StrokeCap.Round)
                drawLine(color, Offset(w * .34f, w * .82f), Offset(w * .66f, w * .82f), s, StrokeCap.Round)
            }
            // A box with an arrow coming out of its top-right corner.
            Glyph.Share -> {
                drawPath(Path().apply {
                    moveTo(w * .48f, w * .12f); lineTo(w * .18f, w * .12f)
                    quadraticTo(w * .10f, w * .12f, w * .10f, w * .20f)
                    lineTo(w * .10f, w * .80f); quadraticTo(w * .10f, w * .88f, w * .18f, w * .88f)
                    lineTo(w * .78f, w * .88f); quadraticTo(w * .86f, w * .88f, w * .86f, w * .80f)
                    lineTo(w * .86f, w * .52f)
                }, color, style = stroke)
                drawLine(color, Offset(w * .58f, w * .42f), Offset(w * .90f, w * .10f), s, StrokeCap.Round)
                drawPath(Path().apply { moveTo(w * .66f, w * .10f); lineTo(w * .90f, w * .10f); lineTo(w * .90f, w * .34f) }, color, style = stroke)
            }
            Glyph.Chevron -> drawPath(Path().apply { moveTo(w * .4f, w * .22f); lineTo(w * .66f, w * .5f); lineTo(w * .4f, w * .78f) }, color, style = stroke)
            Glyph.Clock -> {
                drawCircle(color, w * .38f, Offset(w / 2, w / 2), style = stroke)
                drawLine(color, Offset(w / 2, w / 2), Offset(w / 2, w * .27f), s, StrokeCap.Round)
                drawLine(color, Offset(w / 2, w / 2), Offset(w * .67f, w * .6f), s, StrokeCap.Round)
            }
            Glyph.Gear -> {
                drawCircle(color, w * .17f, Offset(w / 2, w / 2), style = stroke)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0); val c = kotlin.math.cos(a).toFloat(); val sn = kotlin.math.sin(a).toFloat()
                    drawLine(color, Offset(w / 2 + c * w * .3f, w / 2 + sn * w * .3f), Offset(w / 2 + c * w * .42f, w / 2 + sn * w * .42f), s * 1.4f, StrokeCap.Round)
                }
                drawCircle(color, w * .3f, Offset(w / 2, w / 2), style = stroke)
            }
            Glyph.Shield -> {
                drawPath(Path().apply {
                    moveTo(w * .5f, w * .1f); lineTo(w * .82f, w * .22f); lineTo(w * .82f, w * .46f)
                    quadraticTo(w * .82f, w * .76f, w * .5f, w * .9f); quadraticTo(w * .18f, w * .76f, w * .18f, w * .46f)
                    lineTo(w * .18f, w * .22f); close()
                }, color, style = stroke)
                drawPath(Path().apply { moveTo(w * .36f, w * .5f); lineTo(w * .46f, w * .6f); lineTo(w * .65f, w * .4f) }, color, style = stroke)
            }
            Glyph.Key -> {
                drawCircle(color, w * .17f, Offset(w * .32f, w * .5f), style = stroke)
                drawLine(color, Offset(w * .49f, w * .5f), Offset(w * .88f, w * .5f), s, StrokeCap.Round)
                drawLine(color, Offset(w * .74f, w * .5f), Offset(w * .74f, w * .66f), s, StrokeCap.Round)
                drawLine(color, Offset(w * .86f, w * .5f), Offset(w * .86f, w * .62f), s, StrokeCap.Round)
            }
            Glyph.Palette -> {
                drawPath(Path().apply {
                    moveTo(w * .5f, w * .12f); quadraticTo(w * .88f, w * .12f, w * .88f, w * .46f)
                    quadraticTo(w * .88f, w * .62f, w * .7f, w * .62f); lineTo(w * .6f, w * .62f)
                    quadraticTo(w * .5f, w * .62f, w * .54f, w * .74f); quadraticTo(w * .58f, w * .88f, w * .46f, w * .88f)
                    quadraticTo(w * .12f, w * .86f, w * .12f, w * .5f); quadraticTo(w * .12f, w * .12f, w * .5f, w * .12f); close()
                }, color, style = stroke)
                drawCircle(color, w * .055f, Offset(w * .34f, w * .42f)); drawCircle(color, w * .055f, Offset(w * .5f, w * .3f))
                drawCircle(color, w * .055f, Offset(w * .67f, w * .38f))
            }
            Glyph.Lock -> {
                drawRoundRect(color, Offset(w * .2f, w * .44f), Size(w * .6f, w * .44f), CornerRadius(w * .08f), style = stroke)
                drawArc(color, 180f, 180f, false, Offset(w * .32f, w * .16f), Size(w * .36f, w * .4f), style = stroke)
                drawLine(color, Offset(w * .32f, w * .36f), Offset(w * .32f, w * .44f), s, StrokeCap.Round)
                drawLine(color, Offset(w * .68f, w * .36f), Offset(w * .68f, w * .44f), s, StrokeCap.Round)
            }
            Glyph.Screen -> {
                drawRoundRect(color, Offset(w * .26f, w * .1f), Size(w * .48f, w * .8f), CornerRadius(w * .1f), style = stroke)
                drawLine(color, Offset(w * .44f, w * .78f), Offset(w * .56f, w * .78f), s, StrokeCap.Round)
            }
            Glyph.Link -> {
                rotate(-45f, Offset(w / 2, w / 2)) {
                    drawRoundRect(color, Offset(w * .06f, w * .36f), Size(w * .48f, w * .28f), CornerRadius(w * .14f), style = stroke)
                    drawRoundRect(color, Offset(w * .46f, w * .36f), Size(w * .48f, w * .28f), CornerRadius(w * .14f), style = stroke)
                }
            }
            Glyph.Info -> {
                drawCircle(color, w * .38f, Offset(w / 2, w / 2), style = stroke)
                drawLine(color, Offset(w * .5f, w * .46f), Offset(w * .5f, w * .7f), s, StrokeCap.Round)
                drawCircle(color, s * .7f, Offset(w * .5f, w * .32f))
            }
            Glyph.Bolt -> drawPath(Path().apply {
                moveTo(w * .56f, w * .1f); lineTo(w * .24f, w * .56f); lineTo(w * .48f, w * .56f)
                lineTo(w * .42f, w * .9f); lineTo(w * .76f, w * .42f); lineTo(w * .52f, w * .42f); close()
            }, color, style = stroke)
            Glyph.Eye -> {
                drawPath(Path().apply {
                    moveTo(w * .08f, w * .5f); quadraticTo(w * .5f, w * .1f, w * .92f, w * .5f); quadraticTo(w * .5f, w * .9f, w * .08f, w * .5f); close()
                }, color, style = stroke)
                drawCircle(color, w * .12f, Offset(w * .5f, w * .5f), style = stroke)
            }
            Glyph.Search -> {
                drawCircle(color, w * .27f, Offset(w * .44f, w * .44f), style = stroke)
                drawLine(color, Offset(w * .64f, w * .64f), Offset(w * .86f, w * .86f), stroke.width, cap = StrokeCap.Round)
            }
            Glyph.Layers -> {
                drawPath(Path().apply { moveTo(w * .5f, w * .14f); lineTo(w * .9f, w * .34f); lineTo(w * .5f, w * .54f); lineTo(w * .1f, w * .34f); close() }, color, style = stroke)
                drawPath(Path().apply { moveTo(w * .1f, w * .5f); lineTo(w * .5f, w * .7f); lineTo(w * .9f, w * .5f) }, color, style = stroke)
                drawPath(Path().apply { moveTo(w * .1f, w * .66f); lineTo(w * .5f, w * .86f); lineTo(w * .9f, w * .66f) }, color, style = stroke)
            }
            Glyph.Play -> drawPath(Path().apply { moveTo(w * .32f, w * .2f); lineTo(w * .8f, w * .5f); lineTo(w * .32f, w * .8f); close() }, color, style = stroke)
            Glyph.Hand -> {
                listOf(.34f to .3f, .47f to .2f, .6f to .24f, .73f to .34f).forEach { (x, top) -> drawLine(color, Offset(w * x, w * top), Offset(w * x, w * .56f), s, StrokeCap.Round) }
                drawPath(Path().apply {
                    moveTo(w * .34f, w * .56f); lineTo(w * .2f, w * .46f)
                    moveTo(w * .34f, w * .56f); quadraticTo(w * .34f, w * .88f, w * .56f, w * .88f); quadraticTo(w * .73f, w * .88f, w * .73f, w * .66f); lineTo(w * .73f, w * .56f)
                }, color, style = stroke)
            }
            Glyph.Speaker -> {
                drawPath(Path().apply {
                    moveTo(w * .14f, w * .38f); lineTo(w * .3f, w * .38f); lineTo(w * .5f, w * .2f)
                    lineTo(w * .5f, w * .8f); lineTo(w * .3f, w * .62f); lineTo(w * .14f, w * .62f); close()
                }, color, style = stroke)
                drawArc(color, -45f, 90f, false, Offset(w * .44f, w * .34f), androidx.compose.ui.geometry.Size(w * .32f, w * .32f), style = stroke)
                drawArc(color, -50f, 100f, false, Offset(w * .36f, w * .18f), androidx.compose.ui.geometry.Size(w * .6f, w * .64f), style = stroke)
            }
            Glyph.Sparkle -> drawPath(Path().apply {
                val c = w * .5f
                moveTo(c, w * .06f); quadraticTo(c, c, w * .94f, c); quadraticTo(c, c, c, w * .94f)
                quadraticTo(c, c, w * .06f, c); quadraticTo(c, c, c, w * .06f); close()
            }, color)
            Glyph.Cross -> { drawLine(color, Offset(w * .25f, w * .25f), Offset(w * .75f, w * .75f), s, StrokeCap.Round); drawLine(color, Offset(w * .75f, w * .25f), Offset(w * .25f, w * .75f), s, StrokeCap.Round) }
        }
    }
}
