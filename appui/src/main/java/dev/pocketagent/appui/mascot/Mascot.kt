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

/**
 * Mascot states; names match the asset folders under [MascotCharacter.root]/<state>/. A state a character does not
 * ship yet plays [fallback] instead (walked until something exists), so a new action can be wired in now and starts
 * showing the day its frames are packed. Every fallback is what that moment showed before it had its own art.
 */
enum class MascotState(val asset: String, val fallback: MascotState? = null) {
    Idle("idle"), Peek("peek", Idle), Wave("wave", Idle), Thinking("thinking", Idle),
    PhonePickup("phone_pickup", Idle), PhoneUse("phone_use", Idle), Working("working", Idle), Sleep("sleep", Idle),
    PhoneShow("phone_show", PhoneUse), Waiting("waiting", Idle), Success("success", Wave), Fail("fail", Idle),
    Tap("tap", Wave), Listening("listening", Peek), Talking("talking", PhoneUse), Confused("confused", Thinking),
}

/** The looks the owner can pick. Momo (the cat) always ships; the others appear once their idle frames are packed. */
enum class MascotCharacter(val id: String) {
    // Names are the characters' own (喵办 / Miodo is the app); ids are the asset folder names in tt's video kit.
    Momo("miodo"), Berry("usagi"), Maple("kitsu"), Cocoa("kuma");

    /** Momo's frames stay where every checkout already has them (assets/mascot/<state>, git-ignored); others get a folder. */
    val root: String get() = if (this == Momo) "mascot" else "mascot/${id}"

    companion object {
        fun of(id: String?): MascotCharacter = entries.firstOrNull { it.id == id } ?: Momo
    }
}

/**
 * Where [state] of [character] plays from: its own folder, else its fallback chain within the same character, and
 * only a character with nothing packed at all borrows Momo (a half-made look never mixes two characters).
 */
internal fun mascotDir(character: MascotCharacter, state: MascotState, has: (String) -> Boolean): String? {
    fun walk(c: MascotCharacter): String? {
        var s: MascotState? = state
        while (s != null) { "${c.root}/${s.asset}".let { if (has(it)) return it }; s = s.fallback }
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

    /** Characters whose idle frames are in this build: the picker only offers these. */
    fun available(ctx: Context): List<MascotCharacter> = MascotCharacter.entries.filter {
        runCatching { ctx.assets.list("${it.root}/idle")?.isNotEmpty() == true }.getOrDefault(false)
    }
}

private class Clip(val dir: String, val names: List<String>, val fps: Int, val loop: Boolean)

/** Only frame NAMES are cached; each frame is decoded off the main thread when due and only the shown bitmap is held (≈0.4 MB). */
private object ClipCache {
    private val clips = mutableMapOf<Pair<MascotCharacter, MascotState>, Clip>()
    private val manifests = mutableMapOf<String, JSONObject?>()

    suspend fun get(ctx: Context, c: MascotCharacter, s: MascotState): Clip? = clips[c to s] ?: withContext(Dispatchers.IO) {
        val am = ctx.assets
        fun list(dir: String) = runCatching { am.list(dir)?.sorted() }.getOrNull().orEmpty()
        val dir = mascotDir(c, s) { list(it).isNotEmpty() } ?: return@withContext null
        val root = dir.substringBeforeLast('/')
        val man = manifests.getOrPut(root) { runCatching { JSONObject(am.open("${root}/manifest.json").reader().readText()) }.getOrNull() }
        val st = man?.optJSONObject("states")?.optJSONObject(dir.substringAfterLast('/'))
        // Frame rate per clip: tt's newer videos are 30 fps, the first ones 24; a clip without its own uses the file's.
        val fps = st?.optInt("fps", 0)?.takeIf { it > 0 } ?: man?.optInt("fps", 24) ?: 24
        Clip(dir, list(dir), fps, st?.optBoolean("loop", true) ?: true).also { clips[c to s] = it }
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
    // M12a: frames are decoded at the size they are drawn (a size tier) through one byte-bounded cache, not at
    // 512 px each time — the drawer's avatar no longer decodes full-size frames, and a loop re-uses its frames.
    var tier by remember { mutableStateOf(MascotFrames.tierFor(512)) }
    val frames = remember(ctx) { MascotFrames.of(ctx) }
    MascotLook.load(ctx)
    val character = character ?: MascotLook.character
    LaunchedEffect(state, character, reduceMotion, covered, still, onScreen, tier) {
        val c = ClipCache.get(ctx, character, state) ?: return@LaunchedEffect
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
