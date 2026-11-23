package dev.pocketagent.appui.mascot

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.InputStream
import java.util.LinkedHashMap

/**
 * M12a: the mascot frames, decoded at the size they are shown and kept under a byte budget.
 *
 * Before this, every due frame decoded the full 512×512 asset again (≈1 MiB as ARGB_8888, up to 24 MiB/s at
 * 24 fps) and threw it away when the next frame arrived. Two changes, neither of which touches what is drawn:
 *
 *  - **decode at the target size**: the bitmap is sampled while decoding and scaled to [get]'s `targetPx`;
 *  - **a bounded LRU cache**: the same (asset, frame, target) is decoded once, and the total retained bytes never
 *    exceed [maxBytes]. Evicted frames are left to the GC, never recycled: an ImageBitmap already handed to a
 *    composable may still be on screen for a frame or two after it leaves the cache.
 *
 * Decoding happens on the caller's background thread, outside the map's lock: one key decodes once (a per-key
 * lock), different keys decode side by side. (11-22, 5560: with the decode under one lock, the header's loop and the
 * cards' small mascots queued behind each other — "Long monitor contention … MascotFrameCache.get" for 15 s.)
 *
 * A loop longer than the budget can hold is never retained: played in order it misses every frame anyway (LRU's
 * worst case — the idle loop is 240 frames, ≈60 MiB at the header's 256 px tier, against 8 MiB), and retaining it
 * only pushed out the small mascots that do fit. Its last two frames are kept aside so a prefetch still pays off.
 *
 * This is a plain class on purpose (M12a's rule: no Compose changes by the worker). See [MascotFrames] for the
 * adapter the UI should call and the line in `Mascot.kt` it replaces.
 */
