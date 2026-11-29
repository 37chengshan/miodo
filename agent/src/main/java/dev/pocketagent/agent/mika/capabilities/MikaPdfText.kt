package dev.pocketagent.agent.mika.capabilities

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.m0c.display.ScreenOcr
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lane C4b: PDF text through the platform's own renderer, then the same local OCR the screen fallback uses.
 *
 * There is no in-process PDF text library in this build. [PdfRenderer] is the platform API already on the phone,
 * so each page is rendered to a bounded bitmap and handed to [ScreenOcr]; the result is ordinary text for
 * [MikaAttachments], plus typed truncation/failure codes. No page is silently skipped: a render failure, an OCR
 * failure and a document with no text are different codes.
 *
 * Bounds are deliberate: at most [maxPages] pages, at most [maxDimensionPx] on the longest edge, and a total text
 * cap. A large PDF therefore costs a bounded amount of memory and time and says it was cut rather than pretending
 * it was read whole.
 *
 * The opener and the page renderer are seams, so the JVM/Robolectric test can supply pages without a real PDF.
 */
sealed interface PdfTextResult {
    /** [truncated] carries the stable codes of the bounds that were hit (`pdf_pages_truncated`, `pdf_text_truncated`). */
    data class Text(val text: String, val truncated: List<String> = emptyList()) : PdfTextResult
    data class Failed(val code: String, val message: String) : PdfTextResult
}

data class PdfRenderRequest(val targetDpi: Int, val maxDimensionPx: Int)

interface PdfDocument : Closeable {
    val pageCount: Int
    /** A whole PNG of page [index], or null when this page could not be rendered. */
    fun renderPage(index: Int, request: PdfRenderRequest): ByteArray?
}

fun interface PdfDocumentOpener {
    fun open(bytes: ByteArray): PdfDocument
}

class MikaPdfTextExtractor(
    private val ocr: ScreenOcr,
    private val opener: PdfDocumentOpener = AndroidPdfDocumentOpener(),
    private val maxPages: Int = 20,
    private val targetDpi: Int = 144,
    private val maxDimensionPx: Int = 1600,
    private val maxChars: Int = 40_000,
) {
    init {
        require(maxPages in 1..100) { "maxPages must be 1..100" }
        require(targetDpi in 72..300) { "targetDpi must be 72..300" }
        require(maxDimensionPx in 320..2400) { "maxDimensionPx must be 320..2400" }
        require(maxChars > 0)
    }

    suspend fun extract(attachment: OutgoingAttachment): PdfTextResult {
        val document = runCatching { opener.open(attachment.bytes) }.getOrElse {
            return PdfTextResult.Failed("pdf_open_failed", "The PDF could not be opened by the platform renderer.")
        }
        return document.use { doc ->
            val pages = min(doc.pageCount, maxPages)
            if (pages <= 0) return@use PdfTextResult.Failed("pdf_no_text", "The PDF has no readable pages.")
            val text = StringBuilder()
            for (index in 0 until pages) {
                val png = runCatching { doc.renderPage(index, PdfRenderRequest(targetDpi, maxDimensionPx)) }
                    .getOrNull()
                    ?: return@use PdfTextResult.Failed("pdf_render_failed", "Page ${index + 1} could not be rendered.")
                val lines = runCatching { ocr.read(png) }.getOrElse {
                    return@use PdfTextResult.Failed("pdf_ocr_failed", "Local OCR could not read page ${index + 1}.")
                }
                val pageText = lines.joinToString("\n") { it.text.trim() }.trim()
                if (pageText.isNotEmpty()) {
                    if (text.isNotEmpty()) text.append("\n\n")
                    text.append(pageText)
                }
            }
            if (text.isBlank()) return@use PdfTextResult.Failed("pdf_no_text", "Local OCR found no text in this PDF.")
            val truncated = mutableListOf<String>()
            if (doc.pageCount > maxPages) truncated += "pdf_pages_truncated"
            val body = if (text.length > maxChars) {
                truncated += "pdf_text_truncated"
                text.take(maxChars).toString()
            } else {
                text.toString()
            }
            PdfTextResult.Text(body, truncated)
        }
    }
}

/**
 * The platform implementation: a seekable temp file, [PdfRenderer], then a bounded bitmap per page encoded as PNG
 * for [ScreenOcr]. The file and descriptor are deleted when [PdfDocument.close] runs.
 */
class AndroidPdfDocumentOpener : PdfDocumentOpener {
    override fun open(bytes: ByteArray): PdfDocument {
        val file = File.createTempFile("mika-pdf-", ".pdf")
        val descriptor = try {
            file.writeBytes(bytes)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (t: Throwable) {
            runCatching { descriptor.close() }
            file.delete()
            throw t
        }
        return object : PdfDocument {
            override val pageCount: Int get() = renderer.pageCount

            override fun renderPage(index: Int, request: PdfRenderRequest): ByteArray? {
                val page = renderer.openPage(index)
                return try {
                    if (page.width <= 0 || page.height <= 0) return null
                    val scale = min(
                        request.targetDpi / 72.0,
                        min(
                            request.maxDimensionPx.toDouble() / page.width,
                            request.maxDimensionPx.toDouble() / page.height,
                        ),
                    )
                    val width = (page.width * scale).roundToInt().coerceAtLeast(1)
                    val height = (page.height * scale).roundToInt().coerceAtLeast(1)
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    try {
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        ByteArrayOutputStream().use { out ->
                            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
                            out.toByteArray()
                        }
                    } finally {
                        bitmap.recycle()
                    }
                } finally {
                    page.close()
                }
            }

            override fun close() {
                renderer.close()
                descriptor.close()
                file.delete()
            }
        }
    }
}
