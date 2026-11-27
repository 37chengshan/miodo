package dev.pocketagent.appui.mascot

import kotlinx.coroutines.launch
import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.unit.dp

/**
 * Mascot states; names match the asset folders under [MascotCharacter.root]/<state>/. A state a character does not
 * ship yet plays [fallback] instead (walked until something exists), so a new action can be wired in now and starts
 * showing the day its frames are packed. Every fallback is what that moment showed before it had its own art.
 */
enum class MascotState(val asset: String, val fallback: MascotState? = null, val once: Boolean = false) {
    Idle("idle"), Peek("peek", Idle, once = true), Wave("wave", Idle, once = true), Thinking("thinking", Idle),
    PhonePickup("phone_pickup", Idle, once = true), PhoneUse("phone_use", Idle), Working("working", Idle), Sleep("sleep", Idle),
    PhoneShow("phone_show", PhoneUse, once = true), Waiting("waiting", Idle), Success("success", Wave, once = true), Fail("fail", Idle, once = true),
    Tap("tap", Wave, once = true), Listening("listening", Peek), Talking("talking", PhoneUse), Confused("confused", Thinking, once = true),
}

/** The looks the owner can pick. Momo (the cat) always ships; the others appear once their idle frames are packed. */
enum class MascotCharacter(val id: String, val bustScale: Float, val bustDrop: Float) {
    // Names are the characters' own (喵办 / Miodo is the app); ids are the asset folder names in tt's video kit.
    // Bust framing: every box is registered to one size, but heads are not one size (the fox and the bear have big
    // heads and tall ears), so each look has its own zoom and drop: eyes about two thirds down the circle, ears inside.
    Momo("miodo", 1.9f, 0.30f), Berry("usagi", 1.75f, 0.32f), Maple("kitsu", 1.55f, 0.28f), Cocoa("kuma", 1.55f, 0.26f);

    /** Each look's clips: assets/mascot/<id>/<state>.mp4 plus manifest.json (git-ignored; packed by art/tools/pack_mascot.py). */
    val root: String get() = "mascot/${id}"

    companion object {
        fun of(id: String?): MascotCharacter = entries.firstOrNull { it.id == id } ?: Momo
    }
}

/**
 * Which clip [state] of [character] plays: its own, else its fallback chain within the same character, and only a
 * character with nothing packed at all borrows Momo (a half-made look never mixes two characters).
 */
internal fun mascotDir(character: MascotCharacter, state: MascotState, has: (String) -> Boolean): String? {
    fun walk(c: MascotCharacter): String? {
        var s: MascotState? = state
        while (s != null) { "${c.root}/${s.asset}.mp4".let { if (has(it)) return it }; s = s.fallback }
        return null
    }
    return walk(character) ?: if (character != MascotCharacter.Momo) walk(MascotCharacter.Momo) else null
}

/** The chosen look, read by every picture; changing it swaps all of them on their next frame. */
object MascotLook {
    private const val PREFS = "pocket_agent_look"
    private var loaded = false
    var character by mutableStateOf(MascotCharacter.Momo)
        private set

    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        character = MascotCharacter.of(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("character", null))
    }

    fun set(ctx: Context, c: MascotCharacter) {
        loaded = true; character = c
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("character", c.id).apply()
    }

    /** Characters whose idle clip is in this build: the picker only offers these. */
    fun available(ctx: Context): List<MascotCharacter> = MascotCharacter.entries.filter {
        runCatching { ctx.assets.list(it.root)?.contains("idle.mp4") == true }.getOrDefault(false)
    }
}

internal class Clip(val path: String, val fps: Int, val loop: Boolean)

/**
 * Where clips are and how they play, the first frames of the clips (what a still mascot shows), and how many clips may
 * decode at once. Only a clip's manifest entry and its first frame are kept; a playing clip holds three bitmaps.
 */
internal object MascotClips {
    private val clips = mutableMapOf<Pair<MascotCharacter, MascotState>, Clip>()
    private val manifests = mutableMapOf<String, JSONObject?>()
    private val listings = mutableMapOf<String, List<String>>()

    /**
     * Decoders open at once. Each playing mascot holds a hardware decoder; the live window's stream needs one too, and
     * a phone has a handful. A mascot past this many shows its first frame instead of failing to open.
     */
    val slots = java.util.concurrent.Semaphore(4)

