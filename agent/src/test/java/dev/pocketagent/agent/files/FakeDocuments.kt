package dev.pocketagent.agent.files

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * An in-memory document tree, shaped like a SAF provider.
 *
 * Every document carries the tree it belongs to in its own URI, exactly as `DocumentsContract` builds one, and
 * [isInside] answers from the provider's own ids — so it is a real boundary in these tests and not a stub that always
 * says yes: a document from another provider fails it, which is how "the provider points outside the grant" is
 * produced.
 */
class FakeDocuments : Documents {

    private data class Node(
        val id: String,
        val name: String,
        val mime: String,
        val flags: Int,
        val size: Long?,
        val rootOf: String? = null,
        /** The parent this node lives under, so a listing is one folder's children. */
        val parent: String? = null,
        val bytes: ByteArray = ByteArray(0),
    )

    private val nodes = mutableMapOf<String, MutableMap<String, Node>>()  // tree -> id -> node
    private var nextId = 0

    /** Requests the tests made, so "the provider was not touched" is observable. */
    var queries = 0
    var creates = 0
    var opens = 0

    /** Add a tree rooted at [tree]. */
    fun tree(tree: String, rootName: String = "Documents"): String {
        val id = "root-${nextId++}"
        nodes[tree] = mutableMapOf(id to Node(id, rootName, Documents.MIME_DIR, Documents.FLAG_DIR_SUPPORTS_CREATE, null, rootOf = id))
        return id
    }

    fun directory(tree: String, parentId: String, name: String): String {
        val id = "doc-${nextId++}"
        nodes.getValue(tree)[id] =
            Node(id, name, Documents.MIME_DIR, Documents.FLAG_DIR_SUPPORTS_CREATE, null, parent = parentId)
        return id
    }

    fun file(tree: String, parentId: String, name: String, text: String, writable: Boolean = true): String {
        val id = "doc-${nextId++}"
        nodes.getValue(tree)[id] = Node(
            id, name, "text/plain",
            if (writable) Documents.FLAG_SUPPORTS_WRITE else 0,
            text.toByteArray().size.toLong(),
            parent = parentId,
            bytes = text.toByteArray(),
        )
        return id
    }

    /** A document the provider holds nowhere in [tree] — the shape of a redirect to another provider's document. */
    fun foreignDoc(name: String, text: String): Doc =
        Doc("content://other.provider/document/foreign", "foreign", name, "text/plain",
            Documents.FLAG_SUPPORTS_WRITE, text.length.toLong())

    fun contents(tree: String, id: String): String = nodes.getValue(tree).getValue(id).bytes.toString(Charsets.UTF_8)

    fun names(tree: String, parentId: String): List<String> =
        nodes.getValue(tree).values.filter { it.parent == parentId }.map { it.name }

    override fun root(tree: String): Doc? =
        nodes[tree]?.values?.firstOrNull { it.rootOf != null }?.let { doc(tree, it) }

    override fun children(tree: String, parentId: String, limit: Int): List<Doc> {
        queries++
        val all = nodes[tree] ?: return emptyList()
        return all.values.filter { it.parent == parentId }.take(limit).map { doc(tree, it) }
    }

    override fun document(tree: String, id: String): Doc? {
        queries++
        return nodes[tree]?.get(id)?.let { doc(tree, it) }
    }

    override fun isInside(tree: String, doc: Doc): Boolean {
        val rootId = nodes[tree]?.values?.firstOrNull { it.rootOf != null }?.id ?: return false
        return doc.id == rootId || nodes[tree]?.containsKey(doc.id) == true
    }

    override fun openInput(doc: Doc): InputStream {
        opens++
        val node = nodes.values.firstNotNullOfOrNull { it[doc.id] } ?: throw java.io.FileNotFoundException(doc.id)
        return ByteArrayInputStream(node.bytes)
    }

    override fun openOutput(doc: Doc): OutputStream {
        opens++
        val (tree, node) = nodes.entries.firstNotNullOfOrNull { (tree, map) -> map[doc.id]?.let { tree to it } }
            ?: throw java.io.FileNotFoundException(doc.id)
        return object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                nodes.getValue(tree)[node.id] = node.copy(bytes = toByteArray(), size = size().toLong())
            }
        }
    }

    override fun create(tree: String, parentId: String, name: String, mime: String): Doc? {
        creates++
        val id = "doc-${nextId++}"
        val node = Node(id, name, mime, Documents.FLAG_SUPPORTS_WRITE, 0L, parent = parentId)
        nodes.getValue(tree)[id] = node
        return doc(tree, node)
    }

    override fun delete(doc: Doc): Boolean {
        val entry = nodes.entries.firstOrNull { it.value.containsKey(doc.id) } ?: return false
        entry.value.remove(doc.id)
        return true
    }

    private fun doc(tree: String, node: Node) = Doc(
        uri = "content://provider/tree/$tree/document/${node.id}",
        id = node.id,
        name = node.name,
        mime = node.mime,
        flags = node.flags,
        size = node.size,
    )
}