class MascotFrameCache(
    private val source: MascotFrameSource,
    /** The byte budget, 8 MiB by default. Constructor-adjustable so a host can test the eviction boundary. */
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
) {

    init {
        require(maxBytes > 0) { "the mascot cache needs a positive byte budget" }
    }

    /** What the cache has done since it was created, for the before/after measurement the task asks for. */
    data class Stats(
        val gets: Long,
        val hits: Long,
        val decodes: Long,
        /** Bytes of every decoded frame, summed; the number that used to be 24 MiB/s. */
        val bytesDecoded: Long,
        val evictions: Long,
        /** Bytes currently retained; always ≤ the constructor's budget. */
        val currentBytes: Int,
        val entries: Int,
    ) {
        /** Decoded frames per requested frame: 0 is all hits, 1 is every frame decoded. */
        val decodeRatio: Double get() = if (gets == 0L) 0.0 else decodes.toDouble() / gets
    }

    private class Entry(val image: ImageBitmap, val bytes: Int)

    private val lock = Any()

    /** Access-ordered, so iteration starts at the least recently used frame. */
    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {}

    /** Frames of clips too long to retain: the last two, so prefetch → get is still a hit. Not in [bytes]. */
    private val passing = object : LinkedHashMap<String, Entry>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > 2
    }

    /** One lock per key while it decodes, so two callers never decode the same frame twice. */
    private val decoding = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private var bytes = 0
    /** Advanced by [clear] and a full [trim]: a decode that started before must not refill the cache after it. */
    private var generation = 0L
    private var gets = 0L
    private var hits = 0L
    private var decodes = 0L
    private var bytesDecoded = 0L
    private var evictions = 0L

    /**
     * The frame at [frameIndex] of [assetPath], decoded for a longest side of at most [targetPx], or null when the
     * asset is missing or undecodable.
     *
     * A repeated call with the same three values is a hit and the same [ImageBitmap] instance is returned. Never
     * upscales: a target larger than the asset returns the asset's own size, because a bigger bitmap is memory spent
     * on pixels the source does not have.
     */
    fun get(assetPath: String, frameIndex: Int, targetPx: Int): ImageBitmap? {
        synchronized(lock) { gets++ }
        if (targetPx <= 0) return null
        val key = key(assetPath, frameIndex, targetPx)
        cached(key)?.let { return it }
        val keyLock = decoding.computeIfAbsent(key) { Any() }
        try {
            synchronized(keyLock) {
                // Another caller may have decoded it while this one waited for the key.
                cached(key)?.let { return it }
                val started = synchronized(lock) { generation }
                val decoded = decode(assetPath, frameIndex, targetPx) ?: return null
                synchronized(lock) {
                    decodes++
                    bytesDecoded += decoded.second
                    // 11-22 (OCR): cleared or trimmed to nothing while decoding — hand the frame over, keep nothing.
                    if (generation != started) return decoded.first
                    val entry = Entry(decoded.first, decoded.second)
                    val frames = source.frameCount(assetPath)
                    if (frames > 0 && frames.toLong() * decoded.second > maxBytes) {
                        passing[key] = entry
                    } else {
                        // A second decode of the same key (its lock was released and re-made) replaces, not adds.
                        entries.put(key, entry)?.let { bytes -= it.bytes }
                        bytes += decoded.second
                        evictDownTo(maxBytes)
                    }
                }
                return decoded.first
            }
        } finally {
            decoding.remove(key, keyLock)
        }
    }

    private fun cached(key: String): ImageBitmap? = synchronized(lock) {
        (entries[key] ?: passing[key])?.image?.also { hits++ }
    }

    /**
     * Decodes the frame now, so the next [get] is a hit.
     *
     * Same return value as [get] so a caller that is already on a background thread can hand the frame over; a
     * caller that only warms the cache ignores it.
     */
    fun prefetch(assetPath: String, frameIndex: Int, targetPx: Int): ImageBitmap? =
        get(assetPath, frameIndex, targetPx)

    /**
     * Drops cached frames under memory pressure.
     *
     * The level is `ComponentCallbacks2.onTrimMemory`'s, wired by the host: hidden or complete clears everything;
     * background keeps a quarter; running low keeps half. The caller may keep showing an evicted frame — hence no
     * recycle.
     */
    fun trim(level: Int) {
        val budget = when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> 0
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> 0
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> maxBytes / 4
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> maxBytes / 8
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> maxBytes / 4
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> maxBytes / 2
            else -> return
        }
        synchronized(lock) {
            evictDownTo(budget)
            if (budget == 0) {
                passing.clear()
                generation++
            }
        }
    }

    /** Forgets every frame. The bitmaps already handed to a composable stay valid until the GC sees them. */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            passing.clear()
            bytes = 0
            generation++
        }
    }

    fun stats(): Stats = synchronized(lock) {
        Stats(
            gets = gets,
            hits = hits,
            decodes = decodes,
            bytesDecoded = bytesDecoded,
            evictions = evictions,
            currentBytes = bytes,
            entries = entries.size,
        )
    }

    /** Evicts least-recently-used frames until [budget] bytes remain. Must be called under [lock]. */
    private fun evictDownTo(budget: Int) {
        val it = entries.entries.iterator()
        while (bytes > budget && it.hasNext()) {
            val eldest = it.next()
            it.remove()
            bytes -= eldest.value.bytes
            evictions++
        }
    }

    /**
     * The bitmap for one frame, decoded at most [targetPx] on its longest side.
     *
     * Two passes: bounds first (the decoder does not allocate for `inJustDecodeBounds`), then a power-of-two
     * `inSampleSize` near the target, then an exact scale. The intermediate bitmap is recycled because it has never
     * been handed out; only frames that leave the cache are left to the GC.
     */
    private fun decode(assetPath: String, frameIndex: Int, targetPx: Int): Pair<ImageBitmap, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        (source.open(assetPath, frameIndex) ?: return null).use { BitmapFactory.decodeStream(it, null, bounds) }
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        val longest = maxOf(width, height)
        var sample = 1
        while (longest / (sample * 2) >= targetPx) sample *= 2

        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = (source.open(assetPath, frameIndex) ?: return null)
            .use { BitmapFactory.decodeStream(it, null, options) } ?: return null

        val decodedLongest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (decodedLongest > targetPx) {
            val scale = targetPx.toFloat() / decodedLongest
            val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, w, h, true).also {
                if (it !== bitmap) bitmap.recycle()
            }
        } else {
            bitmap
        }
        val image = scaled.asImageBitmap()
        val retained = scaled.allocationByteCount.takeIf { it > 0 } ?: (scaled.rowBytes * scaled.height)
        return image to retained
    }

    private fun key(assetPath: String, frameIndex: Int, targetPx: Int): String =
        "$assetPath\u0000$frameIndex\u0000$targetPx"

    companion object {
        /** 8 MiB: roughly eight full 512×512 frames, or dozens at the sizes the UI actually shows. */
        const val DEFAULT_MAX_BYTES = 8 * 1024 * 1024
    }
}

