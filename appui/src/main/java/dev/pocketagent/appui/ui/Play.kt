package dev.pocketagent.appui.ui

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * Feel and play (tt 2026-11-17): what you feel when you send, when an answer comes, when it needs your yes,
 * when a task is done; and the cat answering a poke (after Poki iOS: a small squash-and-hop and a light tap).
 * Haptics use the vibrator's primitives where the phone has them, its predefined effects otherwise.
 */
class Feel(context: Context) {
    private val vibrator: Vibrator = (context.getSystemService(VibratorManager::class.java)).defaultVibrator
    private fun has(vararg p: Int) = vibrator.hasVibrator() && vibrator.areAllPrimitivesSupported(*p)
    private fun compose(vararg steps: Triple<Int, Float, Int>, fallback: Int) {
        if (!vibrator.hasVibrator()) return
        if (has(*steps.map { it.first }.toIntArray())) {
            val c = VibrationEffect.startComposition()
            steps.forEach { (p, s, d) -> c.addPrimitive(p, s, d) }
            vibrator.vibrate(c.compose())
        } else vibrator.vibrate(VibrationEffect.createPredefined(fallback))
    }
    private val C = VibrationEffect.Composition.PRIMITIVE_CLICK
    private val T = VibrationEffect.Composition.PRIMITIVE_TICK
    private val LT = VibrationEffect.Composition.PRIMITIVE_LOW_TICK
    private val RISE = VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
    private val SPIN = VibrationEffect.Composition.PRIMITIVE_SPIN

    fun sent() = compose(Triple(C, .5f, 0), fallback = VibrationEffect.EFFECT_TICK)
    fun received() = compose(Triple(T, .6f, 0), fallback = VibrationEffect.EFFECT_TICK)
    /** It needs your yes: one clear buzz, once. */
    fun needsYou() = compose(Triple(RISE, .6f, 0), Triple(C, 1f, 30), fallback = VibrationEffect.EFFECT_HEAVY_CLICK)
    fun done() = compose(Triple(C, .6f, 0), Triple(C, 1f, 90), fallback = VibrationEffect.EFFECT_DOUBLE_CLICK)
    fun poke() = compose(Triple(T, .9f, 0), fallback = VibrationEffect.EFFECT_TICK)
    fun hearts() = compose(Triple(SPIN, .7f, 0), Triple(C, .6f, 60), fallback = VibrationEffect.EFFECT_DOUBLE_CLICK)
    /** A purr while the cat is held: soft low ticks, about 12 a second. */
    fun purr() = compose(*Array(14) { Triple(LT, .55f + .25f * (it % 2), if (it == 0) 0 else 55) }, fallback = VibrationEffect.EFFECT_TICK)
}

@Composable
fun rememberFeel(): Feel { val c = LocalContext.current.applicationContext; return remember { Feel(c) } }

/** What a poke did, for the page to answer: a plain poke, five quick ones, a hold. */
enum class Poke { Tap, Burst, Hold }

/**
 * The cat answers your finger: a squash and a hop from its feet (0.93, 1.06, then a bouncy settle — Poki's
 * keyframes) and a light tap; five pokes inside two seconds send up hearts; holding it makes it purr.
 */
@Composable
fun Modifier.pokeable(feel: Feel, reduce: Boolean, onPoke: (Poke) -> Unit): Modifier {
    val s = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    val taps = remember { mutableListOf<Long>() }
    return this
        .graphicsLayer { scaleY = s.value; scaleX = 2f - s.value; transformOrigin = TransformOrigin(.5f, 1f) }
        .pointerInput(Unit) {
            detectTapGestures(
                onTap = {
                    feel.poke()
                    val now = System.currentTimeMillis()
                    taps += now; taps.removeAll { now - it > 2000 }
                    if (taps.size >= 5) { taps.clear(); feel.hearts(); onPoke(Poke.Burst) } else onPoke(Poke.Tap)
                    // feel: a poke is an impulse into a bouncy spring (3.1 Hz, ζ 0.45 → 20 % overshoot): the finger
                    // pushes it down at 2.6/s, it squashes, springs back past its shape and settles. No keyframes.
                    if (!reduce) scope.launch { s.animateTo(1f, spring(.45f, 380f), initialVelocity = -2.6f) }
                },
                onLongPress = { feel.purr(); onPoke(Poke.Hold) },
            )
        }
}

