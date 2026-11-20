/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Source:  app/src/main/java/com/wangzan101/mika/cap/phone/a11y/PhoneOcr.kt
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.m0c.display
 *  - the result type is our own list of (text, pixel bounds, confidence) rather than Mika's grid type, because
 *    our taps take pixels
 *  - the engine is an interface: the ML Kit clients cannot exist in a unit test, and everything above this line
 *    (which lines to trust, how they map onto controls) is where the judgement lives
 *  - the bitmap is never recycled by this class: its caller owns the capture and may want it for the model
 */
package dev.pocketagent.m0c.display

import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One recognised line, in pixels. */
data class OcrLine(val text: String, val bounds: List<Int>, val confidence: Float? = null)

/**
 * Reads the text on a picture of the screen.
 *
 * Two implementations: [MlKitOcr] on a device, and whatever a test passes. Everything that decides *what to do
 * with* the text is above this interface, so the interesting rules are testable without a recogniser.
 */
interface ScreenOcr {
    /** Throws when no recogniser could read the picture at all — that is not the same as "no text here". */
    suspend fun read(png: ByteArray): List<OcrLine>
}

/**
 * ML Kit text recognition, with both bundled models.
 *
 * Mika runs the Chinese and the Latin model over the same frame and keeps whichever lines come back, because a
 * screen here mixes both ("AndroidWifi", "Metered network"). Both models ship inside the apps' own assets, so
 * nothing needs Google Play services, and both run on the device: a screen read never leaves the phone.
 *
 * One model failing is not "the screen has no text": only when *every* recogniser fails does this throw, and the
 * caller then reports that OCR failed rather than pretending the screen was blank.
 */
class MlKitOcr(
    private val chinese: () -> com.google.mlkit.vision.text.TextRecognizer = {
        com.google.mlkit.vision.text.TextRecognition.getClient(
            com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions.Builder().build(),
        )
    },
    private val latin: () -> com.google.mlkit.vision.text.TextRecognizer = {
        com.google.mlkit.vision.text.TextRecognition.getClient(
            com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS,
        )
    },
) : ScreenOcr {

    override suspend fun read(png: ByteArray): List<OcrLine> {
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
            ?: throw IllegalStateException("screen capture is not a decodable picture")
        val recognizers = try {
            listOf(chinese(), latin())
        } catch (t: Throwable) {
            bitmap.recycle()
            throw t
        }
        val image = try {
            com.google.mlkit.vision.common.InputImage.fromBitmap(bitmap, 0)
        } catch (t: Throwable) {
            bitmap.recycle()
            throw t
        }
        return suspendCancellableCoroutine { continuation ->
            val remaining = AtomicInteger(recognizers.size)
            val succeeded = AtomicInteger(0)
            val lines = Collections.synchronizedList(mutableListOf<OcrLine>())

            fun finish(result: com.google.mlkit.vision.text.Text?) {
                if (result != null) succeeded.incrementAndGet()
                result?.textBlocks?.forEach { block ->
                    block.lines.forEach { line ->
                        val box = line.boundingBox ?: return@forEach
                        val value = line.text.trim()
                        if (value.isNotEmpty()) {
                            lines += OcrLine(
                                text = value,
                                bounds = listOf(box.left, box.top, box.right, box.bottom),
                                // Some models report no confidence (0); treat it as "not given".
                                confidence = line.confidence.takeIf { it > 0f },
                            )
                        }
                    }
                }
                if (remaining.decrementAndGet() == 0) {
                    val complete = lines.toList()
                    bitmap.recycle()
                    if (continuation.isActive) {
                        if (succeeded.get() == 0) {
                            continuation.resumeWithException(IllegalStateException("text recognition failed"))
                        } else {
                            continuation.resume(complete)
                        }
                    }
                }
            }

            for (recognizer in recognizers) {
                try {
                    recognizer.process(image).addOnCompleteListener { done ->
                        if (!done.isSuccessful) {
                            android.util.Log.w("M0C", "ocr recognizer failed", done.exception)
                        }
                        finish(if (done.isSuccessful) done.result else null)
                    }
                } catch (t: Throwable) {
                    android.util.Log.w("M0C", "ocr recognizer failed", t)
                    finish(null)
                }
            }
        }
    }
}