    /** First frames by clip path, ~0.4 MB each. Shared by every still mascot (a list of 18 dp avatars is one entry). */
    private val stills = object : LinkedHashMap<String, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > 12
    }

    suspend fun get(ctx: Context, c: MascotCharacter, s: MascotState): Clip? = synchronized(clips) { clips[c to s] } ?: withContext(Dispatchers.IO) {
        val am = ctx.assets
        fun has(path: String): Boolean {
            val dir = path.substringBeforeLast('/')
            val names = synchronized(listings) { listings.getOrPut(dir) { runCatching { am.list(dir)?.toList() }.getOrNull().orEmpty() } }
            return path.substringAfterLast('/') in names
        }
        val path = mascotDir(c, s, ::has) ?: return@withContext null
        val root = path.substringBeforeLast('/')
        val man = synchronized(manifests) { manifests.getOrPut(root) { runCatching { JSONObject(am.open("${root}/manifest.json").reader().readText()) }.getOrNull() } }
        val asset = path.substringAfterLast('/').removeSuffix(".mp4")
        val st = man?.optJSONObject("states")?.optJSONObject(asset)
        val fps = st?.optInt("fps", 0)?.takeIf { it > 0 } ?: man?.optInt("fps", 24) ?: 24
        // Whether it loops is the played clip's nature (a fallback clip plays as what it is), not the manifest's.
        val once = MascotState.entries.firstOrNull { it.asset == asset }?.once ?: false
        Clip(path, fps, !once).also { synchronized(clips) { clips[c to s] = it } }
    }

    /** One lock per clip while its first frame decodes: ten pictures of the same still open one decoder, not ten. */
    private val stillLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** The clip's first frame, decoded once. Null when the clip cannot be decoded at all. */
    fun still(ctx: Context, path: String): ImageBitmap? {
        synchronized(stills) { stills[path] }?.let { return it }
        synchronized(stillLocks.computeIfAbsent(path) { Any() }) {
            synchronized(stills) { stills[path] }?.let { return it }
            val pixels = IntArray(StackedAlpha.SIDE * StackedAlpha.SIDE)
            val ok = booleanArrayOf(false, true).any { software -> runCatching { MascotClip.open(ctx.assets, path, software).use { it.next(pixels) } }.getOrDefault(false) }
            if (!ok) return null
            val image = MascotClip.bitmap().apply { copyPixelsFromBuffer(java.nio.IntBuffer.wrap(pixels)) }.asImageBitmap()
            synchronized(stills) { stills[path] = image }
            return image
        }
    }

    /** `onTrimMemory`: the stills are re-decodable, so a hidden app keeps none of them. */
    fun trim(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) synchronized(stills) { stills.clear() }
    }
}

/**
 * Plays a clip at its own fps (frames that fall behind are decoded but not drawn, so it never drifts). One-shot
 * states hold their last frame and call [onFinished]. Changing [state] switches clip on the next frame.
 * Reduce-motion users, a mascot that cannot be seen — another page over it, its drawer closed, or it pushed off the
 * screen (the drawer moves the chat away) — and [still] pictures (the drawer's small avatar) show the first frame and
 * hold no decoder. So does a picture drawn smaller than [ANIMATE_MIN] (a row of 18 dp avatars would otherwise be a
 * row of decoders for motion nobody can see).
 */
