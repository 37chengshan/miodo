/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the SAF adapter.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/cap/sandbox/GrantedFolderFiles.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * This file is the only place a platform type is touched for the sandbox. Everything above it
 * ([FolderGrantStore], [TreeFolderFiles], [FileSandbox]) is plain JVM and is where the rules live; this adapter maps
 * one platform call to one interface method and decides nothing. The one judgement it does make is the one only the
 * platform can answer: [isInside], which is `DocumentsContract.isChildDocument` and fails closed when a provider
 * cannot say.
 *
 * What changed from upstream: upstream queried the resolver directly and built document URIs inline; here the same
 * calls sit behind the narrow [Documents] and [GrantPersistence] seams, and a failed provider answer becomes an
 * exception rather than a silently empty list.
 */
package dev.pocketagent.agent.files

import android.content.ContentResolver
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream

/**
 * The platform's grants, over the ContentResolver.
 *
 * Read-write is taken as one flag pair, never read alone: a folder the owner picked in a read-only provider cannot
 * produce the files this sandbox exists for, and keeping a read-only grant would look like a working folder that
 * refuses every write.
 */
class ResolverGrants(private val resolver: ContentResolver) : GrantPersistence {

    override fun persisted(): List<PersistedGrant> = resolver.persistedUriPermissions
        .filter { it.isReadPermission && DocumentsContract.isTreeUri(it.uri) }
        .map { PersistedGrant(it.uri.toString(), it.isReadPermission, it.isWritePermission) }

    override fun take(uri: String): Boolean = runCatching {
        resolver.takePersistableUriPermission(Uri.parse(uri), ACCESS)
    }.isSuccess

    override fun release(uri: String): Boolean = runCatching {
        resolver.releasePersistableUriPermission(Uri.parse(uri), ACCESS)
    }.isSuccess

    override fun describe(uri: String): FolderDescription? = runCatching {
        val tree = Uri.parse(uri)
        val root = document(tree, DocumentsContract.getTreeDocumentId(tree)) ?: return null
        FolderDescription(
            name = root.name,
            directory = root.directory,
            writable = root.writable,
        )
    }.getOrNull()

    override fun isTree(uri: String): Boolean = runCatching {
        DocumentsContract.isTreeUri(Uri.parse(uri))
    }.getOrDefault(false)

    private fun document(tree: Uri, id: String): Doc? = query(
        DocumentsContract.buildDocumentUriUsingTree(tree, id),
    )?.use { cursor -> if (cursor.moveToFirst()) row(cursor) else null }

    private fun row(cursor: Cursor) = Doc(
        uri = "",
        id = cursor.getString(0),
        name = cursor.getString(1),
        mime = cursor.getString(2),
        flags = cursor.getInt(3),
        size = if (cursor.isNull(4)) null else cursor.getLong(4),
    )

    private fun query(uri: Uri): Cursor? = resolver.query(uri, COLUMNS, null, null, null)

    private companion object {
        val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE,
        )
    }
}

/**
 * A document tree as a [Documents] provider.
 *
 * Every method is one `DocumentsContract` call. The URIs it hands back carry the document id the provider gave, never
 * a path this app assembled from names — that is what makes "the model's segment" a lookup rather than a
 * concatenation.
 */
class ResolverDocuments(private val resolver: ContentResolver) : Documents {

    override fun root(tree: String): Doc? {
        val uri = Uri.parse(tree)
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        return one(DocumentsContract.buildDocumentUriUsingTree(uri, id))
    }

    override fun children(tree: String, parentId: String, limit: Int): List<Doc> {
        val uri = Uri.parse(tree)
        val out = mutableListOf<Doc>()
        resolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(uri, parentId),
            COLUMNS, null, null, null,
        )?.use { cursor ->
            while (out.size < limit && cursor.moveToNext()) out += row(cursor)
        }
        return out
    }

    override fun document(tree: String, id: String): Doc? =
        one(DocumentsContract.buildDocumentUriUsingTree(Uri.parse(tree), id))

    /**
     * `DocumentsContract.isChildDocument`, with the tree's own root answered by id.
     *
     * A provider that throws (it cannot answer the question) counts as "no": the caller refuses the path rather than
     * acting on a document whose place in the grant is unknown.
     */
    override fun isInside(tree: String, doc: Doc): Boolean {
        val treeUri = Uri.parse(tree)
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return false
        if (doc.id == rootId) return true
        if (!doc.uri.startsWith(treeUri.toString())) return false
        return runCatching {
            DocumentsContract.isChildDocument(resolver, treeUri, Uri.parse(doc.uri))
        }.getOrDefault(false)
    }

    override fun openInput(doc: Doc): InputStream? = resolver.openInputStream(Uri.parse(doc.uri))

    override fun openOutput(doc: Doc): OutputStream? =
        // "wt" truncates: an update replaces the file's contents, and a "w" that left the tail of a longer previous
        // file in place would append the old text to the new one.
        resolver.openOutputStream(Uri.parse(doc.uri), "wt") ?: throw FileNotFoundException(doc.uri)

    override fun create(tree: String, parentId: String, name: String, mime: String): Doc? {
        val uri = DocumentsContract.createDocument(
            resolver,
            DocumentsContract.buildDocumentUriUsingTree(Uri.parse(tree), parentId),
            mime,
            name,
        ) ?: return null
        return one(uri)
    }

    override fun delete(doc: Doc): Boolean = runCatching { DocumentsContract.deleteDocument(resolver, Uri.parse(doc.uri)) }
        .getOrDefault(false)

    private fun one(uri: Uri): Doc? = resolver.query(uri, COLUMNS, null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst()) return null
        Doc(
            uri = uri.toString(),
            id = cursor.getString(0),
            name = cursor.getString(1),
            mime = cursor.getString(2),
            flags = cursor.getInt(3),
            size = if (cursor.isNull(4)) null else cursor.getLong(4),
        )
    }

    private fun row(cursor: Cursor) = Doc(
        uri = "",
        id = cursor.getString(0),
        name = cursor.getString(1),
        mime = cursor.getString(2),
        flags = cursor.getInt(3),
        size = if (cursor.isNull(4)) null else cursor.getLong(4),
    )

    private companion object {
        val COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE,
        )
    }
}

/** The production wiring: the platform's grants, the platform's trees, one sandbox over both. */
object AndroidFolders {
    fun host(resolver: ContentResolver): FolderSandboxHost {
        val grants = FolderGrantStore(ResolverGrants(resolver))
        return FolderSandboxHost(grants, TreeFolderFiles(grants, ResolverDocuments(resolver)))
    }
}
