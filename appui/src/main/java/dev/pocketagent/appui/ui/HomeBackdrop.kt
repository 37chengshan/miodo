package dev.pocketagent.appui.ui

import android.graphics.RuntimeShader
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlin.math.cos
import kotlin.math.PI

/*
 * Ported from Poki iOS `Chat/HomeBackdrop.swift` (AGPL-3.0). The design table's points and colours are
 * unchanged; SwiftUI's MeshGradient is replaced by an AGSL shader that interpolates the same 4x5 grid
 * (rows piecewise-linear across, colours smoothstepped, i.e. smoothsColors). Point motion from
 * rryam/MeshingKit PointAnimation (MIT, Copyright (c) 2024 Rudrank Riyam) as carried over by Poki.
 */

private class PointMotion(val index: Int, val x: Boolean, val amplitude: Float, val frequency: Double = 1.0, val phase: Double = 0.0)

private fun breath(row: Int, a: Float) = (0 until 4).map { PointMotion(row * 4 + it, false, a) }

private object HomeBreath {
    const val period = 7.5
    const val rise = 0.11f
    const val flow = 0.15f
    const val glow = 0.09
    private fun sway(row: Int, f: Double, ph: Double, own: List<Pair<Double, Double>>) = own.flatMapIndexed { col, alone ->
        val i = row * 4 + 1 + col
        listOf(PointMotion(i, true, flow * 0.75f, f, ph), PointMotion(i, true, flow * 0.25f, alone.first, alone.second))
    }
    val motion = breath(1, rise * 0.45f) + breath(2, rise * 0.8f) + breath(3, rise) +
        sway(2, 0.62, 0.0, listOf(0.83 to 1.0, 0.91 to 3.0)) +
        sway(3, 0.71, 2.0, listOf(0.77 to 5.0, 0.87 to 2.4)) +
        sway(4, 0.53, 4.1, listOf(0.67 to 0.7, 0.59 to 3.6)) +
        listOf(PointMotion(9, false, 0.02f, 0.79, 1.0), PointMotion(10, false, 0.02f, 0.93, 3.0),
            PointMotion(13, false, 0.02f, 0.69, 5.0), PointMotion(14, false, 0.02f, 0.97, 2.4))
}

