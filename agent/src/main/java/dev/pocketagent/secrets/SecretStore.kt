package dev.pocketagent.secrets

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.InvalidKeyException
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.IllegalBlockSizeException

/** Thrown when a secret cannot be stored (keystore unavailable, prefs write refused). Never carries the secret itself. */
class SecretStoreException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * API keys and other short secrets, encrypted at rest.
 *
 * Storage: one prefs entry per id (`secret.<id>`), value `v1.<base64 iv>.<base64 ciphertext>`.
 * Plaintext never touches disk, never appears in an exception message or `toString`, and is not
 * logged anywhere in this class.
 *
 * [put] reports success only after the ciphertext is durably stored ([KeyValueStore.put] returns
 * true); [get] deletes a stored value only when it is *provably* unreadable (bad tag, malformed
 * entry, invalidated/unrecoverable key) and only if the entry is still the one it just read, so a
 * concurrent save can never be deleted by a stale read. A keystore that merely hiccups keeps its
 * ciphertext and reports null.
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
        val stored = synchronized(LOCK) { store.put(key(id), encode(blob)) }
        if (!stored) {
            // Never leave a half-written entry behind, and tell the caller the truth.
            remove(id)
            throw SecretStoreException("could not store secret '$id'")
        }
    }

    fun get(id: String): String? {
        val raw = synchronized(LOCK) { store.get(key(id)) } ?: return null
        val blob = decode(raw) ?: run {
            dropIfUnchanged(id, raw)
            return null
        }
        val plain = try {
            crypto.decrypt(blob.iv, blob.ciphertext)
        } catch (e: Exception) {
            if (unreadable(e)) dropIfUnchanged(id, raw)
            return null
        }
        return String(plain, Charsets.UTF_8)
    }

    /** True only when a stored secret still decrypts; a corrupt entry is cleaned up here too. */
    fun has(id: String): Boolean = get(id) != null

    fun remove(id: String) {
        synchronized(LOCK) { store.remove(key(id)) }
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

    /** Failures that mean "these bytes can never be read again", not "the keystore hiccuped". */
    private fun unreadable(error: Throwable): Boolean {
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth++ < 8) {
            when (cause) {
                // Wrong key, tampered/truncated ciphertext, or a key the platform killed: unreadable.
                is AEADBadTagException,
                is KeyPermanentlyInvalidatedException,
                is InvalidKeyException,          // KPI's superclass; also the JVM-test stand-in
                is UnrecoverableKeyException,
                is IllegalBlockSizeException -> return true
                // Anything else (provider hiccup, engine busy) keeps the ciphertext for a retry.
                else -> Unit
            }
            cause = cause.cause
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

        /** Reserved for speech recognition. */
        const val ASR = "asr"

        const val PREFS = "pocket_agent_secrets"

        /** One lock for every store instance on the same prefs file: read-check-delete is atomic. */
        private val LOCK = Any()

        private const val PREFIX = "secret."
        private const val VERSION = "v1"
        private val ENCODER: Base64.Encoder = Base64.getEncoder()
        private val DECODER: Base64.Decoder = Base64.getDecoder()
    }
}
