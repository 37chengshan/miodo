package dev.pocketagent.appui.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.OpenableColumns
import dev.pocketagent.agent.OutgoingAttachment
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_SIDE = 1600
private const val MAX_TEXT_BYTES = 64 * 1024

internal suspend fun prepareOutgoingAttachments(context: Context, attachments: List<Attachment>): List<OutgoingAttachment>? =
    withContext(Dispatchers.IO) {
        runCatching { attachments.flatMap { prepareAttachment(context, it) } }.getOrNull()
    }

private fun prepareAttachment(context: Context, attachment: Attachment): List<OutgoingAttachment> {
    val uri = requireNotNull(attachment.uri)
    val resolver = context.contentResolver
    val name = if (uri.scheme != "content") attachment.name else
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: attachment.name
    return when (attachment.kind) {
        Attachment.Kind.Photo -> {
            val source = if (uri.scheme == "file") ImageDecoder.createSource(File(requireNotNull(uri.path)))
                else ImageDecoder.createSource(resolver, uri)
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (width, height) = attachmentDimensions(info.size.width, info.size.height)
                decoder.setTargetSize(width, height)
            }
            listOf(bitmap.jpeg(name))
        }
        Attachment.Kind.Pdf -> requireNotNull(resolver.openFileDescriptor(uri, "r")).use { descriptor ->
            PdfRenderer(descriptor).use { pdf ->
                require(pdf.pageCount > 0)
                (0 until minOf(pdf.pageCount, 4)).map { index ->
                    pdf.openPage(index).use { page ->
                        val (width, height) = attachmentDimensions(page.width, page.height)
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bitmap.jpeg("$name · ${index + 1}")
                    }
                }
            }
        }
        Attachment.Kind.Text -> requireNotNull(resolver.openInputStream(uri)).use { input ->
            val result = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (result.size() < MAX_TEXT_BYTES) {
                val count = input.read(buffer, 0, minOf(buffer.size, MAX_TEXT_BYTES - result.size()))
                if (count <= 0) break
                result.write(buffer, 0, count)
            }
            listOf(OutgoingAttachment(name, "text/plain", result.toByteArray()))
        }
    }
}

internal fun attachmentDimensions(width: Int, height: Int): Pair<Int, Int> {
    val ratio = (MAX_SIDE.toFloat() / maxOf(width, height)).coerceAtMost(1f)
    return (width * ratio).toInt().coerceAtLeast(1) to (height * ratio).toInt().coerceAtLeast(1)
}

private fun Bitmap.jpeg(name: String): OutgoingAttachment = try {
    val bytes = ByteArrayOutputStream()
    check(compress(Bitmap.CompressFormat.JPEG, 85, bytes))
    OutgoingAttachment(name, "image/jpeg", bytes.toByteArray())
} finally {
    recycle()
}
