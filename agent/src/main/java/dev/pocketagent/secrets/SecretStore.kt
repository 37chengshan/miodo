package dev.pocketagent.secrets

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.AEADBadTagException

/** Thrown when a secret cannot be stored (keystore unavailable, prefs write refused). Never carries the secret itself. */
class SecretStoreException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * What a stored secret currently is. "Unreadable" means the ciphertext is there but cannot be
 * decrypted *right now*; it is kept, because a keystore hiccup is not proof of corruption.
 * [Readable] never prints its value.
 */
sealed interface SecretState {
    data object Absent : SecretState
    data object Unreadable : SecretState

    class Readable internal constructor(val value: String) : SecretState {
        override fun toString(): String = "Readable(***)"
        override fun equals(other: Any?): Boolean = other is Readable && other.value == value
        override fun hashCode(): Int = value.hashCode()
    }
}

/**
 * The raw state of a stored entry, for a transaction that must be able to put it back byte for byte.
 * The plaintext is irrelevant here (it may not even be readable); [Unreadable] is a real state, not
 * an error: "there is an entry, do not replace it blindly".
 */
sealed interface SecretSnapshot {
    data object Absent : SecretSnapshot

    /** Stored, but cannot be decrypted right now: a replacement must be refused, not committed. */
    data object Unreadable : SecretSnapshot

    /** The exact stored text (`v1.<iv>.<ciphertext>`), restorable without touching the keystore. */
    class Stored internal constructor(internal val raw: String) : SecretSnapshot {
        override fun toString(): String = "Stored(***)"
    }
}

/**
 * API keys and other short secrets, encrypted at rest.
 *
 * Storage: one prefs entry per id (`secret.<id>`), value `v1.<base64 iv>.<base64 ciphertext>`.
 * Plaintext never touches disk, never appears in an exception message or `toString`, and is not
 * logged anywhere in this class.
 *
 * Durability and safety rules:
 * - [put] reports success only after the ciphertext is durably stored; a refused commit restores the
 *   previous ciphertext inside the same critical section (a failed write never deletes the old key).
 * - [get] deletes a stored value only when it is *provably* corrupt — a failed GCM tag, a malformed
 *   entry, or a key the platform permanently invalidated / lost — and only if the entry is still the
 *   one it read, so a concurrent save can never be deleted by a stale read.
 * - A generic `InvalidKeyException` or `IllegalBlockSizeException` (AndroidKeyStore also wraps
 *   transient backend failures in those, often with a `KeyStoreException` cause) keeps the
 *   ciphertext; [state] reports [SecretState.Unreadable] and the caller decides to retry or ask the
 *   user. Nothing is lost.
 */
