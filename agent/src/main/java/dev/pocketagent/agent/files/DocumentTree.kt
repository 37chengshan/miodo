/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the granted-folder tree walk and its write rules.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/cap/sandbox/GrantedFolderFiles.kt
 *             core/src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/FolderFiles.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * What is kept, because it is the part that is easy to get wrong: a path is walked one *name* at a time from the
 * granted tree's own root, never by string-building a document URI; an update needs the sha256 the read returned; a
 * write is read back and, when it does not match, the previous contents are restored or the new file is deleted, and
 * the model is told the truth either way.
 *
 * What changed:
 *   - the platform is behind [Documents], so this file is plain JVM and every rule below is unit-tested without a
 *     device;
 *   - every document the walk touches must be inside the tree's own root, asked of the provider ([Documents.isInside]).
 *     A provider that answers with a document from another tree is doing what a symbolic link does on a filesystem —
 *     pointing at something the caller did not name — and this is SAF's version of the escape rule. It is refused by
 *     name (`path_escaped`) instead of being followed;
 *   - a child whose name is not a plain name (`..`, a separator, a control character) is never offered and never
 *     descended into.
 */
package dev.pocketagent.agent.files

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * One document the provider described. Strings, so this file needs no Android type.
 *
 * [writable] is derived from [flags], not stored beside them: two fields describing the same fact is how a folder ends
 * up listed as read-only while its files can still be created. Which flag applies depends on what the document *is* —
 * a folder is written to by creating children inside it (`FLAG_DIR_SUPPORTS_CREATE`), a file by having its bytes
 * replaced (`FLAG_SUPPORTS_WRITE`).
 */
data class Doc(
    /** The document's own URI, as the provider named it. */
    val uri: String,
    /** The provider's id for it. Two answers about the same id describe the same document. */
    val id: String,
    val name: String,
    val mime: String,
    val flags: Int,
    val size: Long?,
) {
    val directory: Boolean get() = mime == Documents.MIME_DIR

    val writable: Boolean
        get() = flags and (if (directory) Documents.FLAG_DIR_SUPPORTS_CREATE else Documents.FLAG_SUPPORTS_WRITE) != 0

    val createsChildren: Boolean get() = flags and Documents.FLAG_DIR_SUPPORTS_CREATE != 0
}

/**
 * What a folder provider can do, as this app needs it.
 *
 * Deliberately small: each call is one `DocumentsContract` call in the app's adapter. A provider that cannot answer
 * one of them makes that operation fail; it never silently substitutes another one.
 */
interface Documents {
    /** The tree's root document. */
    fun root(tree: String): Doc?

    /** The documents directly under [parentId] of [tree], at most [limit] of them. */
    fun children(tree: String, parentId: String, limit: Int): List<Doc>

    /** The document [id] of [tree], or null when the provider has no such document. */
    fun document(tree: String, id: String): Doc?

    /**
     * Whether [doc] is inside [tree]'s root.
     *
     * This is the platform's own child rule (`DocumentsContract.isChildDocument`), and it is what makes "the folder
     * the owner granted" a boundary rather than a starting point: a provider may answer any id it likes, and an id
     * from outside the tree is a document the owner never granted.
     */
    fun isInside(tree: String, doc: Doc): Boolean

    fun openInput(doc: Doc): InputStream?

    /** An output stream that replaces the document's contents. */
    fun openOutput(doc: Doc): OutputStream?

    /** A new document called [name] under [parentId]; null when the provider would not create it. */
    fun create(tree: String, parentId: String, name: String, mime: String): Doc?

    fun delete(doc: Doc): Boolean

    companion object {
        /** The mime type every provider uses for a directory (`DocumentsContract.Document.MIME_TYPE_DIR`). */
        const val MIME_DIR = "vnd.android.document/directory"

        /** `FLAG_SUPPORTS_WRITE` / `FLAG_DIR_SUPPORTS_CREATE` / `FLAG_SUPPORTS_DELETE`, as the platform numbers them. */
        const val FLAG_SUPPORTS_WRITE = 0x00000002
        const val FLAG_SUPPORTS_DELETE = 0x00000004
        const val FLAG_DIR_SUPPORTS_CREATE = 0x00000008
    }
}

