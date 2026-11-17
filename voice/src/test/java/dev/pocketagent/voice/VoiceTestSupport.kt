package dev.pocketagent.voice

import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.SecretCrypto
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream

/** In-memory [KeyValueStore]; the voice tests never touch SharedPreferences. */
open class MemoryKeyValueStore(initial: Map<String, String> = emptyMap()) : KeyValueStore {
    val values: MutableMap<String, String> = LinkedHashMap(initial)

    override fun get(key: String): String? = values[key]

    override fun put(key: String, value: String): Boolean {
        values[key] = value
        return true
    }

    override fun putAll(values: Map<String, String>): Boolean {
        this.values.putAll(values)
        return true
    }

    override fun remove(key: String): Boolean {
        values.remove(key)
        return true
    }

    override fun clear(): Boolean {
        values.clear()
        return true
    }
}

/** Plain-JVM AES-256-GCM: the JVM has no AndroidKeyStore. */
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
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128

        fun generate(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
}

/** The tar.bz2 the release publishes: one top-level directory holding the two files. */
fun tarBz2(entries: Map<String, ByteArray>, root: String = "sherpa-onnx-sense-voice-fixture"): ByteArray {
    val tarOut = ByteArrayOutputStream()
    TarArchiveOutputStream(tarOut).use { tar ->
        for ((name, bytes) in entries) {
            val entry = TarArchiveEntry("$root/$name").apply { size = bytes.size.toLong() }
            tar.putArchiveEntry(entry)
            tar.write(bytes)
            tar.closeArchiveEntry()
        }
    }
    val out = ByteArrayOutputStream()
    BZip2CompressorOutputStream(out).use { it.write(tarOut.toByteArray()) }
    return out.toByteArray()
}

fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