class SecretStore(
    private val store: KeyValueStore,
    private val crypto: SecretCrypto,
) {

    fun put(id: String, secret: String) {
        require(id.isNotBlank()) { "secret id must not be blank" }
        if (secret.isBlank()) {
            remove(id)
            return
        }
        val blob = try {
            crypto.encrypt(secret.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            // Deliberately no value, length or prefix of the secret in the message.
            throw SecretStoreException("could not encrypt secret '$id'", e)
        }
        val encoded = encode(blob)
        synchronized(LOCK) {
            val previous = store.get(key(id))
            val stored = store.put(key(id), encoded)
            if (!stored) {
                // commit(false) can still have updated the in-memory map and dropped the old value;
                // put the previous ciphertext back so a rejected write never loses the saved key.
                if (previous != null) store.put(key(id), previous) else store.remove(key(id))
                throw SecretStoreException("could not store secret '$id'")
            }
        }
    }

    fun get(id: String): String? {
        val read = read(id)
        if (read.plain == null && read.failure != null && corrupt(read.failure)) {
            dropIfUnchanged(id, read.raw!!)
        }
        return read.plain
    }

    /** Read-only: never deletes anything, so a caller can tell "absent" from "cannot read now". */
    fun state(id: String): SecretState {
        val read = read(id)
        return when {
            read.raw == null -> SecretState.Absent
            read.plain != null -> SecretState.Readable(read.plain)
            else -> SecretState.Unreadable
        }
    }

    /** True only when a stored secret still decrypts; a corrupt entry is cleaned up here too. */
    fun has(id: String): Boolean = get(id) != null

    /**
     * Removes the entry. False when the device refused the write; a caller that is deleting the only copy must not
     * report success then (review P0-1b).
     */
    fun remove(id: String): Boolean = synchronized(LOCK) { store.remove(key(id)) }

    /**
     * The entry as it is stored right now. [SecretSnapshot.Unreadable] means "there is an entry this
     * process cannot read at the moment" — replacing it blindly would destroy a key that may come
     * back, so a transaction must refuse instead.
     */
    fun snapshot(id: String): SecretSnapshot = synchronized(LOCK) {
        val raw = store.get(key(id)) ?: return SecretSnapshot.Absent
        // A record that is dead for good (not our format, wrong key, key invalidated — e.g. the app was
        // restored onto a new phone) is not "unreadable this minute": refusing to replace it would make
        // saving a new key impossible. It is still snapshotted as bytes, so a rollback puts it back.
        val blob = decode(raw) ?: return SecretSnapshot.Stored(raw)
        try {
            crypto.decrypt(blob.iv, blob.ciphertext)
        } catch (e: Exception) {
            return if (corrupt(e)) SecretSnapshot.Stored(raw) else SecretSnapshot.Unreadable
        }
        SecretSnapshot.Stored(raw)
    }

    /**
     * Puts a snapshot back exactly as it was. Only a snapshot of this same store may be used.
     *
     * False when the device refused the write, so a rollback that did not land is not mistaken for one that did.
     * [SecretSnapshot.Unreadable] and a null snapshot have nothing to restore and answer true.
     */
    fun restore(id: String, snapshot: SecretSnapshot?): Boolean = synchronized(LOCK) {
        when (snapshot) {
            is SecretSnapshot.Stored -> store.put(key(id), snapshot.raw)
            SecretSnapshot.Absent -> store.remove(key(id))
            SecretSnapshot.Unreadable, null -> true
        }
    }

    private class Read(val raw: String?, val plain: String?, val failure: Throwable?)

    private fun read(id: String): Read {
        val raw = synchronized(LOCK) { store.get(key(id)) } ?: return Read(null, null, null)
        val blob = decode(raw) ?: return Read(raw, null, MalformedEntry)
        val plain = try {
            crypto.decrypt(blob.iv, blob.ciphertext)
        } catch (e: Exception) {
            return Read(raw, null, e)
        }
        return Read(raw, String(plain, Charsets.UTF_8), null)
    }

    /**
     * Only a value this read can prove unreadable is deleted, and only while it is still the stored
     * value: another thread may have saved a fresh key between the read and this delete.
     */
    private fun dropIfUnchanged(id: String, raw: String) {
        synchronized(LOCK) {
            if (store.get(key(id)) == raw) store.remove(key(id))
        }
    }

    /**
     * Positively identified permanent failures only.
     *
     * Two distinct classes share the name `KeyStoreException`: `java.security.KeyStoreException` (the
     * JCA one) and `android.security.KeyStoreException` (the keystore backend's own). Either one in
     * the chain — including a `KeyStoreException` wrapped by `UnrecoverableKeyException` — means the
     * backend failed right now (aborted/expired operation), not that the record is dead, so the
     * ciphertext is kept. Both are matched by name because the Android one only exists on device.
     */
    private fun corrupt(error: Throwable): Boolean {
        if (error === MalformedEntry) return true
        var cause: Throwable? = error
        var depth = 0
        var permanent = false
        while (cause != null && depth++ < 8) {
            if (isKeystoreBackendFailure(cause) || isKeystoreBackendFailureName(cause.javaClass.name)) return false
            when (cause) {
                is AEADBadTagException,        // wrong key / tampered bytes: the record is dead
                is KeyPermanentlyInvalidatedException,
                is UnrecoverableKeyException -> permanent = true
                else -> Unit
            }
            cause = cause.cause
        }
        return permanent
    }

    private fun isKeystoreBackendFailure(error: Throwable): Boolean {
        var type: Class<*>? = error.javaClass
        var depth = 0
        while (type != null && depth++ < 8) {
            if (isKeystoreBackendFailureName(type.name)) return true
            type = type.superclass
        }
        return false
    }

    private fun key(id: String) = PREFIX + id

    private fun encode(blob: CipherBlob): String =
        "$VERSION.${ENCODER.encodeToString(blob.iv)}.${ENCODER.encodeToString(blob.ciphertext)}"

    private fun decode(raw: String): CipherBlob? {
        val parts = raw.split('.')
        if (parts.size != 3 || parts[0] != VERSION) return null
        return try {
            val iv = DECODER.decode(parts[1])
            val ciphertext = DECODER.decode(parts[2])
            if (iv.isEmpty() || ciphertext.isEmpty()) null else CipherBlob(iv, ciphertext)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    companion object {
        /** The chat/planner model key. */
        const val LLM = "llm"

        /** Reserved for speech recognition (and DeepSeek search fallback when [SEARCH] is unset). */
        const val ASR = "asr"

        /** Dedicated DeepSeek web search API key (falls back to [ASR] when unset). */
        const val SEARCH = "search"

        const val PREFS = "pocket_agent_secrets"

        /**
         * The two classes that share the name `KeyStoreException`: the JCA one and the Android
         * backend's own (`android.security.KeyStoreException`, API 33+). Matched by name because the
         * Android class is not loadable off-device.
         */
        internal fun isKeystoreBackendFailureName(name: String): Boolean =
            name == "java.security.KeyStoreException" || name == "android.security.KeyStoreException"

        /** Not a JVM/platform type: marks "the stored text is not our format". */
        private val MalformedEntry = IllegalArgumentException("malformed secret entry")

        /**
         * One lock for every store instance on the same prefs file: read-check-delete and
         * write-restore are atomic across instances.
         */
        private val LOCK = Any()

        private const val PREFIX = "secret."
        private const val VERSION = "v1"
        private val ENCODER: Base64.Encoder = Base64.getEncoder()
        private val DECODER: Base64.Decoder = Base64.getDecoder()
    }
}