/** Hearts rising from the cat: each burst a handful, drifting up and out and fading in about a second. */
@Composable
fun HeartBurst(trigger: Int, side: Dp, modifier: Modifier = Modifier) {
    data class P(val angle: Float, val speed: Float, val size: Float, val tint: Color, val delay: Int)
    val palette = listOf(Color(0xFFFF6FA8), Color(0xFFFF8FB8), Color(0xFFB98CFF), Color(0xFF6FA8FF))
    var parts by remember { mutableStateOf(emptyList<P>()) }
    val k = remember { Animatable(0f) }
    LaunchedEffect(trigger) {
        if (trigger == 0) return@LaunchedEffect
        parts = List(9) { P(-90f + Random.nextFloat() * 110f - 55f, .6f + Random.nextFloat() * .5f, 9f + Random.nextFloat() * 8f, palette[it % palette.size], it * 30) }
        k.snapTo(0f); k.animateTo(1f, tween(1300, easing = LinearEasing)) // ambient: the hearts' lifetime clock
    }
    if (trigger == 0 || k.value >= 1f) return
    Canvas(modifier.size(side * 2.4f)) {
        val c = Offset(size.width / 2f, size.height / 2f)
        parts.forEach { p ->
            val t = ((k.value * 1300f - p.delay) / 1100f).coerceIn(0f, 1f)
            if (t <= 0f) return@forEach
            val r = side.toPx() * (.35f + 1.05f * p.speed * t)
            val a = Math.toRadians(p.angle.toDouble())
            val pos = c + Offset((cos(a) * r).toFloat(), (sin(a) * r).toFloat() - side.toPx() * .2f)
            val alpha = if (t < .15f) t / .15f else (1f - (t - .15f) / .85f)
            val s = p.size.dp.toPx() * (.6f + .4f * kotlin.math.min(1f, t * 4f))
            translate(pos.x - s / 2, pos.y - s / 2) { scale(s / 24f, s / 24f, Offset.Zero) { drawPath(heart, p.tint.copy(alpha = alpha.coerceIn(0f, 1f))) } }
        }
    }
}

private val heart = Path().apply {
    moveTo(12f, 21f)
    cubicTo(5f, 15.5f, 1f, 12f, 1f, 7.5f); cubicTo(1f, 4.4f, 3.4f, 2f, 6.5f, 2f); cubicTo(8.6f, 2f, 10.6f, 3.1f, 12f, 4.9f)
    cubicTo(13.4f, 3.1f, 15.4f, 2f, 17.5f, 2f); cubicTo(20.6f, 2f, 23f, 4.4f, 23f, 7.5f); cubicTo(23f, 12f, 19f, 15.5f, 12f, 21f); close()
}

/**
 * Little surprises in what you type: a meow gets an answer in the chosen character's own voice (only Momo is a cat).
 * Null when it is an ordinary message.
 *
 * M13a moved the *classification* (whole sentence only) to `mascot/DelightMatcher.kt`, which the delight policy
 * uses too — one copy, so 喵 cannot mean one thing here and another in the policy. The line tables stay here:
 * this is the chat joke's own wording with its variants, and it is a UI concern.
 */
fun easterEgg(
    text: String,
    zh: Boolean,
    character: dev.pocketagent.appui.mascot.MascotCharacter = dev.pocketagent.appui.mascot.MascotCharacter.Momo,
): String? =
    when (dev.pocketagent.appui.mascot.DelightMatcher.match(text)) {
        dev.pocketagent.appui.mascot.DelightMatch.Meow -> meowBack(character, zh).random()
        dev.pocketagent.appui.mascot.DelightMatch.HeadPat ->
            if (zh) "（眯眼）再摸一下嘛…" else "(eyes close) …one more?"
        dev.pocketagent.appui.mascot.DelightMatch.Goodnight ->
            if (zh) "晚安～我在纸箱里守着你的手机 🌙" else "Night~ I'll guard your phone from my box 🌙"
        // Phrases the policy knows and the chat joke has no line for yet (the coordinator's UI work).
        dev.pocketagent.appui.mascot.DelightMatch.CatQuestion,
        dev.pocketagent.appui.mascot.DelightMatch.HighFive,
        null,
        -> null
    }

/** What each character says when the owner meows at it. */
private fun meowBack(c: dev.pocketagent.appui.mascot.MascotCharacter, zh: Boolean): List<String> = when (c) {
    dev.pocketagent.appui.mascot.MascotCharacter.Momo ->
        if (zh) listOf("喵～", "喵喵！", "喵？（歪头）", "呼噜呼噜…喵") else listOf("Meow~", "Mrrp!", "Meow? (head tilt)", "Purr… meow")
    dev.pocketagent.appui.mascot.MascotCharacter.Berry ->
        if (zh) listOf("喵？我是兔子啦～", "噗噗！", "（耳朵竖起来）喵…是这样叫吗？", "噗噗…喵～") else listOf("Meow? I'm a bunny~", "Pip pip!", "(ears perk up) meow… like that?", "Pip… meow~")
    dev.pocketagent.appui.mascot.MascotCharacter.Maple ->
        if (zh) listOf("嗷呜～", "喵？狐狸可不这么叫。", "（尾巴甩了甩）嗷～", "嗷呜…喵？") else listOf("Yip~", "Meow? Foxes don't say that.", "(tail swish) yip!", "Awoo… meow?")
    dev.pocketagent.appui.mascot.MascotCharacter.Cocoa ->
        if (zh) listOf("呼～（推推眼镜）", "喵？……熊也可以喵一下。", "嗷～（小小声）", "（伸懒腰）呼～喵") else listOf("Hm~ (pushes up glasses)", "Meow? …a bear can meow too.", "Grr~ (very quietly)", "(stretches) hmm~ meow")
}