/** One grant, as the tree walk needs it: which provider tree to open, and whether the owner gave write access. */
data class FolderTree(val uri: String, val writable: Boolean)

/** Where a `/folders/<key>` path finds its tree. Implemented by the grant store. */
interface FolderTrees {
    /** The tree for `/folders/<key>`, or null when no grant has that key any more. */
    fun tree(path: String): FolderTree?
}

/**
 * The sandbox's file backend over an Android document tree.
 *
 * Every public call takes a `/folders/<key>/<segments…>` path and walks it from the tree's own root. A segment is
 * looked up as a *child name*, so `..` has nowhere to go: it is refused before the walk by [SandboxPaths.parts], and
 * no document is named `..` even if a provider offered one.
 */
class TreeFolderFiles(
    private val trees: FolderTrees,
    private val docs: Documents,
) : FolderFiles {

    override fun list(path: String?): FolderPage {
        if (path == null) throw FolderError("invalid_folder_path", "Pass a folder path from list_folder_files.")
        val (tree, target) = open(SandboxPaths.parts(path))
        if (!target.directory) throw FolderError("not_a_directory", "The selected path is not a folder.")
        val rows = docs.children(tree.uri, target.id, FolderFiles.LIST_LIMIT + 1)
        // A child the provider named with something that is not a plain name cannot be selected by path, so offering
        // it would advertise a file the model can never open. It is left out, and the truncation flag still reports
        // that there was more.
        val usable = rows.filter { SandboxPaths.plainName(it.name) }
        return FolderPage(
            entries = usable.take(FolderFiles.LIST_LIMIT).map {
                FolderEntry(
                    path = "$path/${it.name}",
                    name = it.name,
                    directory = it.directory,
                    writable = tree.writable && it.writable,
                    size = it.size,
                )
            },
            truncated = rows.size > FolderFiles.LIST_LIMIT,
        )
    }

    override fun read(path: String): ByteArray {
        val (_, doc) = open(SandboxPaths.parts(path))
        if (doc.directory) throw FolderError("not_a_file", "List this folder instead of reading it as a file.")
        return readText(doc)
    }

    override fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray {
        val parts = SandboxPaths.parts(path)
        val (tree, parent) = open(parts.dropLast(1))
        if (!parent.directory) throw FolderError("not_a_directory", "The parent must be an existing folder.")
        val name = parts.last()
        val existing = find(tree.uri, parent.id, name)
        val old = existing?.let {
            if (it.directory) throw FolderError("not_a_file", "That name is a folder; choose another name.")
            if (!it.writable) throw FolderError("folder_access_denied", "This file cannot be changed.")
            readText(it)
        }
        // The revision rule: a file that exists can only be replaced by a caller that read it. Nothing else can be
        // sure it is not overwriting work the owner did on their phone between the read and the write.
        if (old != null && (expectedHash == null || FolderFiles.hash(old) != expectedHash)) {
            throw FolderError(
                "file_changed",
                "Read the current file and pass its sha256 before updating it. Nothing was written.",
            )
        }
        if (old == null && expectedHash != null) {
            throw FolderError("file_changed", "The file you read is gone. Nothing was written.")
        }
        val bytes = if (append && old != null) old + content else content
        if (bytes.size > FolderFiles.MAX_BYTES) {
            throw FolderError("file_too_large", "Granted-folder text files are limited to 1 MiB.")
        }
        if (existing == null && !parent.createsChildren) {
            throw FolderError("folder_access_denied", "This folder cannot create files.")
        }
        val target = existing ?: docs.create(tree.uri, parent.id, name, mimeFor(name))
            ?: throw FolderError("folder_write_failed", "The file could not be created.")
        checkInside(tree.uri, target)
        if (target.name != name) {
            throw FolderError("folder_name_changed", "The provider changed the requested file name.")
        }
        try {
            writeBytes(target, bytes)
            if (!readText(target).contentEquals(bytes)) throw java.io.IOException("Read-back mismatch")
        } catch (error: Exception) {
            // SAF has no cross-provider atomic replace. Best effort, and never a report of success that did not
            // happen: the model is told whether the old contents are still there.
            val restored = runCatching {
                if (old == null) {
                    docs.delete(target)
                } else {
                    writeBytes(target, old)
                    readText(target).contentEquals(old)
                }
            }.getOrDefault(false)
            throw FolderError(
                "folder_write_failed",
                if (restored) "Saving failed; the previous contents were preserved."
                else "Saving failed and the file may have changed. Read it before trying again.",
            )
        }
        return bytes
    }

    /** The tree and the document [segments] name, refusing a walk that leaves the tree. */
    private fun open(segments: List<String>): Pair<FolderTree, Doc> {
        if (segments.isEmpty()) {
            throw FolderError("invalid_folder_path", "Pass a file or folder path inside a granted folder.")
        }
        val tree = trees.tree("${SandboxPaths.ROOT}/${segments.first()}")
            ?: throw FolderError(
                "folder_access_denied",
                "That folder is not authorized. Ask the owner to add it in Settings.",
            )
        var doc = docs.root(tree.uri) ?: throw FolderError("folder_unavailable", "That folder is no longer available.")
        checkInside(tree.uri, doc)
        for (segment in segments.drop(1)) {
            if (!doc.directory) throw FolderError("not_a_directory", "A path segment is not a folder.")
            doc = find(tree.uri, doc.id, segment)
                ?: throw FolderError("file_not_found", "The file or folder does not exist.")
        }
        return tree to doc
    }

    /**
     * The child of [parentId] named [name].
     *
     * Read from the children listing rather than from a document id built out of the name: an id the caller assembles
     * is a path, and a path is what this whole file exists to avoid. Two documents with the same name are refused
     * rather than picked between — the model cannot know which one it meant, and guessing writes the wrong file.
     */
    private fun find(tree: String, parentId: String, name: String): Doc? {
        val rows = docs.children(tree, parentId, LOOKUP_LIMIT + 1)
        if (rows.size > LOOKUP_LIMIT) {
            throw FolderError("folder_too_large", "This folder has too many entries; choose a smaller subfolder.")
        }
        val matches = rows.filter { it.name == name }
        if (matches.size > 1) {
            throw FolderError("ambiguous_file", "Several files have this name; rename them in the file manager first.")
        }
        val found = matches.singleOrNull() ?: return null
        // The provider is asked again about the id it just named: an answer that disagrees about *which* document it
        // describes is a redirect, and following it would write to a file nobody named.
        val checked = docs.document(tree, found.id) ?: return null
        if (checked.id != found.id) {
            throw FolderError("document_redirect", "The folder provider answered with a different document.")
        }
        checkInside(tree, checked)
        return checked
    }

    /** Every document the walk returns must be inside the tree the owner granted. */
    private fun checkInside(tree: String, doc: Doc) {
        if (!docs.isInside(tree, doc)) {
            throw FolderError("path_escaped", "That path leads outside the folder the owner granted.")
        }
    }

    private fun readText(doc: Doc): ByteArray {
        if (doc.directory) throw FolderError("not_a_file", "List this folder instead of reading it as a file.")
        if ((doc.size ?: 0) > FolderFiles.MAX_BYTES) {
            throw FolderError("file_too_large", "Granted-folder text files are limited to 1 MiB.")
        }
        val stream = docs.openInput(doc) ?: throw java.io.IOException("No input stream")
        val bytes = stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > FolderFiles.MAX_BYTES) {
                    throw FolderError("file_too_large", "Granted-folder text files are limited to 1 MiB.")
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
        checkUtf8(bytes)
        return bytes
    }

    private fun writeBytes(doc: Doc, bytes: ByteArray) {
        val stream = docs.openOutput(doc) ?: throw java.io.IOException("No output stream")
        stream.use {
            it.write(bytes)
            it.flush()
        }
    }

    private fun checkUtf8(bytes: ByteArray) {
        if (bytes.any { it == 0.toByte() }) {
            throw FolderError("not_text", "Only UTF-8 text files are supported in granted folders.")
        }
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw FolderError("not_text", "Only UTF-8 text files are supported in granted folders.")
        }
    }

    private fun mimeFor(name: String): String =
        if (name.endsWith(".md", ignoreCase = true)) "text/markdown" else "text/plain"

    private companion object {
        /** How many entries one name lookup may walk. Mika's measured ceiling, unchanged. */
        const val LOOKUP_LIMIT = 2000
    }
}
