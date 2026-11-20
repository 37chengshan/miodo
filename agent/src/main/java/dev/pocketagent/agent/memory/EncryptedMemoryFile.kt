/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the encrypted, atomically-written memory file.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/memory/EncryptedMemoryFile.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * The rules kept, all of them about what happens when something goes wrong:
 *   - **write to a temporary file, fsync, then rename**: a crash mid-write leaves the previous file, never a half
 *     one;
 *   - **a file that cannot be decrypted is moved aside, not overwritten**: the next write would otherwise erase the
 *     only copy of what the owner had;
 *   - **a keystore that is temporarily unavailable is not a broken file** — it throws, and the next read retries.
 *     Moving the file aside because a phone was locked would destroy the memories silently.
 *
 * Differences from Mika's version, each deliberate:
 *   - the JSON is this repository's own encoder rather than kotlinx.serialization (which `:agent` does not have);
 *   - the timing of the move-aside name uses the injected clock, so a test controls it;
 *   - there is no `wipe()` that also deletes the key alias: W4a's clear all empties the list and keeps the key,
 *     because rotating the key would also invalidate the backup of a file that is already empty.
 */
package dev.pocketagent.agent.memory

import dev.pocketagent.memory.MemoryItem
import dev.pocketagent.memory.MemoryKind
import dev.pocketagent.memory.MemoryPersistence
import dev.pocketagent.memory.MemorySource
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.SecretCrypto
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The whole memory list, encrypted into one file (`files/memory/memory.bin`).
 *
 * One file rather than one per item: the list is small, it is always read whole (to build a block or to show the
 * page), and one atomic rename is a simpler durability story than many.
 */
