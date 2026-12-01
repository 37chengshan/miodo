package dev.pocketagent.appui.mascot

import kotlinx.coroutines.launch
import android.content.Context
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.graphicsLayer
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
import kotlinx.coroutines.asCoroutineDispatcher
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
    Momo("miodo", 1.68f, 0.24f), Berry("usagi", 1.75f, 0.32f), Maple("kitsu", 1.55f, 0.28f), Cocoa("kuma", 1.55f, 0.26f);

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
        val picked = MascotCharacter.of(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("character", null))
        val hasAssets = runCatching {
            val list = ctx.assets.list(picked.root)
            list != null && ("idle.mp4" in list || "still.png" in list)
        }.getOrDefault(false)
        character = if (hasAssets) picked else MascotCharacter.Momo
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

    /** Pre-extracted real frame-0 PNG (`assets/mascot/<id>/still.png`), used before decoder init or when MediaCodec is unavailable. */
    fun stillAsset(ctx: Context, root: String): ImageBitmap? {
        val key = "$root/still.png"
        synchronized(stills) { stills[key] }?.let { return it }
        synchronized(stillLocks.computeIfAbsent(key) { Any() }) {
            synchronized(stills) { stills[key] }?.let { return it }
            val image = runCatching {
                ctx.assets.open(key).use { android.graphics.BitmapFactory.decodeStream(it)?.asImageBitmap() }
            }.getOrNull() ?: return null
            synchronized(stills) { stills[key] = image }
            return image
        }
    }

    /** The clip's first frame, decoded once. Falls back to the character's pre-extracted frame-0 PNG when MediaCodec is unavailable. */
    fun still(ctx: Context, path: String): ImageBitmap? {
        synchronized(stills) { stills[path] }?.let { return it }
        synchronized(stillLocks.computeIfAbsent(path) { Any() }) {
            synchronized(stills) { stills[path] }?.let { return it }
            val pixels = IntArray(StackedAlpha.SIDE * StackedAlpha.SIDE)
            val ok = booleanArrayOf(false, true).any { software -> runCatching { MascotClip.open(ctx.assets, path, software).use { it.next(pixels) } }.getOrDefault(false) }
            val image = if (ok) {
                MascotClip.bitmap().apply { copyPixelsFromBuffer(java.nio.IntBuffer.wrap(pixels)) }.asImageBitmap()
            } else {
                stillAsset(ctx, path.substringBeforeLast('/')) ?: return null
            }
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
    MascotLook.load(ctx)
    val resolvedChar = character ?: MascotLook.character
    // Preload the real frame-0 PNG synchronously (falling back to Momo/miodo if slimmed character has no assets).
    var frame by remember(resolvedChar) {
        mutableStateOf(
            MascotClips.stillAsset(ctx, resolvedChar.root)
                ?: MascotClips.stillAsset(ctx, MascotCharacter.Momo.root),
        )
    }
    var activeClip by remember(state, resolvedChar) { mutableStateOf<Clip?>(null) }
    var surfaceReady by remember(state, resolvedChar) { mutableStateOf(false) }
    var surfaceFailed by remember(state, resolvedChar) { mutableStateOf(false) }

    val reduceMotion = dev.pocketagent.appui.glass.rememberReducedMotion()
    val finished by rememberUpdatedState(onFinished)
    val covered = dev.pocketagent.appui.glass.LocalCovered.current
    val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    var onScreen by remember { mutableStateOf(true) }
    val minPx = with(androidx.compose.ui.platform.LocalDensity.current) { ANIMATE_MIN.roundToPx() }
    var big by remember { mutableStateOf(false) }

    LaunchedEffect(state, resolvedChar, reduceMotion, covered, still, onScreen, big) {
        surfaceReady = false
        surfaceFailed = false
        val c = MascotClips.get(ctx, resolvedChar, state) ?: return@LaunchedEffect
        withContext(Dispatchers.Default) { MascotClips.still(ctx, c.path) }?.let { frame = it }
        if (reduceMotion || covered || still || !onScreen || !big) {
            if (reduceMotion && !covered) android.util.Log.i("MascotClip", "held still: animator_duration_scale is 0")
            activeClip = null
            return@LaunchedEffect
        }
        activeClip = c
    }

    val animateSurface = activeClip != null && !reduceMotion && !covered && !still && onScreen && big && !surfaceFailed

    Box(modifier
        .onGloballyPositioned { coords ->
            val b = coords.boundsInRoot()
            val visible = b.right > 0f && b.left < window.width && b.bottom > 0f && b.top < window.height
            if (visible != onScreen) onScreen = visible
            val wanted = maxOf(coords.size.width, coords.size.height) >= minPx
            if (wanted != big) big = wanted
        }
        .semantics { contentDescription = description }) {
        if (animateSurface) {
            val c = activeClip!!
            key(c.path, state, resolvedChar) {
                AndroidEmbeddedExternalSurface(
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = if (surfaceReady) 1f else 0f },
                    isOpaque = false,
                ) {
                    onSurface { surface, initW, initH ->
                        // Dedicated single-thread dispatcher keeps EGLContext bound cleanly to one thread.
                        val glDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                            Thread(r, "MascotGL").apply { isDaemon = true }
                        }.asCoroutineDispatcher()
                        try {
                            for (software in booleanArrayOf(false, true)) {
                                var acquired = false
                                var player: MascotSurfaceClip? = null
                                var surfaceChanged = false
                                surface.onChanged { w, h ->
                                    surfaceChanged = true
                                    player?.resize(w, h)
                                }
                                try {
                                    while (!MascotClips.slots.tryAcquire()) kotlinx.coroutines.delay(500) // clock: waiting for a decoder
                                    acquired = true
                                    player = withContext(kotlinx.coroutines.NonCancellable + glDispatcher) {
                                        runCatching {
                                            MascotSurfaceClip.open(ctx.assets, c.path, surface, initW, initH, software)
                                        }.onFailure {
                                            android.util.Log.w("MascotClip", "no surface decoder for ${c.path} (software=$software)", it)
                                        }.getOrNull()
                                    } ?: continue
                                    if (surfaceChanged) player.resize(initW, initH)
                                    if (!isActive) return@onSurface

                                    val frameNanos = 1_000_000_000L / c.fps
                                    var decoded = 0
                                    val firstOk = withContext(glDispatcher) { player.step(render = true) }
                                    if (firstOk) {
                                        decoded = 1
                                        surfaceReady = true
                                    }
                                    var start = -1L
                                    var ended = !firstOk
                                    while (isActive && !ended) {
                                        val now = withFrameNanos { it } // ambient: clip playback clock
                                        if (start < 0) start = now
                                        val due = ((now - start) / frameNanos).toInt() + 1
                                        if (due <= decoded) continue
                                        withContext(glDispatcher) {
                                            var rewound = false
                                            while (decoded < due) {
                                                val last = decoded + 1 == due
                                                if (player.step(render = last)) {
                                                    decoded++
                                                    rewound = false
                                                    if (last) surfaceReady = true
                                                    continue
                                                }
                                                if (!c.loop || rewound) {
                                                    ended = true
                                                    break
                                                }
                                                player.rewind()
                                                rewound = true
                                            }
                                        }
                                    }
                                    if (ended && !c.loop && !player.broken) {
                                        finished()
                                        kotlinx.coroutines.awaitCancellation()
                                    }
                                    if (!player.broken) return@onSurface
                                } finally {
                                    player?.let { withContext(kotlinx.coroutines.NonCancellable + glDispatcher) { it.close() } }
                                    if (acquired) MascotClips.slots.release()
                                }
                            }
                            surfaceFailed = true
                            if (!c.loop) finished()
                        } finally {
                            runCatching { glDispatcher.close() }
                        }
                    }
                }
            }
        }
        if (!animateSurface || !surfaceReady) {
            frame?.let { current ->
                Image(current, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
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
