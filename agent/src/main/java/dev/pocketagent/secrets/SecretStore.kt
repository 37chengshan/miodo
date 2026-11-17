package dev.pocketagent.secrets

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.KeyStoreException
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

    fun remove(id: String) {
        synchronized(LOCK) { store.remove(key(id)) }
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
     * Positively identified permanent failures only. A `KeyStoreException` anywhere in the chain
     * means the keystore itself failed (aborted/expired operation), so the ciphertext is kept.
     */
    private fun corrupt(error: Throwable): Boolean {
        if (error === MalformedEntry) return true
        var cause: Throwable? = error
        var depth = 0
        var permanent = false
        while (cause != null && depth++ < 8) {
            when (cause) {
                is KeyStoreException -> return false
                is AEADBadTagException,        // wrong key / tampered bytes: the record is dead
                is KeyPermanentlyInvalidatedException,
                is UnrecoverableKeyException -> permanent = true
                else -> Unit
            }
            cause = cause.cause
        }
        return permanent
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

        /** Reserved for speech recognition. */
        const val ASR = "asr"

        const val PREFS = "pocket_agent_secrets"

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
