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

/**
 * The tar.bz2 the release publishes: one top-level directory holding the two files.
 *
 * CI-DEFLAKE-2: the entries carry a **fixed** modification time. Without one, commons-compress stamps each entry
 * with "now" rounded down to the second, so two builds of the same content a second apart differ in the tar
 * header — and bzip2 turns that into a different *length* (810 vs 812 bytes observed here, 806 vs 810 on CI). The
 * downloader test declares the archive's size from one call and serves the bytes of another, so the download was
 * judged "下载不完整" on a size that never had anything to do with the code under test. A fixture has to be the same
 * bytes every time it is built; nothing else in these tests depends on a build time.
 */
fun tarBz2(
    entries: Map<String, ByteArray>,
    root: String = "sherpa-onnx-sense-voice-fixture",
    modifiedAt: Long = 1_700_000_000_000L,
): ByteArray {
    val tarOut = ByteArrayOutputStream()
    TarArchiveOutputStream(tarOut).use { tar ->
        for ((name, bytes) in entries) {
            val entry = TarArchiveEntry("$root/$name").apply {
                size = bytes.size.toLong()
                modTime = java.util.Date(modifiedAt)
            }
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
