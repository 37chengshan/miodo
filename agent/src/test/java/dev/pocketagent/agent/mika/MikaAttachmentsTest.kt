package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Part
import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.agent.mika.capabilities.MikaAttachments
import dev.pocketagent.agent.mika.capabilities.PdfTextResult
import dev.pocketagent.m0c.display.OcrLine
import dev.pocketagent.m0c.display.ScreenOcr
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lane C4: attachment formats must be declared and failures must be specific.
 *
 * The old `OutgoingAttachment.promptParts` sent every non-image as UTF-8, so a PDF or binary became garbage, and an
 * image was silently removed for a model without vision. This adapter names the text, PDF, image/vision and
 * image/OCR outcomes and reports the ones it cannot inject; the loop must not receive an empty prompt for a file
 * the owner sent.
 */
class MikaAttachmentsTest {
    @Test
    fun theEntryPlannerGetsExtractedTextAndFailuresBeforeItCallsTheModel() = runBlocking {
        val result = MikaAttachments(vision = false, ocr = FakeOcr(),
            pdfText = { PdfTextResult.Text("extracted document") }).parts(listOf(image(), pdf().copy(bytes = byteArrayOf(4, 5, 6))))
        val planner = result.plannerAttachments()
        assertTrue(planner.none { it.isImage || it.mime == "application/pdf" })
        assertTrue(planner.any { it.bytes.toString(Charsets.UTF_8).contains("extracted document") })
        assertTrue(planner.any { it.bytes.toString(Charsets.UTF_8).contains("12345") })
        val refused = MikaAttachments(vision = false).parts(listOf(image())).plannerAttachments()
        assertTrue(refused.single().bytes.toString(Charsets.UTF_8).contains("image_unreadable"))
    }

    private class FakeOcr(
        private val lines: List<String> = listOf("发票号 12345"),
        private val failure: Throwable? = null,
    ) : ScreenOcr {
        override suspend fun read(png: ByteArray): List<OcrLine> {
            failure?.let { throw it }
            return lines.mapIndexed { i, text -> OcrLine(text, bounds = listOf(0, i * 20, 400, i * 20 + 18)) }
        }
    }

    private fun image() = OutgoingAttachment("scan.png", "image/png", byteArrayOf(1, 2, 3))
    private fun pdf() = OutgoingAttachment("report.pdf", "application/pdf", byteArrayOf(1, 2, 3))
    private fun txt(body: String, mime: String = "text/plain") = OutgoingAttachment("notes.txt", mime, body.toByteArray())

    @Test
    fun textAttachmentsBecomeTextAndBinaryIsNamedNotMangled() = runBlocking {
        val result = MikaAttachments(vision = false).parts(listOf(txt("会议记录：下次周会周三"), OutgoingAttachment("photo.bin", "application/octet-stream", byteArrayOf(0, 1, 2))))
        assertEquals("one readable text part", 1, result.parts.size)
        val part = result.parts.single() as Part.Text
        assertTrue("the body is the file's own text", part.text.endsWith("会议记录：下次周会周三"))
        assertEquals("binary is not injected", 1, result.failures.size)
        assertEquals("format_not_supported", result.failures.single().code)
    }

    @Test
    fun aPdfUsesTheHostExtractorOrSaysItCannot() = runBlocking {
        val extracted = MikaAttachments(vision = false, pdfText = { PdfTextResult.Text("PDF 第一页正文") }).parts(listOf(pdf()))
        assertEquals(1, extracted.parts.size)
        assertTrue((extracted.parts.single() as Part.Text).text.endsWith("PDF 第一页正文"))
        assertTrue("nothing failed when the host can extract", extracted.failures.isEmpty())

        val refused = MikaAttachments(vision = false).parts(listOf(pdf()))
        assertTrue("the PDF is not decoded as UTF-8 garbage", refused.parts.isEmpty())
        assertEquals("pdf_text_unavailable", refused.failures.single().code)
    }

    @Test
    fun imageVisionAndLocalOcrAreDifferentOutcomes() = runBlocking {
        val vision = MikaAttachments(vision = true).parts(listOf(image()))
        val imagePart = vision.parts.single() as Part.Image
        assertEquals("image/png", imagePart.mime)
        assertEquals("AQID", imagePart.pngBase64)

        val ocr = MikaAttachments(vision = false, ocr = FakeOcr()).parts(listOf(image()))
        val ocrText = ocr.parts.single() as Part.Text
        assertTrue("the image's text reaches the text-only model", ocrText.text.endsWith("发票号 12345"))
        assertTrue("and the failure list does not claim an unreadable picture", ocr.failures.isEmpty())

        val blind = MikaAttachments(vision = false).parts(listOf(image()))
        assertTrue("no vision and no OCR is not an empty prompt", blind.parts.isEmpty())
        assertEquals("image_unreadable", blind.failures.single().code)
    }

    @Test
    fun anOcrFailureAndABlankImageAreNamed() = runBlocking {
        val failed = MikaAttachments(vision = false, ocr = FakeOcr(failure = IllegalStateException("no model"))).parts(listOf(image()))
        assertTrue(failed.parts.isEmpty())
        assertEquals("ocr_failed", failed.failures.single().code)

        val empty = MikaAttachments(vision = false, ocr = FakeOcr(lines = emptyList())).parts(listOf(image()))
        assertTrue(empty.parts.isEmpty())
        assertEquals("ocr_empty", empty.failures.single().code)
    }

    @Test
    fun theSameBytesAreNotInjectedTwice() = runBlocking {
        val adapter = MikaAttachments(vision = false)
        val first = adapter.parts(listOf(txt("同一份文件")))
        assertEquals(1, first.parts.size)
        val again = adapter.parts(listOf(txt("同一份文件")))
        assertTrue("a re-sent file adds no new part", again.parts.isEmpty())
        assertTrue("and no failure is invented", again.failures.isEmpty())
    }

    @Test
    fun malformedUtf8TextIsNotSilentlyDecoded() = runBlocking {
        val invalid = OutgoingAttachment("broken.txt", "text/plain", byteArrayOf(0xC3.toByte(), 0x28))
        val result = MikaAttachments(vision = false).parts(listOf(invalid))
        assertTrue(result.parts.isEmpty())
        assertEquals("not_text", result.failures.single().code)
    }
}
