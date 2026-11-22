package dev.pocketagent.appui.gate

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.pocketagent.agent.vision.VisionCropPlan
import dev.pocketagent.agent.vision.VisionLocator
import dev.pocketagent.agent.vision.VisionPng
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisionEncodingTest {
    @Test
    fun bothUploadsFitTheByteBudgetAndTheFirstHasItsEncodedDimensions() {
        val random = Random(12)
        val original = Bitmap.createBitmap(
            IntArray(1080 * 1440) { random.nextInt() or 0xff000000.toInt() }, 1080, 1440, Bitmap.Config.ARGB_8888,
        )
        val bytes = try {
            ByteArrayOutputStream().use { output ->
                assertTrue(original.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            original.recycle()
        }

        val first = checkNotNull(VisionPng.wholeForUpload(bytes))
        val crop = checkNotNull(VisionPng.confirmCrop(bytes, VisionLocator.Box(100, 200, 1000, 1300)))
        for (image in listOf(first.png, crop)) {
            assertTrue(image.size <= VisionCropPlan.MAX_BYTES)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
            assertTrue(bounds.outWidth in 1..VisionCropPlan.MAX_EDGE)
            assertTrue(bounds.outHeight in 1..VisionCropPlan.MAX_EDGE)
            if (image === first.png) {
                assertEquals(bounds.outWidth, first.width)
                assertEquals(bounds.outHeight, first.height)
            }
        }
    }
}
