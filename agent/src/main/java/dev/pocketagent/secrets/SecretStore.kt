package dev.pocketagent.secrets

import java.util.Base64

/** Thrown when a secret cannot be stored (keystore unavailable). Never carries the secret itself. */
class SecretStoreException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * API keys and other short secrets, encrypted at rest.
 *
 * Storage: one prefs entry per id (`secret.<id>`), value `v1.<base64 iv>.<base64 ciphertext>`.
 * Plaintext never touches disk, never appears in an exception message or `toString`, and is not
 * logged anywhere in this class.
 *
 * A value that cannot be decrypted (keystore cleared, device restored, corrupt entry) is treated as
 * absent: it is deleted and [get] returns null instead of throwing, so a lost key means "ask the
 * user again", never a crash loop.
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
        store.put(key(id), encode(blob))
    }

    fun get(id: String): String? {
        val raw = store.get(key(id)) ?: return null
        val blob = decode(raw) ?: run {
            store.remove(key(id))
            return null
        }
        val plain = try {
            crypto.decrypt(blob.iv, blob.ciphertext)
        } catch (e: Exception) {
            // Bad ciphertext or a rotated keystore key: drop it so the next write starts clean.
            store.remove(key(id))
            return null
        }
        return String(plain, Charsets.UTF_8)
    }

    /** True only when a stored secret still decrypts; a corrupt entry is cleaned up here too. */
    fun has(id: String): Boolean = get(id) != null

    fun remove(id: String) {
        store.remove(key(id))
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

        private const val PREFIX = "secret."
        private const val VERSION = "v1"
        private val ENCODER: Base64.Encoder = Base64.getEncoder()
        private val DECODER: Base64.Decoder = Base64.getDecoder()
    }
}
