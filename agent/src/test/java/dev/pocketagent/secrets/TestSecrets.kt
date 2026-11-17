package dev.pocketagent.secrets

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** In-memory [KeyValueStore] so store tests never touch Android SharedPreferences. */
open class MemoryKeyValueStore(initial: Map<String, String> = emptyMap()) : KeyValueStore {
    val values: MutableMap<String, String> = LinkedHashMap(initial)

    /** Simulates a refused commit (disk full, prefs read-only): memory is left unchanged. */
    @Volatile
    var refuseWrites = false

    /**
     * Simulates `SharedPreferences.commit() == false` as it really behaves: the in-memory map has
     * already been updated, the disk write failed.
     */
    @Volatile
    var failAfterApplying = false

    override fun get(key: String): String? = values[key]

    override fun put(key: String, value: String): Boolean {
        if (refuseWrites) return false
        values[key] = value
        return !failAfterApplying
    }

    override fun putAll(values: Map<String, String>): Boolean {
        if (refuseWrites) return false
        this.values.putAll(values)
        return !failAfterApplying
    }

    override fun remove(key: String): Boolean {
        if (refuseWrites) return false
        values.remove(key)
        return true
    }

    override fun clear(): Boolean {
        if (refuseWrites) return false
        values.clear()
        return true
    }
}

/** Plain-JVM AES-256-GCM: the JVM test runtime has no AndroidKeyStore provider. */
class AesGcmCrypto(private val key: SecretKey = generate()) : SecretCrypto {

    override fun encrypt(plain: ByteArray): CipherBlob {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return CipherBlob(cipher.iv, cipher.doFinal(plain))
    }

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128

        fun generate(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
}

/**
 * Encrypts fine, decrypts nothing: what a cleared/rotated AndroidKeyStore looks like. The platform
 * throws `KeyPermanentlyInvalidatedException`, a subclass of `InvalidKeyException`, which is what a
 * JVM test can construct.
 */
class RotatedCrypto(private val real: SecretCrypto = AesGcmCrypto()) : SecretCrypto {
    override fun encrypt(plain: ByteArray): CipherBlob = real.encrypt(plain)

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray =
        throw java.security.InvalidKeyException("key was invalidated")
}

/**
 * A generic key failure: AndroidKeyStore wraps transient backend problems in `InvalidKeyException`,
 * which is *not* proof of permanent loss, so the ciphertext must be kept.
 */
class TransientKeyCrypto(private val real: SecretCrypto = AesGcmCrypto()) : SecretCrypto {
    override fun encrypt(plain: ByteArray): CipherBlob = real.encrypt(plain)

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray =
        throw java.security.InvalidKeyException("keystore operation failed (transient)")

    /** The state()/get() distinction the store relies on. */
    fun readable(): SecretCrypto = real
}

/** A provider that hiccups: not proof that the ciphertext is unreadable, so it must be kept. */
class BrokenProviderCrypto : SecretCrypto {
    override fun encrypt(plain: ByteArray): CipherBlob = throw GeneralSecurityException("provider busy")

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray =
        throw GeneralSecurityException("provider busy")
}

/** Encryption itself fails (keystore unavailable): nothing may be written. */
class FailingCrypto(private val reason: String = "keystore unavailable") : SecretCrypto {
    override fun encrypt(plain: ByteArray): CipherBlob = throw GeneralSecurityException(reason)

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = throw GeneralSecurityException(reason)
}

/**
 * What `SharedPreferences.commit() == false` really does: the in-memory map has already changed, the
 * disk write failed, and a later remove() works. The failed writer must put the old value back.
 */
class LosingStore : MemoryKeyValueStore() {
    @Volatile
    var failPuts = false

    override fun put(key: String, value: String): Boolean {
        values[key] = value
        return !failPuts
    }

    override fun remove(key: String): Boolean = values.remove(key) != null
}

/**
 * The OCR-F3 case: a transient failure typed as `UnrecoverableKeyException`, wrapping the JCA
 * `KeyStoreException` (instantiable on the JVM; the Android one is not, see SecretStoreTest).
 */
class AndroidBackendCrypto(private val real: SecretCrypto = AesGcmCrypto()) : SecretCrypto {
    override fun encrypt(plain: ByteArray): CipherBlob = real.encrypt(plain)

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray =
        throw java.security.UnrecoverableKeyException("keystore operation failed").apply {
            initCause(java.security.KeyStoreException("backend busy"))
        }
}
