package dev.pocketagent.appui.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp

/**
 * Unified 24x24 rounded-stroke UI glyph vocabulary backed 100% by Lucide Icons
 * (see [LucideIcons], third_party/lucide-icons/LICENSE, and NOTICE).
 */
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
    /** A clock face: scheduled tasks and timelines. */
    Clock,
    // F9: settings row icons.
    /** A shield with a tick: connection and approval safety. */
    Shield,
    /** A key: model and key. */
    Key,
    /** A painter's palette: appearance. */
    Palette,
    /** A padlock: confirm before sending / lock. */
    Lock,
    /** A phone outline: phone connection & permissions. */
    Screen,
    /** Two chain links: wireless debugging. */
    Link,
    /** An i in a circle: about / info. */
    Info,
    /** A lightning bolt: background care & activity. */
    Bolt,
    /** Sparkles: memory & AI capabilities. */
    Sparkle,
    /** A speaker with two waves: read aloud. */
    Speaker,
    /** An eye: the model sees images. */
    Eye,
    /** A magnifier: search. */
    Search,
    /** Stacked layers: providers / steps / backup. */
    Layers,
    /** U25: a play triangle: carry a stopped task on from where it was. */
    Play,
    /** U25: a raised hand: "I'll do it" (the owner takes the step over). */
    Hand,
    /** Semantic additions so Settings and Drawer never overload unrelated glyphs. */
    /** A folder: granted local folders. */
    Folder,
    /** Repeating cycle arrows: learned routines. */
    Repeat,
    /** A display with play indicator: live screen view. */
    Monitor,
    /** Horizontal sliders: run mode preferences. */
    Sliders,
    /** A pushpin: pin / unpin conversation. */
    Pin,
    /** An archive box: archive conversation. */
    Archive,
    /** A wrench: fix what is missing. */
    Wrench,
    /** A plain app window: an app whose own icon is unavailable. */
    AppWindow,
}

@Composable
fun GlyphIcon(glyph: Glyph, color: Color, modifier: Modifier = Modifier, size: Dp = IconSize.regular, weight: Dp = IconStroke.regular) {
    Canvas(modifier.size(size)) {
        val w = this.size.width
        val s = weight.toPx()
        val grid = w / 24f
        if (grid <= 0f) return@Canvas
        // Clamp effective stroke in 24-unit grid coordinates so small 12-16dp glyphs stay crisp instead of blobbing.
        val gridStroke = (s / grid).coerceIn(1.5f, 2.5f)
        val line = Stroke(gridStroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val primitives = LucideIcons.primitives(glyph)
        scale(grid, grid, pivot = Offset.Zero) {
            primitives.forEach { p ->
                when (p) {
                    is LucideIcons.CompiledPath -> drawPath(p.path, color, style = line)
                    is LucideIcons.CompiledCircle -> {
                        val center = Offset(p.cx, p.cy)
                        if (p.filled) drawCircle(color, p.r, center, style = Fill)
                        drawCircle(color, p.r, center, style = line)
                    }
                    is LucideIcons.CompiledRect -> drawRoundRect(
                        color = color,
                        topLeft = Offset(p.x, p.y),
                        size = Size(p.w, p.h),
                        cornerRadius = CornerRadius(p.rx, p.rx),
                        style = line,
                    )
                }
            }
        }
    }
}
