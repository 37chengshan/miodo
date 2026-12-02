/*
 * Line icons from Lucide Icons (https://github.com/lucide-icons/lucide, commit 112d063fbdd460e903e6517e6b28d1aa33857310),
 * icons/<name>.svg, ISC License (with Feather-derived icons under MIT) — see third_party/lucide-icons/LICENSE
 * and NOTICE. Generated directly from the official 24x24 Lucide SVG primitives with zero hand-drawn overrides.
 */
package dev.pocketagent.appui.ui

import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.PathParser

internal object LucideIcons {
    sealed interface Primitive
    class P(val d: String) : Primitive
    class C(val cx: Float, val cy: Float, val r: Float, val filled: Boolean = false) : Primitive
    class R(val x: Float, val y: Float, val w: Float, val h: Float, val rx: Float = 0f) : Primitive

    sealed interface Compiled
    class CompiledPath(val path: Path) : Compiled
    class CompiledCircle(val cx: Float, val cy: Float, val r: Float, val filled: Boolean) : Compiled
    class CompiledRect(val x: Float, val y: Float, val w: Float, val h: Float, val rx: Float) : Compiled

    private val cache = HashMap<Glyph, List<Compiled>>()

    fun primitives(glyph: Glyph): List<Compiled> = synchronized(cache) {
        cache.getOrPut(glyph) {
            icons.getValue(glyph).map { p ->
                when (p) {
                    is P -> CompiledPath(PathParser().parsePathString(p.d).toPath())
                    is C -> CompiledCircle(p.cx, p.cy, p.r, p.filled)
                    is R -> CompiledRect(p.x, p.y, p.w, p.h, p.rx)
                }
            }
        }
    }

    internal val upstreamNames: Map<Glyph, String> = mapOf(
        Glyph.Menu to "menu",
        Glyph.Compose to "square-pen",
        Glyph.Plus to "plus",
        Glyph.Minus to "minus",
        Glyph.ArrowUp to "arrow-up",
        Glyph.ArrowDown to "arrow-down",
        Glyph.Pencil to "pencil",
        Glyph.Stop to "square",
        Glyph.Wave to "audio-lines",
        Glyph.Check to "check",
        Glyph.Cross to "x",
        Glyph.Back to "chevron-left",
        Glyph.Chevron to "chevron-right",
        Glyph.Gear to "settings",
        Glyph.Mic to "mic",
        Glyph.MicOff to "mic-off",
        Glyph.Retry to "rotate-cw",
        Glyph.Phone to "phone",
        Glyph.Photo to "image",
        Glyph.Camera to "camera",
        Glyph.Document to "file-text",
        Glyph.Reply to "reply",
        Glyph.Copy2 to "copy",
        Glyph.TextCursor to "text-cursor",
        Glyph.Share to "share",
        Glyph.Clock to "clock",
        Glyph.Shield to "shield-check",
        Glyph.Key to "key-round",
        Glyph.Palette to "palette",
        Glyph.Lock to "lock",
        Glyph.Screen to "smartphone",
        Glyph.Link to "link",
        Glyph.Info to "info",
        Glyph.Bolt to "zap",
        Glyph.Sparkle to "sparkles",
        Glyph.Speaker to "volume-2",
        Glyph.Eye to "eye",
        Glyph.Search to "search",
        Glyph.Layers to "layers",
        Glyph.Play to "play",
        Glyph.Hand to "hand",
        Glyph.Folder to "folder",
        Glyph.Repeat to "repeat",
        Glyph.Monitor to "monitor-play",
        Glyph.Sliders to "sliders-horizontal",
        Glyph.Pin to "pin",
        Glyph.Archive to "archive",
        Glyph.Wrench to "wrench",
        Glyph.AppWindow to "app-window",
    )