class EncryptedMemoryFile(
    directory: File,
    private val crypto: SecretCrypto,
    private val clock: () -> Long = System::currentTimeMillis,
) : MemoryPersistence {

    private val dir = File(directory, "memory")
    private val file = File(dir, FILE)
    private val temp = File(dir, "$FILE.tmp")

    @Volatile
    private var movedAside: String? = null

    override val brokenAside: String?
        get() = movedAside

    @Synchronized
    override fun load(): List<MemoryItem> {
        if (!file.isFile) return emptyList()
        // A read failure is an IO problem (the disk, a permission), not a corrupt file: let it throw so the caller
        // retries later rather than moving the owner's memories aside.
        val bytes = file.readBytes()
        val plain = try {
            decrypt(bytes)
        } catch (t: KeystoreUnavailable) {
            // A keystore that cannot answer right now (locked, busy, a provider restart) proves nothing about the
            // file. Mika rejects this by exception type; here the crypto layer names it, so the check cannot drift.
            throw t
        } catch (t: Throwable) {
            moveAside()
            return emptyList()
        }
        return runCatching { decode(plain.toString(Charsets.UTF_8)) }.getOrElse {
            // Decrypted but unparseable: a truncated or hand-edited file. Move it aside as well.
            moveAside()
            emptyList()
        }
    }

    @Synchronized
    override fun save(items: List<MemoryItem>) {
        dir.mkdirs()
        val bytes = encrypt(encode(items).toByteArray(Charsets.UTF_8))
        // Durable before rename: a power cut must not leave a renamed-but-empty file.
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    // --- crypto with the file's own framing -----------------------------------------------------------

    /** `PA1` + 12-byte IV + ciphertext. The tag is the last 16 bytes of the ciphertext, as AES-GCM produces it. */
    private fun encrypt(plain: ByteArray): ByteArray {
        val blob: CipherBlob = crypto.encrypt(plain)
        require(blob.iv.size == IV_BYTES) { "unexpected IV length ${blob.iv.size}" }
        return MAGIC + blob.iv + blob.ciphertext
    }

    private fun decrypt(bytes: ByteArray): ByteArray {
        if (bytes.size < MAGIC.size + IV_BYTES) throw IllegalArgumentException("file too short")
        if (!bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw IllegalArgumentException("not a memory file")
        val iv = bytes.copyOfRange(MAGIC.size, MAGIC.size + IV_BYTES)
        val ciphertext = bytes.copyOfRange(MAGIC.size + IV_BYTES, bytes.size)
        return crypto.decrypt(iv, ciphertext)
    }

    private fun moveAside() {
        val stamp = java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.US).format(java.util.Date(clock()))
        var target = File(dir, "$FILE.broken-$stamp")
        var n = 1
        while (target.exists()) target = File(dir, "$FILE.broken-$stamp-${n++}")
        runCatching { Files.move(file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE) }
        movedAside = target.name
    }

    // --- the file's JSON --------------------------------------------------------------------------------

    private fun encode(items: List<MemoryItem>): String {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("kind", item.kind.name)
                    put("content", item.content)
                    put("keywords", JSONArray(item.keywords))
                    put("conversationId", item.source.conversationId)
                    put("quote", item.source.quote)
                    put("atMs", item.source.atMs)
                    item.appPackage?.let { put("appPackage", it) }
                    put("pinned", item.pinned)
                    put("createdAt", item.createdAt)
                    put("updatedAt", item.updatedAt)
                },
            )
        }
        return JSONObject().put("version", VERSION).put("items", array).toString()
    }

    /**
     * Reads the file, skipping a line it cannot understand rather than throwing the whole list away.
     *
     * A single malformed item is not a reason to lose the other ninety-nine: the file is written by this class, so a
     * bad line means a version skew or a hand-edit, and the rest is still the owner's.
     */
    private fun decode(text: String): List<MemoryItem> {
        val root = JSONObject(text)
        val array = root.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<MemoryItem>(array.length())
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index) ?: continue
            val item = runCatching { itemFrom(obj) }.getOrNull() ?: continue
            out += item
        }
        return out
    }

    private fun itemFrom(obj: JSONObject): MemoryItem {
        // An item with no id or no content is not an item: it cannot be deleted from the memory page by id, and an
        // empty line in the block wastes the budget. Skipping it keeps the rest of the file usable.
        val id = obj.getString("id")
        require(id.isNotBlank()) { "item without an id" }
        val content = obj.getString("content")
        require(content.isNotBlank()) { "item without content ($id)" }
        val kind = runCatching { MemoryKind.valueOf(obj.getString("kind")) }.getOrDefault(MemoryKind.Fact)
        val keywords = obj.optJSONArray("keywords")?.let { array ->
            (0 until array.length()).mapNotNull { array.optString(it).takeIf { s -> s.isNotEmpty() } }
        }.orEmpty()
        val atMs = obj.optLong("atMs", 0L)
        return MemoryItem(
            id = id,
            kind = kind,
            content = content,
            keywords = keywords,
            source = MemorySource(
                quote = obj.optString("quote", ""),
                conversationId = obj.optString("conversationId", "main"),
                atMs = atMs,
            ),
            appPackage = obj.optString("appPackage", "").ifEmpty { null },
            pinned = obj.optBoolean("pinned", false),
            createdAt = obj.optLong("createdAt", atMs),
            updatedAt = obj.optLong("updatedAt", atMs),
        )
    }

    private companion object {
        const val FILE = "memory.bin"
        const val VERSION = 1
        const val IV_BYTES = 12

        /** Three bytes that make is this our file at all answerable before touching the keystore. */
        val MAGIC = byteArrayOf('P'.code.toByte(), 'A'.code.toByte(), 'M'.code.toByte())
    }
}

/**
 * The keystore cannot answer *right now*, which is not the same as this file is broken.
 *
 * Thrown by the crypto adapter when the failure is a locked or busy keystore; [EncryptedMemoryFile] rethrows it so
 * the caller can retry instead of moving the owner's memories aside.
 */
class KeystoreUnavailable(message: String, cause: Throwable? = null) : Exception(message, cause)
