package dev.pocketagent.secrets

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** In-memory [KeyValueStore] so store tests never touch Android SharedPreferences. */
class MemoryKeyValueStore(initial: Map<String, String> = emptyMap()) : KeyValueStore {
    val values: MutableMap<String, String> = LinkedHashMap(initial)

    override fun get(key: String): String? = values[key]

    override fun put(key: String, value: String) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }

    override fun clear() {
        values.clear()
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

/** Encrypts fine, decrypts nothing: what a cleared/rotated AndroidKeyStore looks like. */
class RotatedCrypto(private val real: SecretCrypto = AesGcmCrypto()) : SecretCrypto {
    override fun encrypt(plain: ByteArray): CipherBlob = real.encrypt(plain)

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray =
        throw GeneralSecurityException("key was invalidated")
}

/** Encryption itself fails (keystore unavailable): nothing may be written. */
class FailingCrypto(private val reason: String = "keystore unavailable") : SecretCrypto {
    override fun encrypt(plain: ByteArray): CipherBlob = throw GeneralSecurityException(reason)

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = throw GeneralSecurityException(reason)
}