private class LightMesh(
    val rows: List<List<Float>>, val darkDrop: Float, val light: LongArray, val dark: LongArray,
    val period: Double, val motion: List<PointMotion>, val glow: Double = 0.0,
) {
    fun points(out: FloatArray, t: Double, drift: Float, isDark: Boolean) {
        for (r in 0 until 5) for (c in 0 until 4) {
            val drop = if (isDark && (r == 2 || r == 3)) darkDrop else 0f
            out[(r * 4 + c) * 2] = across[r][c]; out[(r * 4 + c) * 2 + 1] = rows[r][c] + drop
        }
        if (drift > 0f) {
            val turn = t * 2 * PI / period
            for (m in motion) {
                val v = m.amplitude * drift * cos(turn * m.frequency + m.phase).toFloat()
                out[m.index * 2 + (if (m.x) 0 else 1)] += v
            }
        }
    }
    fun strength(t: Double, drift: Float) = (1 - drift * glow * (1 - cos(t * 2 * PI / period - PI / 2))).toFloat()

    companion object {
        val across = listOf(listOf(0f, .34f, .67f, 1f), listOf(0f, .34f, .67f, 1f), listOf(0f, .32f, .70f, 1f), listOf(0f, .36f, .67f, 1f), listOf(0f, .34f, .67f, 1f))
        val home = LightMesh(
            listOf(listOf(0f, 0f, 0f, 0f), listOf(.42f, .44f, .41f, .43f), listOf(.56f, .60f, .55f, .59f), listOf(.76f, .80f, .75f, .81f), listOf(1f, 1f, 1f, 1f)), 0.02f,
            longArrayOf(0xF5F7FA, 0xF5F7FA, 0xF5F7FA, 0xF5F7FA, 0xF5F7FA, 0xF5F7FA, 0xF5F7FA, 0xF5F7FA,
                0xE4F0FC, 0xEDF3FB, 0xEAEEFB, 0xF0F2FA, 0xA6D6FA, 0xB2D1FD, 0xB6C4FB, 0xC6CCF8, 0x4AB2F7, 0x3A8CFE, 0x4878F6, 0x6C80F0),
            longArrayOf(0x05070D, 0x05070D, 0x05070D, 0x05070D, 0x05070D, 0x05070D, 0x05070D, 0x05070D,
                0x06101F, 0x071226, 0x08102A, 0x070C1C, 0x0B3C8A, 0x0C4FC0, 0x173FB0, 0x14286E, 0x1260D8, 0x1A6FF0, 0x2056E0, 0x2440B8),
            HomeBreath.period, HomeBreath.motion, HomeBreath.glow)
        val chat = LightMesh(
            listOf(listOf(0f, 0f, 0f, 0f), listOf(.75f, .76f, .75f, .76f), listOf(.84f, .86f, .83f, .85f), listOf(.93f, .94f, .92f, .94f), listOf(1f, 1f, 1f, 1f)), 0f,
            longArrayOf(0xF5F8FC, 0xF5F8FC, 0xF5F8FC, 0xF5F8FC, 0xF5F8FC, 0xF5F8FC, 0xF5F8FC, 0xF5F8FC,
                0xE8F3FC, 0xE7F0FC, 0xE8EEFC, 0xEBEFFB, 0xDFEFFB, 0xDDEAFC, 0xDFE8FB, 0xE4E9FA, 0xDBEEFB, 0xD9E8FC, 0xDBE5FB, 0xE0E6FA),
            longArrayOf(0x05070D, 0x05070D, 0x05070D, 0x05070D, 0x05070D, 0x05070D, 0x05070D, 0x05070D,
                0x060E1C, 0x070F1E, 0x070D1D, 0x070B1A, 0x071227, 0x08142A, 0x081128, 0x090E23, 0x07142B, 0x08172F, 0x09132D, 0x0A1027),
            14.0,
            listOf(9 to 0.0, 10 to PI / 2, 13 to PI, 14 to 3 * PI / 2).flatMap { (i, ph) ->
                listOf(PointMotion(i, true, 0.03f, 1.0, ph - PI / 2), PointMotion(i, false, 0.03f, 0.8, ph))
            })
    }
}

private const val MESH_SHADER = """
uniform float2 size;
uniform float2 pts[20];
uniform half3 cols[20];
uniform half alpha;

half4 main(float2 p) {
    float u = clamp(p.x / size.x, 0.0, 1.0);
    float v = p.y / size.y;
    float ys[5];
    half3 cs[5];
    for (int r = 0; r < 5; r++) {
        float y = pts[r * 4].y;
        half3 c = cols[r * 4];
        for (int j = 0; j < 3; j++) {
            float2 a = pts[r * 4 + j];
            float2 b = pts[r * 4 + j + 1];
            if (u >= a.x && u <= b.x) {
                float k = (u - a.x) / max(b.x - a.x, 1e-4);
                y = mix(a.y, b.y, k);
                c = mix(cols[r * 4 + j], cols[r * 4 + j + 1], half(smoothstep(0.0, 1.0, k)));
            }
        }
        if (u > pts[r * 4 + 3].x) { c = cols[r * 4 + 3]; y = pts[r * 4 + 3].y; }
        ys[r] = y;
        cs[r] = c;
    }
    half3 c = cs[0];
    for (int r = 0; r < 4; r++) {
        if (v >= ys[r] && v <= ys[r + 1]) {
            c = mix(cs[r], cs[r + 1], half(smoothstep(0.0, 1.0, (v - ys[r]) / max(ys[r + 1] - ys[r], 1e-4))));
        }
    }
    if (v > ys[4]) { c = cs[4]; }
    return half4(c * alpha, alpha);
}
"""

