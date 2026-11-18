package dev.pocketagent.agent.history

import android.content.Context
import java.io.File

/**
 * The real history file: app-private, one JSON document. Writes go to a temp file that is renamed
 * over the old one, so a crash mid-write leaves the previous history intact instead of a half file.
 * No key is ever written here (the model key has its own encrypted store).
 */
class FileChatStorage(private val file: File) : ChatStorage {

    constructor(context: Context) : this(File(context.filesDir, "chats.json"))

    override fun load(): List<StoredChat> = ChatCodec.decode(runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull())

    override fun save(chats: List<StoredChat>) {
        val text = ChatCodec.encode(chats)
        val temp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            file.parentFile?.mkdirs()
            temp.writeText(text)
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        }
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