@Composable
fun Mascot(state: MascotState, modifier: Modifier = Modifier, description: String, still: Boolean = false, character: MascotCharacter? = null, onFinished: () -> Unit = {}) {
    val ctx = LocalContext.current
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    val reduceMotion = dev.pocketagent.appui.glass.rememberReducedMotion()
    val finished by rememberUpdatedState(onFinished)
    val covered = dev.pocketagent.appui.glass.LocalCovered.current
    // Whether any of this picture is on the screen at all. Bounds are read after each placement (a page that
    // slides the chat off screen moves this node's root bounds with it), and the flag only changes at a crossing.
    val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    var onScreen by remember { mutableStateOf(true) }
    val minPx = with(androidx.compose.ui.platform.LocalDensity.current) { ANIMATE_MIN.roundToPx() }
    var big by remember { mutableStateOf(false) }
    MascotLook.load(ctx)
    val character = character ?: MascotLook.character
    LaunchedEffect(state, character, reduceMotion, covered, still, onScreen, big) {
        val c = MascotClips.get(ctx, character, state) ?: return@LaunchedEffect
        withContext(Dispatchers.Default) { MascotClips.still(ctx, c.path) }?.let { frame = it }
        if (reduceMotion || covered || still || !onScreen || !big) {
            if (reduceMotion && !covered) android.util.Log.i("MascotClip", "held still: animator_duration_scale is 0")
            return@LaunchedEffect
        }
        // The vendor's decoder first; a phone can refuse it or take it back at any time (the live window's stream wants
        // one too), and then the platform's software decoder carries on rather than the mascot standing still for good.
        for (software in booleanArrayOf(false, true)) {
            // The permit and the decoder are released in finally whatever happens. The open itself is not cancellable: a
            // cancelled withContext throws on return and drops its result, which leaked a decoder and a permit every time
            // the effect restarted mid-open (the drawer opening, the size settling).
            var acquired = false
            var clip: MascotClip? = null
            try {
                // Out of decoders: hold the first frame and take the next one that frees up, rather than stay still for good.
                while (!MascotClips.slots.tryAcquire()) kotlinx.coroutines.delay(500) // clock: waiting for a decoder
                acquired = true
                clip = ioToTheEnd { runCatching { MascotClip.open(ctx.assets, c.path, software) }
                    .onFailure { android.util.Log.w("MascotClip", "no decoder for ${c.path} (software=$software)", it) }.getOrNull() }
                    ?: continue
                if (!isActive) return@LaunchedEffect
                val playing = clip
                // Three bitmaps in turn: the one on screen, the one the render thread may still be uploading, the one written.
                val bitmaps = Array(3) { MascotClip.bitmap() }
                val pixels = IntArray(StackedAlpha.SIDE * StackedAlpha.SIDE)
                val frameNanos = 1_000_000_000L / c.fps
                var decoded = 0 // the first frame is the still already on screen; the clip is positioned after it
                withContext(Dispatchers.Default) { playing.next(null) }
                var start = -1L
                var ended = false
                while (isActive && !ended) {
                    val now = withFrameNanos { it } // ambient: clip playback clock
                    if (start < 0) start = now
                    val due = ((now - start) / frameNanos).toInt()
                    if (due <= decoded) continue
                    val drawn = withContext(Dispatchers.Default) {
                        var got = false
                        var rewound = false
                        while (decoded < due) {
                            val last = decoded + 1 == due
                            if (playing.next(if (last) pixels else null)) { decoded++; got = last; rewound = false; continue }
                            // The end of a one-shot, or a loop whose decoder gives nothing even from the start.
                            if (!c.loop || rewound) { ended = true; break }
                            playing.rewind(); rewound = true
                        }
                        if (got) bitmaps[decoded % 3].also { it.copyPixelsFromBuffer(java.nio.IntBuffer.wrap(pixels)) } else null
                    }
                    drawn?.let { frame = it.asImageBitmap() }
                }
                if (ended && !c.loop && !playing.broken) { finished(); return@LaunchedEffect }
            } finally {
                clip?.let { ioToTheEnd { it.close() } }
                if (acquired) MascotClips.slots.release()
            }
        }
        android.util.Log.w("MascotClip", "neither decoder plays ${c.path}; the mascot stays still")
        if (!c.loop) finished()
    }
    Box(modifier
        .onGloballyPositioned { c ->
            val b = c.boundsInRoot()
            val visible = b.right > 0f && b.left < window.width && b.bottom > 0f && b.top < window.height
            if (visible != onScreen) onScreen = visible
            val wanted = maxOf(c.size.width, c.size.height) >= minPx
            if (wanted != big) big = wanted
        }
        .semantics { contentDescription = description }) {
        val current = frame
        if (current != null) {
            Image(current, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else {
            MascotStillFallback(character, Modifier.fillMaxSize())
        }
    }
}

/**
 * Clean companion silhouette shown while the first MP4 frame decodes (or under JVM Robolectric where
 * MediaCodec is unavailable), so avatars and task-card headers are never left as blank empty squares.
 */
@Composable
private fun MascotStillFallback(character: MascotCharacter, modifier: Modifier = Modifier) {
    val t = dev.pocketagent.appui.ui.tint
    val faceColor = t.blueText.copy(alpha = if (t.dark) 0.45f else 0.35f)
    val eyeColor = t.label.copy(alpha = 0.72f)
    androidx.compose.foundation.Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val cy = h * 0.54f
        val r = minOf(w, h) * 0.28f
        val earPath = androidx.compose.ui.graphics.Path().apply {
            val earTop = if (character == MascotCharacter.Berry) cy - r * 1.45f else cy - r * 1.15f
            moveTo(cx - r * 0.85f, cy - r * 0.25f)
            lineTo(cx - r * 0.55f, earTop)
            lineTo(cx - r * 0.12f, cy - r * 0.75f)
            close()
            moveTo(cx + r * 0.85f, cy - r * 0.25f)
            lineTo(cx + r * 0.55f, earTop)
            lineTo(cx + r * 0.12f, cy - r * 0.75f)
            close()
        }
        drawPath(earPath, color = faceColor)
        drawCircle(color = faceColor, radius = r, center = androidx.compose.ui.geometry.Offset(cx, cy))
        val eyeR = (r * 0.13f).coerceAtLeast(1.5f)
        drawCircle(color = eyeColor, radius = eyeR, center = androidx.compose.ui.geometry.Offset(cx - r * 0.36f, cy - r * 0.05f))
        drawCircle(color = eyeColor, radius = eyeR, center = androidx.compose.ui.geometry.Offset(cx + r * 0.36f, cy - r * 0.05f))
    }
}

/**
 * [block] on the IO dispatcher, and the caller goes on after it even when it has been cancelled.
 *
 * `withContext(NonCancellable + Dispatchers.IO)` does not do that: a change of dispatcher checks the caller's own job on
 * the way back and throws there. In the player's finally that skipped giving back its place among the four decoders, so
 * every change of face lost one and after four of them she stood still for good (tt 11-24, 5560).
 */
internal suspend fun <T> ioToTheEnd(block: () -> T): T = withContext(kotlinx.coroutines.NonCancellable) { withContext(Dispatchers.IO) { block() } }

/** Below this drawn size a mascot shows its first frame only. */
private val ANIMATE_MIN = 48.dp
