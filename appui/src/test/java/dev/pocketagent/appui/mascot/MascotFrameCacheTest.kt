package dev.pocketagent.appui.mascot

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * M12a: the frame cache's two promises, on the real codec.
 *
 * The cache exists to remove a measurable waste — a full 512×512 decode per frame — without changing what is drawn.
 * So the tests look at the three numbers that prove it: the same frame is decoded once, the decoded bitmap is the
 * target size (not the asset's), and the retained bytes never exceed the budget no matter how many scenes and frames
 * are visited. A synthetic asset source keeps the tests off the real artwork and gives exact dimensions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MascotFrameCacheTest {

    /** Serves PNGs of an exact size, counting how many streams the decoder opens. */
    private class FakeSource(
        private val width: Int,
        private val height: Int,
        private val frames: Map<String, Int> = emptyMap(),
    ) : MascotFrameSource {
        val opens = AtomicInteger()
        /** Runs as a decode opens its stream: a clear or a trim that lands mid-decode. */
        var onOpen: () -> Unit = {}

        override fun frameCount(assetPath: String): Int = frames[assetPath] ?: -1

        override fun open(assetPath: String, frameIndex: Int): InputStream? {
            opens.incrementAndGet()
            onOpen()
            return ByteArrayInputStream(png(width, height, seed = assetPath.hashCode() + frameIndex))
        }

        private fun png(width: Int, height: Int, seed: Int): ByteArray {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(width * height)
            val base = 0xFF000000.toInt() or (seed and 0x00FFFFFF)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    // A texture, not one colour: the decoder's sample path must see a real picture.
                    pixels[y * width + x] = if ((x / 8 + y / 8) % 2 == 0) base else 0xFFE0E0E0.toInt()
                }
            }
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            return out.toByteArray()
        }
    }

    @Test
    fun aClearDuringADecodeHandsTheFrameOverButKeepsNothing() {
        // 11-22 (OCR): a decode in flight used to refill the cache after clear()/trim(UI_HIDDEN) returned.
        val source = FakeSource(512, 512)
        val cache = MascotFrameCache(source)
        source.onOpen = { cache.clear() }
        assertNotNull("the caller still gets its frame", cache.get("mascot/idle", 1, 128))
        assertEquals(0, cache.stats().entries)
        assertEquals(0, cache.stats().currentBytes)
    }

    @Test
    fun sameKeyDecodesOnce() {
        val source = FakeSource(512, 512)
        val cache = MascotFrameCache(source)
        val first = cache.get("mascot/idle", 3, 128)
        assertNotNull("the synthetic frame must decode", first)
        val second = cache.get("mascot/idle", 3, 128)

        assertSame("a hit returns the very frame already decoded", first, second)
        assertEquals(1, cache.stats().decodes)
        assertEquals(1, cache.stats().hits)
        assertEquals(2, cache.stats().gets)
        // One bounds pass and one pixel pass; the second get opens nothing at all.
        assertEquals("only one decode opened the asset", 2, source.opens.get())
    }

    @Test
    fun decodesAtTargetSizeNotFullSize() {
        val source = FakeSource(512, 512)
        val cache = MascotFrameCache(source)
        val image = cache.get("mascot/idle", 0, 128)!!

        assertEquals("the longest side is the target, not the asset", 128, image.width)
        assertEquals(128, image.height)
        val fullSizeBytes = 512 * 512 * 4
        assertTrue(
            "the retained frame must be far below a full-size decode: ${cache.stats().bytesDecoded}",
            cache.stats().bytesDecoded < fullSizeBytes,
        )
        assertTrue(
            "and no larger than the target can need",
            cache.stats().bytesDecoded <= 128 * 128 * 4,
        )
    }

    @Test
    fun cacheIsByteBoundedAcrossSceneChanges() {
        // Every frame is 128×128 → 65,536 bytes as ARGB_8888. A 200,000-byte budget fits three; the fourth frame
        // must evict the least recently used one, and the total must never be over the budget at any point.
        val cache = MascotFrameCache(FakeSource(128, 128), maxBytes = 200_000)
        var evictions = 0L
        for (scene in 0..2) {
            for (frame in 0..4) {
                val image = cache.get("mascot/scene$scene", frame, 128)
                assertNotNull(image)
                val stats = cache.stats()
                assertTrue(
                    "retained bytes must stay within the budget (scene=$scene frame=$frame): ${stats.currentBytes}",
                    stats.currentBytes <= 200_000,
                )
                assertTrue(
                    "the cache must not keep an unbounded number of frames: ${stats.entries}",
                    stats.entries <= 3,
                )
                evictions = stats.evictions
            }
        }
        assertTrue("a 15-frame tour over a three-frame budget must have evicted", evictions > 0)
    }

    @Test
    fun prefetchWarmsTheNextFrame() {
        val cache = MascotFrameCache(FakeSource(64, 64))
        val warmed = cache.prefetch("mascot/idle", 1, 64)
        assertNotNull(warmed)
        assertEquals(1, cache.stats().decodes)
        assertEquals(0, cache.stats().hits)

        val shown = cache.get("mascot/idle", 1, 64)
        assertSame("the prefetched frame is the one the animation gets", warmed, shown)
        assertEquals("and it was not decoded again", 1, cache.stats().decodes)
    }

    @Test
    fun trimDropsFramesButNeverRecyclesADisplayedOne() {
        val cache = MascotFrameCache(FakeSource(64, 64), maxBytes = 8 * 1024 * 1024)
        val shown = cache.get("mascot/idle", 0, 64)
        assertNotNull(shown)
        cache.get("mascot/idle", 1, 64)
        assertTrue(cache.stats().entries >= 2)

        // Hiding the UI is the strongest trim: the cache forgets everything. The frame the composable may still be
        // drawing must remain readable, which is why eviction never calls Bitmap.recycle.
        cache.trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(0, cache.stats().entries)
        assertEquals(0, cache.stats().currentBytes)
        val pixels = IntArray(64 * 64)
        shown!!.readPixels(pixels, 0, 0, 64, 64, 0, 64)
        assertTrue("a cached frame stays readable after eviction", pixels.any { it != 0 })
    }

    @Test
    fun aLoopTooLongToHoldDoesNotPushOutTheFramesThatFit() {
        // 64×64 frames are 16,384 bytes. The budget holds 12. The header's loop has 240 frames (never fits); the
        // card's small clip has 4 (fits). Before 11-22 the long loop evicted the small one every lap.
        val cache = MascotFrameCache(
            FakeSource(64, 64, frames = mapOf("mascot/idle" to 240, "mascot/card" to 4)),
            maxBytes = 12 * 16_384,
        )
        val card = (0..3).map { cache.get("mascot/card", it, 64) }
        for (frame in 0 until 40) cache.get("mascot/idle", frame, 64)
        (0..3).forEach { assertSame("the small clip's frame $it is still cached", card[it], cache.get("mascot/card", it, 64)) }
        assertTrue("the long loop is not counted in the retained bytes", cache.stats().currentBytes <= 4 * 16_384)
    }

    @Test
    fun aPrefetchedFrameOfALongLoopIsStillAHit() {
        val cache = MascotFrameCache(FakeSource(64, 64, frames = mapOf("mascot/idle" to 240)), maxBytes = 12 * 16_384)
        val warmed = cache.prefetch("mascot/idle", 7, 64)
        assertSame(warmed, cache.get("mascot/idle", 7, 64))
        assertEquals(1, cache.stats().decodes)
    }

    @Test
    fun concurrentCallersForOneFrameDecodeItOnce() {
        val source = FakeSource(256, 256)
        val cache = MascotFrameCache(source)
        val threads = (0 until 6).map { Thread { cache.get("mascot/idle", 2, 128) } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1, cache.stats().decodes)
    }

    @Test
    fun clearForgetsEverything() {
        val cache = MascotFrameCache(FakeSource(64, 64))
        cache.get("mascot/idle", 0, 64)
        cache.clear()
        assertEquals(0, cache.stats().entries)
        assertEquals(0, cache.stats().currentBytes)
    }
}
