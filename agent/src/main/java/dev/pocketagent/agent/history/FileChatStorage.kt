package dev.pocketagent.agent.history

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The real history file: app-private, one JSON document. Writes go to a temp file that is synced and then
 * atomically moved over the old one, so a crash or a power cut mid-write leaves the previous history intact
 * instead of a half (or renamed-but-empty) file. A copy of what was just saved is kept as `.bak`, written the same
 * atomic way, and a main file that is missing or unreadable is read back from it — an empty chat list must never
 * replace the owner's history because one write went wrong (after PhoneGo 6b5b0e6, MIT). The copy is of the *new*
 * list, not the previous one (11-22, OCR): a previous-version backup brought deleted chats back on recovery.
 * No key is ever written here (the model key has its own encrypted store).
 */
class FileChatStorage(private val file: File) : ChatStorage {

    constructor(context: Context) : this(File(context.filesDir, "chats.json"))

    private val backup = File(file.parentFile, file.name + ".bak")

    override fun load(): List<StoredChat> = readGood(file) ?: readGood(backup).orEmpty()

    override fun save(chats: List<StoredChat>) {
        val bytes = ChatCodec.encode(chats).toByteArray(Charsets.UTF_8)
        runCatching {
            file.parentFile?.mkdirs()
            replace(file, bytes)
            // After the main file is in place, so a failed backup never holds back the save itself.
            runCatching { replace(backup, bytes) }
        }
    }

    /** Writes [bytes] to a synced temp file beside [target], then moves it over [target] in one step. */
    private fun replace(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /**
     * The chats in [f], or null when it is missing or unreadable. A file holding an empty list is a real answer
     * (the owner deleted everything), not a broken one.
     */
    private fun readGood(f: File): List<StoredChat>? {
        val text = runCatching { f.takeIf { it.isFile }?.readText() }.getOrNull() ?: return null
        val chats = ChatCodec.decode(text)
        return if (chats.isNotEmpty() || text == ChatCodec.encode(emptyList())) chats else null
    }
}

/** In-memory history for tests and previews; also the fallback when a file cannot be opened. */
class MemoryChatStorage(initial: List<StoredChat> = emptyList()) : ChatStorage {
    var stored: List<StoredChat> = initial

    override fun load(): List<StoredChat> = stored

    override fun save(chats: List<StoredChat>) {
        stored = chats.toList()
    }
}
