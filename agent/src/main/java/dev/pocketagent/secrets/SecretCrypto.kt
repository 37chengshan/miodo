package dev.pocketagent.secrets

/** One AES-GCM output: a fresh random IV plus the ciphertext (which carries the GCM tag). */
class CipherBlob(val iv: ByteArray, val ciphertext: ByteArray)

/**
 * The encrypt/decrypt half of the secret store. Android ships an AES implementation whose key lives
 * in the AndroidKeyStore and cannot be exported; unit tests inject a plain-JVM AES-GCM one because
 * the Robolectric/JVM test runtime has no AndroidKeyStore provider.
 *
 * Implementations must be safe for concurrent use and must throw on any failure (the store then
 * treats existing ciphertext as unreadable rather than returning garbage).
 */
interface SecretCrypto {
    fun encrypt(plain: ByteArray): CipherBlob
    fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray
}
