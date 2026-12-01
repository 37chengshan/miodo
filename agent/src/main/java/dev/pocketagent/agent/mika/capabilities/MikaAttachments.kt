package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.model.Part
import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.m0c.display.ScreenOcr
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64

/**
 * Lane C4: the same attachment rules for the Mika run that the old planner already had.
 *
 * The old path sent every non-image attachment through [OutgoingAttachment.promptParts], which decodes the bytes
 * as UTF-8. A PDF or a docx therefore arrived as binary noise, and an image was silently dropped for a model without
 * vision. This adapter names each outcome instead: textual attachments become text, a host-supplied PDF extractor
 * becomes text, an image becomes an image part for a vision model or local OCR text otherwise, and anything the
 * run cannot read is a typed failure for the card, never an empty prompt.
 *
 * It also keeps the content hash of every part it injects. Re-sending the same file in a later turn does not
 * inject the same bytes again; the caller sees no new part for the duplicate.
 *
 * Wiring: the coordinator builds one adapter per run with the frozen model snapshot's vision flag and the local
 * OCR/PDF callbacks, then prepends [AttachmentParts.parts] to the run's first model request. `MikaRun` has no
 * attachment field today; adding `RunSpec.attachmentParts` (or the equivalent first-turn injection) is the
 * shared-file change.
 */
data class AttachmentFailure(val name: String, val code: String, val message: String)

data class AttachmentParts(
    val parts: List<Part>,
    val failures: List<AttachmentFailure>,
    /** The owner's file name for each part, index for index, so the planner and the user row keep "example.jpg". */
    val names: List<String> = emptyList(),
) {
    /** The entry planner receives the same readable content as the loop, never raw PDF bytes or an unsupported image. */
    fun plannerAttachments(): List<OutgoingAttachment> = parts.mapIndexedNotNull { index, part ->
        when (part) {
            is Part.Text -> OutgoingAttachment(textName(names.getOrNull(index) ?: "attachment-$index"), "text/plain", part.text.toByteArray(Charsets.UTF_8))
            is Part.Image -> OutgoingAttachment(names.getOrNull(index) ?: "attachment-$index", part.mime, Base64.getDecoder().decode(part.pngBase64))
            else -> null
        }
    } + failures.map { failure ->
        OutgoingAttachment("attachment-problem.txt", "text/plain",
            "Attachment ${failure.name} could not be read: ${failure.code}. ${failure.message}".toByteArray(Charsets.UTF_8))
    }

    private fun textName(name: String): String = if (name.endsWith(".txt", ignoreCase = true)) name else "$name.txt"
}

class MikaAttachments(
    /** The frozen main model's vision capability; false means images need local OCR or an explicit failure. */
    private val vision: Boolean,
    /** Local ML Kit OCR; null when this host has no recogniser. */
    private val ocr: ScreenOcr? = null,
    /** Host document extraction (the bundled `extract_pdf.py` or another controlled backend); null means PDF is unreadable. */
    private val pdfText: (suspend (OutgoingAttachment) -> PdfTextResult)? = null,
    /** One part's text cap; the failure list says when the rest was cut. */
    private val maxChars: Int = 40_000,
) {
    private val seen = mutableSetOf<String>()

    suspend fun parts(attachments: List<OutgoingAttachment>): AttachmentParts {
        val parts = mutableListOf<Part>()
        val failures = mutableListOf<AttachmentFailure>()
        val names = mutableListOf<String>()
        for (attachment in attachments) {
            val hash = hash(attachment.bytes)
            if (!seen.add(hash)) continue
            when {
                attachment.isImage -> when {
                    vision -> {
                        parts += Part.Image(
                            pngBase64 = Base64.getEncoder().encodeToString(attachment.bytes),
                            mime = attachment.mime,
                        )
                        names += attachment.name
                    }
                    ocr != null -> {
                        val text = runCatching { ocr!!.read(attachment.bytes) }.getOrElse {
                            failures += AttachmentFailure(attachment.name, "ocr_failed", "Local OCR could not read this image.")
                            continue
                        }
                        val joined = text.joinToString("\n") { it.text.trim() }.trim()
                        if (joined.isEmpty()) {
                            failures += AttachmentFailure(attachment.name, "ocr_empty", "Local OCR found no text in this image.")
                        } else {
                            addText(parts, failures, attachment.name, "image OCR", joined)
                        }
                    }
                    else -> failures += AttachmentFailure(
                        attachment.name, "image_unreadable",
                        "The main model cannot see images and this host has no local OCR.",
                    )
                }
                isTextual(attachment.mime) -> {
                    val text = decodeText(attachment.bytes)
                    if (text == null) {
                        failures += AttachmentFailure(attachment.name, "not_text", "This text attachment is not valid UTF-8.")
                    } else {
                        addText(parts, failures, attachment.name, "text", text)
                    }
                }
                attachment.mime == "application/pdf" -> {
                    val extractor = pdfText
                    if (extractor == null) {
                        failures += AttachmentFailure(
                            attachment.name, "pdf_text_unavailable",
                            "PDF text extraction is not available on this host; the file was not silently dropped.",
                        )
                    } else {
                        val extraction = runCatching { extractor(attachment) }.getOrElse {
                            failures += AttachmentFailure(attachment.name, "pdf_text_failed", "The PDF extractor failed.")
                            null
                        }
                        when (extraction) {
                            is PdfTextResult.Text -> {
                                addText(parts, failures, attachment.name, "PDF", extraction.text)
                                extraction.truncated.forEach { code ->
                                    failures += AttachmentFailure(
                                        attachment.name, code,
                                        "The PDF was only partly read ($code).",
                                    )
                                }
                            }
                            is PdfTextResult.Failed -> failures += AttachmentFailure(
                                attachment.name, extraction.code, extraction.message,
                            )
                            null -> Unit
                        }
                    }
                }
                else -> failures += AttachmentFailure(
                    attachment.name, "format_not_supported",
                    "This attachment format (${attachment.mime}) is not declared readable by this run.",
                )
            }
            // addText appends at most one part per attachment; keep the name list index-aligned with parts.
            while (names.size < parts.size) names += attachment.name
        }
        return AttachmentParts(parts, failures, names)
    }

    private fun addText(
        parts: MutableList<Part>,
        failures: MutableList<AttachmentFailure>,
        name: String,
        kind: String,
        text: String,
    ) {
        val body = if (text.length <= maxChars) text else text.take(maxChars)
        if (body.length < text.length) {
            failures += AttachmentFailure(name, "truncated", "Only the first $maxChars characters were injected.")
        }
        parts += Part.Text("Attachment $name ($kind):\n$body")
    }

    private fun decodeText(bytes: ByteArray): String? {
        if (bytes.any { it == 0.toByte() }) return null
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()
    }

    private fun isTextual(mime: String): Boolean =
        mime.startsWith("text/") || mime in TEXTUAL

    private fun hash(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        /** JSON, XML and YAML are text even though their MIME type does not start with `text/`. */
        val TEXTUAL = setOf("application/json", "application/xml", "application/x-yaml", "application/yaml")
    }
}

