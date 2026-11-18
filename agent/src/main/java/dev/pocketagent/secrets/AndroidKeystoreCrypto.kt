package dev.pocketagent.secrets

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM under a non-exportable AndroidKeyStore key: the ciphertext in prefs is useless on a
 * copied device backup, because the key never leaves the keystore. No user authentication is
 * required, so background use (the planner, speech) can decrypt without prompting.
 *
 * Keys can be permanently invalidated (`KeyPermanentlyInvalidatedException` /
 * `InvalidKeyException`) even without user authentication: a lock-screen reset, "clear
 * credentials", a restored backup, or a keystore upgrade. That happens at `Cipher.init`, not at
 * `getEntry`, so [encrypt] treats it as "this key is gone": it deletes the alias, generates a new
 * key and retries once. [decrypt] keeps throwing, and [SecretStore] then drops the ciphertext it can
 * no longer read — writing the next secret always works, reading an old one never crashes.
 *
 * The keystore itself sits behind [KeystoreSession] so the invalidation path runs in JVM tests.
 */
class AndroidKeystoreCrypto internal constructor(
    private val session: KeystoreSession,
) : SecretCrypto {

    constructor() : this(AndroidKeystoreSession())

    override fun encrypt(plain: ByteArray): CipherBlob = synchronized(LOCK) {
        val cipher = try {
            session.cipher(Cipher.ENCRYPT_MODE, null)
        } catch (e: GeneralSecurityException) {
            // Exactly the "the key is dead" case, and only there: drop the alias and use a fresh key.
            if (!isInvalidatedKey(e)) throw e
            session.invalidateKey()
            session.cipher(Cipher.ENCRYPT_MODE, null)
        }
        CipherBlob(cipher.iv, cipher.doFinal(plain))
    }

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = synchronized(LOCK) {
        require(iv.size == IV_BYTES) { "unexpected IV length" }
        // A dead key throws here on purpose: SecretStore deletes the unreadable ciphertext.
        val cipher = session.cipher(Cipher.DECRYPT_MODE, iv)
        cipher.doFinal(ciphertext)
    }

    private companion object {
        /**
         * One lock for every instance: the app builds the crypto per call site, and two instances
         * must never generate (or delete) the same alias concurrently.
         */
        val LOCK = Any()

        const val TAG_BITS = 128
        const val IV_BYTES = 12
    }
}

/**
 * The keystore seam: an initialised AES-GCM cipher for the stored key, and a way to drop that key.
 * [KeyPermanentlyInvalidatedException] is a subclass of [InvalidKeyException]; both mean "this key
 * can never be used again".
 */
internal fun isInvalidatedKey(e: GeneralSecurityException): Boolean =
    e is KeyPermanentlyInvalidatedException || e is InvalidKeyException

/** What [AndroidKeystoreCrypto] needs from the platform keystore. */
internal interface KeystoreSession {
    /**
     * An AES-GCM cipher initialised with the stored key (created on first use), with [iv] for
     * decryption and a platform-generated random IV for encryption.
     */
    fun cipher(mode: Int, iv: ByteArray?): Cipher

    /** Deletes the stored key so the next [cipher] call generates a fresh one. */
    fun invalidateKey()
}

/** The real AndroidKeyStore, one fresh [KeyStore] handle per call (cheap, and always current). */
internal class AndroidKeystoreSession : KeystoreSession {

    override fun cipher(mode: Int, iv: ByteArray?): Cipher {
        val key = key()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        if (mode == Cipher.DECRYPT_MODE) {
            requireNotNull(iv) { "decryption needs an IV" }
            cipher.init(mode, key, GCMParameterSpec(TAG_BITS, iv))
        } else {
            // No IV parameter: randomized encryption asks the keystore for a fresh random IV.
            cipher.init(mode, key)
        }
        return cipher
    }

    override fun invalidateKey() {
        keystore().deleteEntry(ALIAS)
    }

    /** The stored key, or a newly generated one. An unreadable entry is replaced, not fatal. */
    private fun key(): SecretKey {
        val keyStore = keystore()
        val existing = try {
            (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        } catch (e: GeneralSecurityException) {
            null
        }
        if (existing != null) return existing
        return generate()
    }

    private fun keystore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun generate(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .setUserAuthenticationRequired(false)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "pocket_agent_secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val TAG_BITS = 128
    }
}
