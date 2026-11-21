package dev.pocketagent.appui.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import dev.pocketagent.agent.vision.VisionLocator
import dev.pocketagent.agent.vision.VisionPng
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * The two picture operations the vision locator uses, on the real codec.
 *
 * They live in the agent module and cannot run in its host tests (no Android bitmap classes); Robolectric has them,
 * so this is the one place the actual crop and frame are exercised rather than injected. The rules being checked
 * are the ones a fake cannot: the crop contains the marked region, the zoom is a real enlargement, the frame is
 * drawn on the original, and bytes that are not a PNG fail closed instead of becoming a plausible image.
 *
 * The test pictures are painted through [Bitmap.setPixels] rather than a Canvas: Canvas rendering is a no-op in this
 * host, and a test that draws nothing would pass every colour assertion for the wrong reason.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VisionPngTest {

    private val box = VisionLocator.Box(100, 200, 300, 400)

    /** 400 x 800, white, with a solid blue square exactly inside [box]. */
    private fun shot(width: Int = 400, height: Int = 800, mark: Boolean = true): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { Color.WHITE }
        if (mark) {
            for (y in box.top until box.bottom) {
                for (x in box.left until box.right) pixels[y * width + x] = Color.BLUE
            }
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray): Bitmap =
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: run {
                fail("the operation produced no picture")
                error("unreachable")
            }

    @Test
    fun `zoom crops the box with a margin and scales it up`() {
        val crop = decode(VisionPng.zoom(shot(), box))
        try {
            // The box is 200 x 200; with an 8% margin the crop is 250 x 250, and the 4x cap makes it 1000 x 1000.
            assertEquals("a square box stays square", crop.width, crop.height)
            assertTrue("the crop is larger than the box: ${crop.width}", crop.width >= 250)
            assertTrue("the crop stays a picture, not a poster: ${crop.width}", crop.width <= VisionPng.MAX_SIDE)
        } finally {
            crop.recycle()
        }
    }

    @Test
    fun `zoom keeps the marked region inside the close-up`() {
        val crop = decode(VisionPng.zoom(shot(), box))
        try {
            // The centre of the crop is the centre of the box: 200,300 on the original.
            assertEquals("the marked area is what the close-up shows", Color.BLUE, crop.getPixel(crop.width / 2, crop.height / 2))
        } finally {
            crop.recycle()
        }
    }

    @Test
    fun `frame draws a red border on the boxes edge of the original`() {
        val framed = decode(VisionPng.frame(shot(), box))
        try {
            // The stroke is three pixels wide at this size, written inside the box: (101,300) is on the left band.
            val edge = framed.getPixel(101, 300)
            assertEquals("the frame is red", Color.RED, edge)
            // The fill the frame encloses is untouched: this is a frame, not a redacted box.
            assertEquals(Color.BLUE, framed.getPixel(200, 300))
        } finally {
            framed.recycle()
        }
    }

    @Test
    fun `undecodable bytes fail closed`() {
        try {
            VisionPng.zoom(byteArrayOf(1, 2, 3), box)
            fail("a picture that cannot be decoded must not become a crop")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("PNG"))
        }
        try {
            VisionPng.frame(byteArrayOf(9, 9), box)
            fail("a picture that cannot be decoded must not become a framed image")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("PNG"))
        }
    }

    @Test
    fun `a box at the edge does not crop outside the picture`() {
        val edge = VisionLocator.Box(0, 0, 40, 40)
        val crop = decode(VisionPng.zoom(shot(), edge))
        try {
            assertTrue(crop.width > 0 && crop.height > 0)
        } finally {
            crop.recycle()
        }
    }
}