/**
 * The durable form of the attachments already queued behind a run.
 *
 * `EngineSession` keeps queued attachment bytes in a process-local map and only writes a boolean `hasAttachments`
 * into the queue file, so a process restart finds the line but not the file and must ask the owner to send it
 * again. This store writes the bytes and the conversation id with them, atomically, and refuses to hand a queued
 * file to another conversation (the queue item id is not an ownership proof by itself).
 *
 * Wiring: replace `EngineSession.queuedAttachments` with one instance per session, `put` where `enqueue` does,
 * `take` where `drainQueue` does, and `remove` after the send has started. The conversation id is the same one the
 * follow-up queue already uses.
 */
sealed interface QueuedAttachmentLookup {
    data class Found(val attachments: List<OutgoingAttachment>) : QueuedAttachmentLookup
    data class Missing(val code: String) : QueuedAttachmentLookup
}

class MikaQueuedAttachments(
    private val dir: File,
    private val conversationId: String,
    private val maxTotalBytes: Long = 64L * 1024 * 1024,
) {
    fun put(id: String, attachments: List<OutgoingAttachment>): Boolean {
        if (attachments.isEmpty()) return false
        val total = attachments.sumOf { it.bytes.size.toLong() }
        if (total > maxTotalBytes) return false
        return runCatching {
            dir.mkdirs()
            val target = fileFor(id)
            val temp = File(dir, target.name + ".tmp")
            val stream = FileOutputStream(temp)
            val out = DataOutputStream(stream.buffered())
            try {
                out.writeUTF(MAGIC)
                out.writeUTF(conversationId)
                out.writeInt(attachments.size)
                for (a in attachments) {
                    out.writeUTF(a.name)
                    out.writeUTF(a.mime)
                    out.writeInt(a.bytes.size)
                    out.write(a.bytes)
                }
                // Flush through the buffer, sync the fd, then close: the rename is the atomic step.
                out.flush()
                stream.fd.sync()
            } finally {
                out.close()
            }
            temp.renameTo(target) || runCatching { temp.copyTo(target, overwrite = true); temp.delete() }.isSuccess
        }.getOrDefault(false)
    }

    fun take(id: String): QueuedAttachmentLookup {
        val file = fileFor(id)
        if (!file.isFile) return QueuedAttachmentLookup.Missing("missing")
        return runCatching {
            DataInputStream(file.inputStream().buffered()).use { input ->
                if (input.readUTF() != MAGIC) return QueuedAttachmentLookup.Missing("corrupt")
                val owner = input.readUTF()
                if (owner != conversationId) return QueuedAttachmentLookup.Missing("wrong_conversation")
                val count = input.readInt()
                if (count !in 1..MAX_ATTACHMENTS) return QueuedAttachmentLookup.Missing("corrupt")
                val list = mutableListOf<OutgoingAttachment>()
                repeat(count) {
                    val name = input.readUTF()
                    val mime = input.readUTF()
                    val size = input.readInt()
                    if (size < 0 || size > maxTotalBytes) return QueuedAttachmentLookup.Missing("corrupt")
                    val bytes = ByteArray(size)
                    input.readFully(bytes)
                    list += OutgoingAttachment(name, mime, bytes)
                }
                QueuedAttachmentLookup.Found(list)
            }
        }.getOrElse { QueuedAttachmentLookup.Missing("corrupt") }
    }

    fun remove(id: String) {
        fileFor(id).delete()
    }

    fun clear() {
        dir.listFiles { file -> file.name.endsWith(SUFFIX) }?.forEach { it.delete() }
    }

    private fun fileFor(id: String): File =
        File(dir, MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) } + SUFFIX)

    private companion object {
        const val MAGIC = "MQA1"
        const val SUFFIX = ".queued-attachment"
        const val MAX_ATTACHMENTS = 100
    }
}