/**
 * Where a mascot frame's bytes come from.
 *
 * An interface rather than an `AssetManager` inside the cache so a host can decode synthetic frames with exact
 * dimensions and a byte count it controls. The production source lists `<assetPath>/` once and opens the Nth name.
 */
interface MascotFrameSource {
    /** A fresh stream for every call: the decoder reads the bounds and then the pixels through two opens. */
    fun open(assetPath: String, frameIndex: Int): InputStream?

    /** How many frames the clip at [assetPath] has, or -1 when unknown (then every frame may be retained). */
    fun frameCount(assetPath: String): Int = -1
}

/** The app's assets, `mascot/<state>/<sorted names>`, matching `Mascot.kt`'s clip layout. */
class AssetMascotFrameSource(private val assets: AssetManager) : MascotFrameSource {
    /** The sorted names per asset directory, read once; the asset tree does not change while the app runs. */
    private val names = mutableMapOf<String, List<String>>()

    private fun list(assetPath: String): List<String> = synchronized(names) {
        names.getOrPut(assetPath) {
            runCatching { assets.list(assetPath)?.sorted().orEmpty() }.getOrDefault(emptyList())
        }
    }

    override fun open(assetPath: String, frameIndex: Int): InputStream? {
        val name = list(assetPath).getOrNull(frameIndex) ?: return null
        return runCatching { assets.open("$assetPath/$name") }.getOrNull()
    }

    override fun frameCount(assetPath: String): Int = list(assetPath).size
}

/**
 * The non-Compose seam for `Mascot.kt`.
 *
 * `Mascot.kt` currently decodes at two places inside its LaunchedEffect. M12a's rule is that a worker does not edit
 * @Composable code, so this class is what the UI should call instead; see the report for the exact lines. A decoder
 * owns one [MascotFrameCache], and [MascotFrames.of] keeps one per process so switching screens does not throw the
 * cache away.
 */
class MascotDecoder(context: Context, maxBytes: Int = MascotFrameCache.DEFAULT_MAX_BYTES) {
    private val cache = MascotFrameCache(
        source = AssetMascotFrameSource(context.applicationContext.assets),
        maxBytes = maxBytes,
    )

    /** The frame the composable should show; `targetPx` is the longest side it will occupy on screen. */
    fun frame(assetPath: String, frameIndex: Int, targetPx: Int): ImageBitmap? =
        cache.get(assetPath, frameIndex, targetPx)

    /** Warms the next frame. */
    fun prefetch(assetPath: String, frameIndex: Int, targetPx: Int): ImageBitmap? =
        cache.prefetch(assetPath, frameIndex, targetPx)

    /** `onTrimMemory(level)` hook. */
    fun trim(level: Int) = cache.trim(level)

    fun clear() = cache.clear()

    fun stats(): MascotFrameCache.Stats = cache.stats()
}

/** One decoder per process, so the cache survives recomposition and screen changes. */
object MascotFrames {
    @Volatile
    private var shared: MascotDecoder? = null

    fun of(context: Context): MascotDecoder =
        shared ?: synchronized(this) {
            shared ?: MascotDecoder(context.applicationContext).also { shared = it }
        }

    /**
     * The `onTrimMemory` hook for the host activity/application:
     *
     * ```
     * override fun onTrimMemory(level: Int) { MascotFrames.trim(this, level); super.onTrimMemory(level) }
     * ```
     */
    fun trim(context: Context, level: Int) = of(context).trim(level)

    /**
     * Rounds a measured pixel size to one of four cache buckets.
     *
     * The cache key includes `targetPx`; a composable that passes its exact sub-pixel size would decode a new
     * bitmap for every one-pixel change and blow the budget. The UI should pass a stable tier instead.
     */
    fun tierFor(targetPx: Int): Int = when {
        targetPx <= 64 -> 64
        targetPx <= 128 -> 128
        targetPx <= 256 -> 256
        else -> 512
    }
}
