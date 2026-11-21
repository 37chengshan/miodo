package dev.pocketagent.appui.mascot

import kotlinx.coroutines.launch
import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Mascot states; names match art/mascot/v4 and assets/mascot/<state>/. */
enum class MascotState(val asset: String) {
    Idle("idle"), Peek("peek"), Wave("wave"), Thinking("thinking"),
    PhonePickup("phone_pickup"), PhoneUse("phone_use"), Working("working"), Sleep("sleep"),
}

private class Clip(val dir: String, val names: List<String>, val fps: Int, val loop: Boolean)

/** Only frame NAMES are cached; each frame is decoded off the main thread when due and only the shown bitmap is held (≈0.4 MB). */
private object ClipCache {
    private val clips = mutableMapOf<MascotState, Clip>()
    private var manifest: JSONObject? = null

    suspend fun get(ctx: Context, s: MascotState): Clip? = clips[s] ?: withContext(Dispatchers.IO) {
        val am = ctx.assets
        val man = manifest ?: runCatching { JSONObject(am.open("mascot/manifest.json").reader().readText()) }.getOrNull()?.also { manifest = it }
        val names = runCatching { am.list("mascot/${s.asset}")?.sorted() }.getOrNull().orEmpty()
        if (names.isEmpty()) return@withContext null
        val st = man?.optJSONObject("states")?.optJSONObject(s.asset)
        Clip("mascot/${s.asset}", names, man?.optInt("fps", 24) ?: 24, st?.optBoolean("loop", true) ?: true).also { clips[s] = it }
    }

    fun decode(ctx: Context, c: Clip, i: Int): ImageBitmap =
        ctx.assets.open("${c.dir}/${c.names[i]}").use { BitmapFactory.decodeStream(it).asImageBitmap() }
}

/**
 * Plays a frame sequence at its native fps (no frames dropped). One-shot states hold their last
 * frame and call [onFinished]. Changing [state] switches clip on the next frame; reduce-motion
 * users get the first frame only (animator duration scale 0). A mascot that cannot be seen — another
 * page over it, its drawer closed, or it pushed off the screen (the drawer moves the chat away) —
 * holds its first frame and decodes nothing. [still] draws the first frame only, for a picture that
 * is never expected to move (the drawer's small avatar).
 */
@Composable
fun Mascot(state: MascotState, modifier: Modifier = Modifier, description: String, still: Boolean = false, onFinished: () -> Unit = {}) {
    val ctx = LocalContext.current
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    val reduceMotion = remember {
        android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    val finished by rememberUpdatedState(onFinished)
    val covered = dev.pocketagent.appui.glass.LocalCovered.current
    // Whether any of this picture is on the screen at all. Bounds are read after each placement (a page that
    // slides the chat off screen moves this node's root bounds with it), and the flag only changes at a crossing.
    val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    var onScreen by remember { mutableStateOf(true) }
    // M12a: frames are decoded at the size they are drawn (a size tier) through one byte-bounded cache, not at
    // 512 px each time — the drawer's avatar no longer decodes full-size frames, and a loop re-uses its frames.
    var tier by remember { mutableStateOf(MascotFrames.tierFor(512)) }
    val frames = remember(ctx) { MascotFrames.of(ctx) }
    LaunchedEffect(state, covered, still, onScreen, tier) {
        val c = ClipCache.get(ctx, state) ?: return@LaunchedEffect
        frame = withContext(Dispatchers.Default) { frames.frame(c.dir, 0, tier) ?: ClipCache.decode(ctx, c, 0) }
        if (reduceMotion || covered || still || !onScreen) return@LaunchedEffect
        val frameNanos = 1_000_000_000L / c.fps
        val n = c.names.size
        var shown = 0
        var start = -1L
        while (isActive) {
            val now = withFrameNanos { it }
            if (start < 0) start = now
            val due = ((now - start) / frameNanos).toInt()
            val target = if (c.loop) due % n else minOf(due, n - 1)
            if (target != shown) {
                // Decode off the main thread; if decoding falls behind we skip to the due frame rather than drift.
                frame = withContext(Dispatchers.Default) { frames.frame(c.dir, target, tier) ?: ClipCache.decode(ctx, c, target) }
                shown = target
                val next = if (c.loop) (target + 1) % n else minOf(target + 1, n - 1)
                if (next != target) launch(Dispatchers.Default) { frames.prefetch(c.dir, next, tier) }
            }
            if (!c.loop && shown == n - 1) { finished(); break }
        }
    }
    Box(modifier
        .onGloballyPositioned { c ->
            val b = c.boundsInRoot()
            val visible = b.right > 0f && b.left < window.width && b.bottom > 0f && b.top < window.height
            if (visible != onScreen) onScreen = visible
            val wanted = MascotFrames.tierFor(maxOf(c.size.width, c.size.height))
            if (c.size.width > 0 && wanted != tier) tier = wanted
        }
        .semantics { contentDescription = description }) {
        frame?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}