@Composable
private fun MeshLayer(mesh: LightMesh, dark: Boolean, drift: State<Float>, modifier: Modifier = Modifier) {
    if (!dev.pocketagent.appui.glass.Shaders.enabled) return
    val shader = remember { RuntimeShader(MESH_SHADER) }
    val colours = remember(dark) {
        FloatArray(60).also { a -> (if (dark) mesh.dark else mesh.light).forEachIndexed { i, c ->
            a[i * 3] = ((c shr 16) and 0xFF) / 255f; a[i * 3 + 1] = ((c shr 8) and 0xFF) / 255f; a[i * 3 + 2] = (c and 0xFF) / 255f } }
    }
    var t by remember { mutableDoubleStateOf(0.0) }
    // The clock runs only while the mesh moves (~15 fps like iOS' TimelineView minimumInterval 1/30).
    val moving by remember { derivedStateOf { drift.value > 0f } }
    LaunchedEffect(moving) {
        if (!moving) return@LaunchedEffect
        var last = 0L
        while (true) {
            withFrameNanos { now -> if (now - last >= 66_000_000L) { t = now / 1e9; last = now } } // ambient: mesh clock
        }
    }
    // Reused every frame: the mesh ticks ~15 times a second and nothing in the loop may allocate.
    val pts = remember { FloatArray(40) }
    val brush = remember { ShaderBrush(shader) }
    Box(modifier.fillMaxSize().drawBehind {
        val drift = drift.value
        shader.setFloatUniform("size", size.width, size.height)
        mesh.points(pts, t, drift, dark)
        shader.setFloatUniform("pts", pts)
        shader.setFloatUniform("cols", colours)
        shader.setFloatUniform("alpha", mesh.strength(t, drift))
        drawRect(brush)
    })
}

/**
 * The light behind the chat. Under it always: the conversation's pale page with a faint glow behind the
 * message field (drifts while [working]). Over it on the home page: the home light, breathing; the first
 * message sinks it 260dp and fades it (light), or dims it to 0.45 (dark).
 */
@Composable
fun HomeBackdrop(home: Boolean, working: Boolean, dark: Boolean, modifier: Modifier = Modifier) {
    val t = tint
    val reduce = rememberReducedMotion()
    // feel: the light is the biggest, softest thing on screen: smooth (1.8 Hz, ζ 1, ~0.5 s, iOS ground was 0.45 s).
    // Reduced motion jumps to rest. Its drift ramps in gently (1.2 Hz): ambience never moves faster than what you touched.
    val ground = Physics.smooth<Float>()
    val sink = animateFloatAsState(if (home || reduce || dark) 0f else 1f, if (reduce) androidx.compose.animation.core.snap() else ground, label = "sink")
    val shown = animateFloatAsState(if (home) 1f else if (dark) 0.45f else 0f, if (reduce) androidx.compose.animation.core.snap() else ground, label = "shown")
    val chatDrift = animateFloatAsState(if (working && !home && !reduce) 1f else 0f, Physics.gentle(), label = "drift")
    val homeDrift = animateFloatAsState(if (home && !reduce) 1f else 0f, Physics.gentle(), label = "breath")
    val sinkPx = with(LocalDensity.current) { 260.dp.toPx() }
    // tt 2026-11-18: in light mode the page behind the field is plain white, no coloured light.
    // Not pure white (tt: too bright) — a soft grey, so the white buttons, field and cards stand apart from it.
    if (!dark) { Box(modifier.fillMaxSize().drawBehind { drawRect(Color(0xFFEDEFF3)) }); return }
    Box(modifier.fillMaxSize().drawBehind { drawRect(t.page) }) {
        MeshLayer(LightMesh.chat, dark, chatDrift)
        // Sink and fade are read while drawing the layer: the page behind does not recompose while the light moves.
        Box(Modifier.fillMaxSize().graphicsLayer { translationY = sink.value * sinkPx; alpha = shown.value }) {
            MeshLayer(LightMesh.home, dark, homeDrift)
            // EdgeLight: a flat ellipse of light, 332 x 33 about the middle of the bottom edge.
            Box(Modifier.fillMaxSize().drawBehind {
                val w = 332.dp.toPx() * 2.4f / 2f
                val h = 33.dp.toPx() * 2.4f / 2f
                val centre = Offset(size.width / 2f, size.height)
                val colour = if (dark) Color(0xFF9FD0FF) else Color.White
                val strength = if (dark) 0.45f else 0.40f
                val stops = listOf(0f to 1f, .25f to .85f, .5f to .52f, .75f to .23f, 1f to .07f, 1.2f to 0f)
                    .map { (at, share) -> (at / 1.2f) to colour.copy(alpha = strength * share) }.toTypedArray()
                scale(1f, h / w, pivot = centre) {
                    drawCircle(Brush.radialGradient(*stops, center = centre, radius = w), radius = w, center = centre)
                }
            })
        }
    }
}
