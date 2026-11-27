/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the granted-folder file rules.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/FolderFiles.kt
 *             core/src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxTools.kt (the tool rules)
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * This file is the part of Mika's sandbox that this app keeps: the place where "a path the model wrote" becomes
 * "bytes were touched" only when the path is inside a folder the owner granted, the operation is a read or an
 * approved write, and the text is not a secret being sent out. Mika's Linux sandbox (a workspace per run, python and
 * shell, `share_file` into Downloads) has no counterpart here and is not ported.
 *
 * Changes from upstream, all in the direction of refusing more:
 *   - the approval seam is this app's (the owner's card), not Mika's Ask/Autonomous policy switch;
 *   - an export whose text carries a credential is refused outright rather than written and reported;
 *   - the counters below are part of the contract: an operation that never reached the provider is observable as
 *     zero, which is what the tests assert.
 */
package dev.pocketagent.agent.files

import dev.pocketagent.diagnostics.Redactor

/** What a write is asking for, in the words the owner's card can show. */
enum class FileWriteMode { Create, Replace, Append }

/**
 * One write waiting for the owner's word.
 *
 * [preview] is the beginning of the text at most [PREVIEW_CHARS] long, and [chars] is how much there really is: a
 * card that showed a truncated body as if it were the whole file would be a card approving something else.
 */
data class FileWriteRequest(
    val path: String,
    val mode: FileWriteMode,
    val preview: String,
    val chars: Int,
) {
    companion object {
        const val PREVIEW_CHARS = 280

        fun of(path: String, mode: FileWriteMode, bytes: ByteArray): FileWriteRequest {
            val text = String(bytes, Charsets.UTF_8)
            return FileWriteRequest(
                path = path,
                mode = mode,
                preview = if (text.length <= PREVIEW_CHARS) text else text.take(PREVIEW_CHARS),
                chars = text.length,
            )
        }
    }
}

/**
 * Whether the owner allowed one write.
 *
 * Suspending because it is the owner's card: the run waits inside it, and Stop cancels it. Null (a host with no
 * card, a test) is a sandbox that can never write — never one that writes freely.
 */
fun interface FileWriteApproval {
    suspend fun allow(request: FileWriteRequest): Boolean

    companion object {
        /** No approval seam means no way to write: the safe default, and what a unit test gets. */
        val REFUSE = FileWriteApproval { false }
    }
}

/** What an operation came to, in the two shapes the tools answer with. */
sealed interface FileOutcome {
    data class Listed(val page: FolderPage) : FileOutcome
    data class Read(val bytes: ByteArray, val sha256: String) : FileOutcome
    data class Written(val bytes: ByteArray, val path: String) : FileOutcome

    /** Refused before the provider was touched: nothing was read, created, replaced or appended. */
    data class Refused(val code: String, val message: String) : FileOutcome
}

/**
 * The file sandbox: the only thing the model's file tools talk to.
 *
 * Three rules, each checked here rather than in a backend, so no provider can be added that skips one:
 *  1. a path must be `/folders/<grant>/…` with plain segments — `/folders/../…`, an absolute host path and another
 *     app's directory all fail before any provider is asked;
 *  2. the grant must be live *now*; a revoked grant fails on the next call, in this process, immediately;
 *  3. every write (and every export) needs the owner's approval, and a refused one touches nothing.
 *
 * [reads] and [writes] count the operations that really reached the provider. A refusal leaves them unchanged, which
 * is what "zero" means in the tests and in a report.
 */
