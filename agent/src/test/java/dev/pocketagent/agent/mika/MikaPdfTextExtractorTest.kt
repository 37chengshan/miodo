package dev.pocketagent.agent.mika

import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.agent.mika.capabilities.MikaAttachments
import dev.pocketagent.agent.mika.capabilities.MikaPdfTextExtractor
import dev.pocketagent.agent.mika.capabilities.PdfDocument
import dev.pocketagent.agent.mika.capabilities.PdfRenderRequest
import dev.pocketagent.agent.mika.capabilities.PdfTextResult
import dev.pocketagent.m0c.display.OcrLine
import dev.pocketagent.m0c.display.ScreenOcr
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lane C4b: the PDF path is bounded and every page's outcome is named.
 *
 * The renderer is a seam, so this runs on the JVM without a real PDF: pages are byte strings the fake OCR reads.
 * The Android implementation is [AndroidPdfDocumentOpener] and uses the platform PdfRenderer.
 */
class MikaPdfTextExtractorTest {

    private class FakePage(val png: ByteArray?)
    private class FakeDocument(private val pages: List<FakePage>) : PdfDocument {
        val requests = mutableListOf<PdfRenderRequest>()
        var closed = false
        override val pageCount: Int get() = pages.size
        override fun renderPage(index: Int, request: PdfRenderRequest): ByteArray? {
            requests += request
            return pages[index].png
        }
        override fun close() { closed = true }
    }

    private class FakeOcr(private val failureOn: String? = null) : ScreenOcr {
        override suspend fun read(png: ByteArray): List<OcrLine> {
            val text = png.toString(Charsets.UTF_8)
            if (failureOn != null && text == failureOn) throw IllegalStateException("recogniser unavailable")
            return if (text.isEmpty()) emptyList() else listOf(OcrLine(text, listOf(0, 0, 100, 20)))
        }
    }

    private fun attachment() = OutgoingAttachment("report.pdf", "application/pdf", byteArrayOf(1, 2, 3))
    private fun page(text: String) = FakePage(text.toByteArray())

    @Test
    fun pagesAreRenderedWithTheBoundedRequestAndTheirTextIsJoined() = runBlocking {
        val document = FakeDocument(listOf(page("第一页"), page("第二页")))
        val result = MikaPdfTextExtractor(FakeOcr(), opener = { document }).extract(attachment())
        assertTrue("the PDF is read", result is PdfTextResult.Text)
        assertTrue((result as PdfTextResult.Text).text.contains("第一页"))
        assertTrue(result.text.contains("第二页"))
        assertTrue("both pages were asked for", result.truncated.isEmpty())
        assertEquals("the DPI and longest edge are bounded", listOf(144 to 1600, 144 to 1600), document.requests.map { it.targetDpi to it.maxDimensionPx })
        assertTrue("the document is closed", document.closed)
    }

    @Test
    fun aLongPdfStopsAtThePageCapAndSaysSo() = runBlocking {
        val document = FakeDocument(listOf(page("one"), page("two"), page("three")))
        val result = MikaPdfTextExtractor(FakeOcr(), opener = { document }, maxPages = 2).extract(attachment())
        assertTrue(result is PdfTextResult.Text)
        assertEquals("one\n\ntwo", (result as PdfTextResult.Text).text)
        assertEquals("pdf_pages_truncated", result.truncated.single())
        assertEquals("only two pages were rendered", 2, document.requests.size)
    }

    @Test
    fun aTextCapIsItsOwnTruncationCode() = runBlocking {
        val document = FakeDocument(listOf(page("0123456789")))
        val result = MikaPdfTextExtractor(FakeOcr(), opener = { document }, maxChars = 4).extract(attachment())
        assertTrue(result is PdfTextResult.Text)
        assertEquals("0123", (result as PdfTextResult.Text).text)
        assertEquals("pdf_text_truncated", result.truncated.single())
    }

    @Test
    fun renderOcrAndNoTextFailuresAreDistinct() = runBlocking {
        val render = MikaPdfTextExtractor(FakeOcr(), opener = { FakeDocument(listOf(FakePage(null))) }).extract(attachment())
        assertTrue(render is PdfTextResult.Failed)
        assertEquals("pdf_render_failed", (render as PdfTextResult.Failed).code)

        val ocr = MikaPdfTextExtractor(FakeOcr(failureOn = "bad page"), opener = {
            FakeDocument(listOf(page("bad page")))
        }).extract(attachment())
        assertEquals("pdf_ocr_failed", (ocr as PdfTextResult.Failed).code)

        val empty = MikaPdfTextExtractor(FakeOcr(), opener = {
            FakeDocument(listOf(FakePage(ByteArray(0))))
        }).extract(attachment())
        assertEquals("pdf_no_text", (empty as PdfTextResult.Failed).code)

        val open = MikaPdfTextExtractor(FakeOcr(), opener = { throw IllegalStateException("not a PDF") }).extract(attachment())
        assertEquals("pdf_open_failed", (open as PdfTextResult.Failed).code)
    }

    @Test
    fun theAttachmentAdapterCarriesTheExtractorsTypedFailure() = runBlocking {
        val document = FakeDocument(listOf(page("one"), page("two"), page("three")))
        val extractor = MikaPdfTextExtractor(FakeOcr(), opener = { document }, maxPages = 2)
        val result = MikaAttachments(vision = false, pdfText = extractor::extract).parts(listOf(attachment()))
        assertEquals(1, result.parts.size)
        assertTrue((result.parts.single() as com.wangzan101.mika.core.model.Part.Text).text.endsWith("one\n\ntwo"))
        assertEquals("pdf_pages_truncated", result.failures.single().code)
    }
}