    private val icons: Map<Glyph, List<Primitive>> = mapOf(
        Glyph.Menu to listOf(P("M4 5h16"), P("M4 12h16"), P("M4 19h16")), // menu
        Glyph.Compose to listOf(P("M12 3H5a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7"), P("M18.375 2.625a1 1 0 0 1 3 3l-9.013 9.014a2 2 0 0 1-.853.505l-2.873.84a.5.5 0 0 1-.62-.62l.84-2.873a2 2 0 0 1 .506-.852z")), // square-pen
        Glyph.Plus to listOf(P("M5 12h14"), P("M12 5v14")), // plus
        Glyph.Minus to listOf(P("M5 12h14")), // minus
        Glyph.ArrowUp to listOf(P("m5 12 7-7 7 7"), P("M12 19V5")), // arrow-up
        Glyph.ArrowDown to listOf(P("M12 5v14"), P("m19 12-7 7-7-7")), // arrow-down
        Glyph.Pencil to listOf(P("M21.174 6.812a1 1 0 0 0-3.986-3.987L3.842 16.174a2 2 0 0 0-.5.83l-1.321 4.352a.5.5 0 0 0 .623.622l4.353-1.32a2 2 0 0 0 .83-.497z"), P("m15 5 4 4")), // pencil
        Glyph.Stop to listOf(R(3f, 3f, 18f, 18f, 2f)), // square
        Glyph.Wave to listOf(P("M2 10v3"), P("M6 6v11"), P("M10 3v18"), P("M14 8v7"), P("M18 5v13"), P("M22 10v3")), // audio-lines
        Glyph.Check to listOf(P("M20 6 9 17l-5-5")), // check
        Glyph.Cross to listOf(P("M18 6 6 18"), P("m6 6 12 12")), // x
        Glyph.Back to listOf(P("m15 18-6-6 6-6")), // chevron-left
        Glyph.Chevron to listOf(P("m9 18 6-6-6-6")), // chevron-right
        Glyph.Gear to listOf(P("M9.671 4.136a2.34 2.34 0 0 1 4.659 0 2.34 2.34 0 0 0 3.319 1.915 2.34 2.34 0 0 1 2.33 4.033 2.34 2.34 0 0 0 0 3.831 2.34 2.34 0 0 1-2.33 4.033 2.34 2.34 0 0 0-3.319 1.915 2.34 2.34 0 0 1-4.659 0 2.34 2.34 0 0 0-3.32-1.915 2.34 2.34 0 0 1-2.33-4.033 2.34 2.34 0 0 0 0-3.831A2.34 2.34 0 0 1 6.35 6.051a2.34 2.34 0 0 0 3.319-1.915"), C(12f, 12f, 3f)), // settings
        Glyph.Mic to listOf(P("M12 19v3"), P("M19 10v2a7 7 0 0 1-14 0v-2"), R(9f, 2f, 6f, 13f, 3f)), // mic
        Glyph.MicOff to listOf(P("M12 19v3"), P("M15 9.34V5a3 3 0 0 0-5.68-1.33"), P("M16.95 16.95A7 7 0 0 1 5 12v-2"), P("M18.89 13.23A7 7 0 0 0 19 12v-2"), P("m2 2 20 20"), P("M9 9v3a3 3 0 0 0 5.12 2.12")), // mic-off
        Glyph.Retry to listOf(P("M21 12a9 9 0 1 1-9-9c2.52 0 4.93 1 6.74 2.74L21 8"), P("M21 3v5h-5")), // rotate-cw
        Glyph.Phone to listOf(P("M13.832 16.568a1 1 0 0 0 1.213-.303l.355-.465A2 2 0 0 1 17 15h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2A18 18 0 0 1 2 4a2 2 0 0 1 2-2h3a2 2 0 0 1 2 2v3a2 2 0 0 1-.8 1.6l-.468.351a1 1 0 0 0-.292 1.233 14 14 0 0 0 6.392 6.384")), // phone
        Glyph.Photo to listOf(R(3f, 3f, 18f, 18f, 2f), C(9f, 9f, 2f), P("m21 15-3.086-3.086a2 2 0 0 0-2.828 0L6 21")), // image
        Glyph.Camera to listOf(P("M13.997 4a2 2 0 0 1 1.76 1.05l.486.9A2 2 0 0 0 18.003 7H20a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2h1.997a2 2 0 0 0 1.759-1.048l.489-.904A2 2 0 0 1 10.004 4z"), C(12f, 13f, 3f)), // camera
        Glyph.Document to listOf(P("M6 22a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h8a2.4 2.4 0 0 1 1.704.706l3.588 3.588A2.4 2.4 0 0 1 20 8v12a2 2 0 0 1-2 2z"), P("M14 2v5a1 1 0 0 0 1 1h5"), P("M10 9H8"), P("M16 13H8"), P("M16 17H8")), // file-text
        Glyph.Reply to listOf(P("M20 18v-2a4 4 0 0 0-4-4H4"), P("m9 17-5-5 5-5")), // reply
        Glyph.Copy2 to listOf(R(8f, 8f, 14f, 14f, 2f), P("M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2")), // copy
        Glyph.TextCursor to listOf(P("M17 22h-1a4 4 0 0 1-4-4V6a4 4 0 0 1 4-4h1"), P("M7 22h1a4 4 0 0 0 4-4"), P("M7 2h1a4 4 0 0 1 4 4")), // text-cursor
        Glyph.Share to listOf(P("M12 2v13"), P("m16 6-4-4-4 4"), P("M4 12v8a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-8")), // share
        Glyph.Clock to listOf(C(12f, 12f, 10f), P("M12 6v6l4 2")), // clock
        Glyph.Shield to listOf(P("M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"), P("m9 12 2 2 4-4")), // shield-check
        Glyph.Key to listOf(P("M2.586 17.414A2 2 0 0 0 2 18.828V21a1 1 0 0 0 1 1h3a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h1a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h.172a2 2 0 0 0 1.414-.586l.814-.814a6.5 6.5 0 1 0-4-4z"), C(16.5f, 7.5f, 0.5f, filled = true)), // key-round
        Glyph.Palette to listOf(P("M12 22a1 1 0 0 1 0-20 10 9 0 0 1 10 9 5 5 0 0 1-5 5h-2.25a1.75 1.75 0 0 0-1.4 2.8l.3.4a1.75 1.75 0 0 1-1.4 2.8z"), C(13.5f, 6.5f, 0.5f, filled = true), C(17.5f, 10.5f, 0.5f, filled = true), C(6.5f, 12.5f, 0.5f, filled = true), C(8.5f, 7.5f, 0.5f, filled = true)), // palette
        Glyph.Lock to listOf(R(3f, 11f, 18f, 11f, 2f), P("M7 11V7a5 5 0 0 1 10 0v4")), // lock
        Glyph.Screen to listOf(R(6f, 2f, 12f, 20f, 2f), P("M12 18h.01")), // smartphone
        Glyph.Link to listOf(P("m11 6 1.5-1.5a5 5 0 0 1 8.415 3.51A5 5 0 0 1 19.5 11.5L18 13"), P("m13 18-1.5 1.5a5 5 0 0 1-8.415-3.51A5 5 0 0 1 4.5 12.5L6 11"), P("m9 15 6-6")), // link
        Glyph.Info to listOf(C(12f, 12f, 10f), P("M12 16v-4"), P("M12 8h.01")), // info
        Glyph.Bolt to listOf(P("M15.914 4a1.5 1.5 0 0 0-2.474-1.561l-9 9A1.5 1.5 0 0 0 5.5 14h4.002a.5.5 0 0 1 .471.666L8.086 20a1.5 1.5 0 0 0 2.475 1.56l9-9A1.5 1.5 0 0 0 18.5 10h-3.997a.5.5 0 0 1-.472-.667z")), // zap
        Glyph.Sparkle to listOf(P("M11.017 2.814a1 1 0 0 1 1.966 0l1.051 5.558a2 2 0 0 0 1.594 1.594l5.558 1.051a1 1 0 0 1 0 1.966l-5.558 1.051a2 2 0 0 0-1.594 1.594l-1.051 5.558a1 1 0 0 1-1.966 0l-1.051-5.558a2 2 0 0 0-1.594-1.594l-5.558-1.051a1 1 0 0 1 0-1.966l5.558-1.051a2 2 0 0 0 1.594-1.594z"), P("M20 2v4"), P("M22 4h-4"), C(4f, 20f, 2f)), // sparkles
        Glyph.Speaker to listOf(P("M11 4.702a.705.705 0 0 0-1.203-.498L6.413 7.587A1.4 1.4 0 0 1 5.416 8H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.416a1.4 1.4 0 0 1 .997.413l3.383 3.384A.705.705 0 0 0 11 19.298z"), P("M16 9a5 5 0 0 1 0 6"), P("M19.364 18.364a9 9 0 0 0 0-12.728")), // volume-2
        Glyph.Eye to listOf(P("M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0"), C(12f, 12f, 3f)), // eye
        Glyph.Search to listOf(P("m21 21-4.34-4.34"), C(11f, 11f, 8f)), // search
        Glyph.Layers to listOf(P("M12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83z"), P("M2 12a1 1 0 0 0 .58.91l8.6 3.91a2 2 0 0 0 1.65 0l8.58-3.9A1 1 0 0 0 22 12"), P("M2 17a1 1 0 0 0 .58.91l8.6 3.91a2 2 0 0 0 1.65 0l8.58-3.9A1 1 0 0 0 22 17")), // layers
        Glyph.Play to listOf(P("M5 5a2 2 0 0 1 3.008-1.728l11.997 6.998a2 2 0 0 1 .003 3.458l-12 7A2 2 0 0 1 5 19z")), // play
        Glyph.Hand to listOf(P("M18 11V6a2 2 0 0 0-2-2 2 2 0 0 0-2 2"), P("M14 10V4a2 2 0 0 0-2-2 2 2 0 0 0-2 2v2"), P("M10 10.5V6a2 2 0 0 0-2-2 2 2 0 0 0-2 2v8"), P("M18 8a2 2 0 1 1 4 0v6a8 8 0 0 1-8 8h-2c-2.8 0-4.5-.86-5.99-2.34l-3.6-3.6a2 2 0 0 1 2.83-2.82L7 15")), // hand
        Glyph.Folder to listOf(P("M20 20a2 2 0 0 0 2-2V8a2 2 0 0 0-2-2h-7.9a2 2 0 0 1-1.69-.9L9.6 3.9A2 2 0 0 0 7.93 3H4a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2Z")), // folder
        Glyph.Repeat to listOf(P("m17 2 4 4-4 4"), P("M3 11v-1a4 4 0 0 1 4-4h14"), P("m7 22-4-4 4-4"), P("M21 13v1a4 4 0 0 1-4 4H3")), // repeat
        Glyph.Monitor to listOf(P("M15.033 9.44a.647.647 0 0 1 0 1.12l-4.065 2.352a.645.645 0 0 1-.968-.56V7.648a.645.645 0 0 1 .967-.56z"), P("M12 17v4"), P("M8 21h8"), R(2f, 3f, 20f, 14f, 2f)), // monitor-play
        Glyph.Sliders to listOf(P("M10 5H3"), P("M12 19H3"), P("M14 3v4"), P("M16 17v4"), P("M21 12h-9"), P("M21 19h-5"), P("M21 5h-7"), P("M8 10v4"), P("M8 12H3")), // sliders-horizontal
        Glyph.Pin to listOf(P("M12 17v5"), P("M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z")), // pin
        Glyph.Archive to listOf(R(2f, 3f, 20f, 5f, 1f), P("M4 8v11a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8"), P("M10 12h4")), // archive
        Glyph.Wrench to listOf(P("M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.106-3.105c.32-.322.863-.22.983.218a6 6 0 0 1-8.259 7.057l-7.91 7.91a1 1 0 0 1-2.999-3l7.91-7.91a6 6 0 0 1 7.057-8.259c.438.12.54.662.219.984z")), // wrench
        Glyph.AppWindow to listOf(R(2f, 4f, 20f, 16f, 2f), P("M10 4v4"), P("M2 8h20"), P("M6 4v4")), // app-window
    )
}