class FileSandbox(
    private val grants: FolderGrants,
    private val files: FolderFiles,
) {
    /** The folders the owner has granted, as the sandbox currently sees them. */
    fun grants(): List<FolderGrant> = grants.grants()

    /**
     * Operations that really happened: the provider answered, and for a write the file was changed.
     *
     * A refusal — this sandbox's or the backend's — leaves the count where it was, so "reads were 0" and "writes were
     * 0" are claims about the phone rather than about the model's intent.
     */
    var reads: Int = 0
        private set
    var writes: Int = 0
        private set

    fun list(path: String?): FileOutcome = guarded("list") {
        if (path == null || path == SandboxPaths.ROOT) {
            // The grants themselves, read from the authority rather than a provider: a folder that was revoked is
            // simply not in this list any more.
            return@guarded FileOutcome.Listed(
                FolderPage(
                    grants.grants().map {
                        FolderEntry(
                            path = it.path,
                            name = it.name,
                            directory = true,
                            writable = it.writable && it.available,
                        )
                    },
                ),
            )
        }
        liveGrant(path)
        val page = files.list(path)
        reads++
        FileOutcome.Listed(page)
    }

    fun read(path: String): FileOutcome = guarded("read") {
        liveGrant(path)
        val bytes = files.read(path)
        reads++
        FileOutcome.Read(bytes, FolderFiles.hash(bytes))
    }

    /**
     * Write or append text, after the owner allows it.
     *
     * Null [expectedHash] creates only; an existing file needs the revision [read] returned, which is what stops a
     * write from replacing something the model never saw.
     */
    suspend fun write(
        path: String,
        content: ByteArray,
        expectedHash: String?,
        append: Boolean,
        approval: FileWriteApproval,
    ): FileOutcome = guardedSuspend("write") {
        liveGrant(path)
        checkText(content, "file_too_large", "Granted-folder text files are limited to 1 MiB.")
        val mode = when {
            append -> FileWriteMode.Append
            expectedHash == null -> FileWriteMode.Create
            else -> FileWriteMode.Replace
        }
        if (!approval.allow(FileWriteRequest.of(path, mode, content))) {
            return@guardedSuspend FileOutcome.Refused(
                "write_not_approved",
                "The owner did not allow this write. Nothing was written.",
            )
        }
        // Re-resolved after the wait: the approval can take a minute, and a grant revoked while the card was up must
        // not be spent by an approval given before it.
        liveGrant(path)
        val written = files.write(path, content, expectedHash, append)
        writes++
        FileOutcome.Written(written, path)
    }

    /**
     * Save generated text under [folderPath], for the owner to keep.
     *
     * The difference from [write] is what it is for: this creates a new file and refuses to replace one, and the text
     * is checked for credentials first — a file that leaves the app into the owner's own document tree is the one
     * place where "the model put a key in a note" becomes a file someone else may open.
     */
    suspend fun export(
        folderPath: String,
        content: ByteArray,
        approval: FileWriteApproval,
    ): FileOutcome = guardedSuspend("export") {
        liveGrant(folderPath)
        val text = String(content, Charsets.UTF_8)
        checkText(content, "file_too_large", "Granted-folder text files are limited to 1 MiB.")
        if (Redactor.containsSensitive(text) || dev.pocketagent.memory.SensitiveGate.inspect(text) != null) {
            return@guardedSuspend FileOutcome.Refused(
                "export_contains_secret",
                "This text carries what looks like a key, a password or a code. It was not saved; " +
                    "remove that part and try again.",
            )
        }
        if (!approval.allow(FileWriteRequest.of(folderPath, FileWriteMode.Create, content))) {
            return@guardedSuspend FileOutcome.Refused(
                "export_not_approved",
                "The owner did not allow this export. Nothing was written.",
            )
        }
        liveGrant(folderPath)
        val written = files.write(folderPath, content, expectedHash = null, append = false)
        writes++
        FileOutcome.Written(written, folderPath)
    }

    /**
     * The grant whose folder [path] names, checked live.
     *
     * Two refusals, deliberately separate: a path that is not in the identifier space at all (host paths, `..`, other
     * apps' directories) is a malformed call, while a path in the space whose grant is gone is "not authorized".
     */
    private fun liveGrant(path: String): FolderGrant {
        val parts = SandboxPaths.parts(path)
        val grant = grants.grants().firstOrNull { it.path == "${SandboxPaths.ROOT}/${parts.first()}" }
            ?: throw FolderError(
                "folder_access_denied",
                "That folder is not authorized. Ask the owner to add it in Settings, or use list_folder_files.",
            )
        if (!grant.available) {
            throw FolderError("folder_unavailable", "That folder is no longer on this phone.")
        }
        return grant
    }

    /** Text only, and bounded: the same two rules for a write and for an export. */
    private fun checkText(bytes: ByteArray, tooLarge: String, tooLargeMessage: String) {
        if (bytes.size > FolderFiles.MAX_BYTES) throw FolderError(tooLarge, tooLargeMessage)
        if (bytes.any { it == 0.toByte() }) {
            throw FolderError("not_text", "Only UTF-8 text files are supported in granted folders.")
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes))
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw FolderError("not_text", "Only UTF-8 text files are supported in granted folders.")
        }
    }

    /**
     * A backend failure becomes a code the model can act on.
     *
     * [FolderError] passes through unchanged (the code is already the answer); a gone grant, a provider that throws
     * and a closed stream are the three shapes left, and they are different next steps: re-authorize, try another
     * folder, or report it.
     */
    private fun guarded(operation: String, block: () -> FileOutcome): FileOutcome = try {
        block()
    } catch (error: FolderError) {
        Refusals.of(error)
    } catch (error: SecurityException) {
        FileOutcome.Refused("folder_access_denied", "The folder permission was removed; ask the owner to add it again.")
    } catch (error: java.io.IOException) {
        FileOutcome.Refused("folder_io", "The folder could not be $operation-d. Check that it is still on this phone.")
    }

    private suspend fun guardedSuspend(
        operation: String,
        block: suspend () -> FileOutcome,
    ): FileOutcome = try {
        block()
    } catch (error: FolderError) {
        Refusals.of(error)
    } catch (error: SecurityException) {
        FileOutcome.Refused("folder_access_denied", "The folder permission was removed; ask the owner to add it again.")
    } catch (error: java.io.IOException) {
        FileOutcome.Refused("folder_io", "The folder could not be $operation-ed. Check that it is still on this phone.")
    }

    private object Refusals {
        fun of(error: FolderError) = FileOutcome.Refused(error.code, error.message.orEmpty())
    }
}
