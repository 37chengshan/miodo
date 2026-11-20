/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the memory runtime the session and the page share.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/memory/MemoryRuntime.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * The rules kept: one instance per process, the page and the session read the same list, and every mutation
 * republishes so a page open while the owner talks updates itself.
 *
 * Changes: the crypto adapter names the keystore is busy case (see [MemoryCrypto]); grouping by app is a computed
 * view on the item rather than a stored tree (the page groups, the store does not); and there is no background
 * extraction to schedule — a store happens only when the owner asks (W4a).
 */
package dev.pocketagent.agent.memory

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import dev.pocketagent.memory.MemoryBlock
import dev.pocketagent.memory.MemoryContext
import dev.pocketagent.memory.MemoryEdit
import dev.pocketagent.memory.MemoryItem
import dev.pocketagent.memory.MemoryStore
import dev.pocketagent.memory.MemoryUndo
import dev.pocketagent.secrets.AndroidKeystoreCrypto
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.SecretCrypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStoreException
import java.security.ProviderException

/**
 * The crypto adapter that tells the keystore cannot answer now apart from this file is broken.
 *
 * The distinction is the whole reason memories survive a locked phone: [EncryptedMemoryFile] moves a file aside when
 * it cannot be decrypted, and doing that because the key was merely busy would destroy the only copy.
 */
class MemoryCrypto(
    private val delegate: SecretCrypto = AndroidKeystoreCrypto(),
) : SecretCrypto {

    override fun encrypt(plain: ByteArray): CipherBlob = try {
        delegate.encrypt(plain)
    } catch (e: GeneralSecurityException) {
        throw KeystoreUnavailable("keystore refused to encrypt: ${e.javaClass.simpleName}", e)
    } catch (e: ProviderException) {
        throw KeystoreUnavailable("keystore provider unavailable: ${e.javaClass.simpleName}", e)
    }

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = try {
        delegate.decrypt(iv, ciphertext)
    } catch (e: KeyPermanentlyInvalidatedException) {
        // A dead key is a corrupt file by definition: nothing can ever decrypt it again, so moving it aside is
        // right, and the owner starts over with a fresh key.
        throw e
    } catch (e: KeyStoreException) {
        throw KeystoreUnavailable("keystore unavailable: ${e.javaClass.simpleName}", e)
    } catch (e: ProviderException) {
        throw KeystoreUnavailable("keystore provider unavailable: ${e.javaClass.simpleName}", e)
    }
}

/**
 * What the session needs from the memory store.
 *
 * An interface rather than the concrete class so a test can answer a memory request without an AndroidKeyStore — the
 * behaviour under test is what the session says and where it writes, not the cipher.
 */
interface MemoryPort {
    val items: StateFlow<List<MemoryItem>>
    fun byApp(): Map<String?, List<MemoryItem>>
    fun remember(content: String, quote: String, appPackage: String? = null): MemoryEdit
    fun forget(text: String): MemoryEdit
    fun undo(undo: MemoryUndo): MemoryEdit
    fun remove(id: String): Boolean
    fun setPinned(id: String, pinned: Boolean): Boolean
    fun clearAll(): Int
    fun block(goal: String?, appPackage: String?): MemoryBlock
}

/**
 * The app's one memory store, as the session and the memory page both see it.
 *
 * [items] is the page's list (newest first, pinned first inside that); [byApp] is the same list grouped for display.
 * Both are republished on every mutation, so a page left open while the owner says 记住… updates itself.
 */
class MemoryRuntime(context: Context) : MemoryPort {

    private val app = context.applicationContext

    private val store = MemoryStore(
        persistence = EncryptedMemoryFile(File(app.filesDir, "memory"), MemoryCrypto()),
    )

    private val _items = MutableStateFlow<List<MemoryItem>>(emptyList())
    override val items: StateFlow<List<MemoryItem>> = _items.asStateFlow()

    /** True when the last read had to move a file aside; the page says so once and then the owner can clear it. */
    val brokenFile: StateFlow<String?> get() = _broken
    private val _broken = MutableStateFlow<String?>(null)

    /** Grouped for the memory page: the app's package (or null for about me) → its memories, newest first. */
    override fun byApp(): Map<String?, List<MemoryItem>> = _items.value.groupBy { it.appPackage }

    init {
        reload()
    }

    /** Reads the file. Called once at construction and after a wipe; a page does not need to call it. */
    fun reload() {
        val loaded = runCatching { store.load() }.getOrElse { emptyList() }
        _broken.value = store.brokenFile
        publish(loaded)
    }

    /**
     * Stores what the owner asked to remember.
     *
     * [appPackage] is the task's app when the sentence was said about one; the session resolves it before calling,
     * because only it knows the plan.
     */
    override fun remember(content: String, quote: String, appPackage: String?): MemoryEdit {
        val edit = store.remember(content = content, quote = quote, appPackage = appPackage)
        if (edit is MemoryEdit.Stored) publish(store.all())
        return edit
    }

    override fun forget(text: String): MemoryEdit {
        val edit = store.forget(text)
        if (edit is MemoryEdit.Forgotten) publish(store.all())
        return edit
    }

    override fun undo(undo: MemoryUndo): MemoryEdit {
        val edit = store.undo(undo)
        if (edit is MemoryEdit.Stored) publish(store.all())
        return edit
    }

    override fun remove(id: String): Boolean {
        val removed = store.remove(id)
        if (removed) publish(store.all())
        return removed
    }

    override fun setPinned(id: String, pinned: Boolean): Boolean {
        val changed = store.setPinned(id, pinned)
        if (changed) publish(store.all())
        return changed
    }

    /** Clear everything. Returns how many were removed, for the page's confirmation line. */
    override fun clearAll(): Int {
        val removed = store.clearAll()
        publish(store.all())
        return removed
    }

    /**
     * The block for one plan.
     *
     * Reads the current list rather than a cached copy: a memory stored a second ago must be usable by the next
     * plan, and this is the path that decides whether it will be.
     */
    override fun block(goal: String?, appPackage: String?): MemoryBlock = MemoryContext.build(_items.value, goal, appPackage)

    private fun publish(items: List<MemoryItem>) {
        _items.value = items
    }

    companion object {
        @Volatile
        private var instance: MemoryRuntime? = null

        /** One per process: two instances would mean two lists that disagree after one save. */
        fun of(context: Context): MemoryRuntime = instance ?: synchronized(this) {
            instance ?: MemoryRuntime(context.applicationContext).also { instance = it }
        }
    }
}
