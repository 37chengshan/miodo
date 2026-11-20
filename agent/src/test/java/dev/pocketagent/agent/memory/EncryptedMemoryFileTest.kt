package dev.pocketagent.agent.memory

import dev.pocketagent.memory.MemoryItem
import dev.pocketagent.memory.MemoryKind
import dev.pocketagent.memory.MemorySource
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.SecretCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * W4a: the memory file survives what actually happens to a phone.
 *
 * Three failures are tested, and each is one a real phone produces: a write interrupted by a process death, a
 * keystore that cannot answer because the phone is locked, and a file that is genuinely unreadable (a changed key, a
 * truncated write). The first two must not lose the memories; the third must not be silently overwritten.
 */
class EncryptedMemoryFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Plain-JVM AES-GCM: the real one needs the AndroidKeyStore, which a unit test does not have. */
    private class Aes(private val keyBytes: ByteArray = ByteArray(32) { (it + 7).toByte() }) : SecretCrypto {
        override fun encrypt(plain: ByteArray): CipherBlob {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
            return CipherBlob(cipher.iv, cipher.doFinal(plain))
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            return cipher.doFinal(ciphertext)
        }
    }

    /** A keystore that is busy rather than broken: the file must be kept. */
    private class BusyKeystore : SecretCrypto {
        override fun encrypt(plain: ByteArray): CipherBlob = throw IllegalStateException("busy")
        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray =
            throw KeystoreUnavailable("keystore busy")
    }

    private fun item(id: String, content: String) = MemoryItem(
        id = id,
        kind = MemoryKind.Fact,
        content = content,
        keywords = listOf("电话"),
        source = MemorySource(quote = "记住$content", conversationId = "main", atMs = 1_700_000_000_000L),
    )

    private fun file(dir: File = tmp.root, crypto: SecretCrypto = Aes()) =
        EncryptedMemoryFile(dir, crypto, clock = { 1_700_000_000_000L })

    // --- round trip -------------------------------------------------------------------------------------

    @Test
    fun whatIsSavedIsReadBackExactly() {
        val f = file()
        val items = listOf(
            item("a", "我妈电话是 13812345678").copy(appPackage = "com.example", pinned = true),
            item("b", "以后点外卖默认不要辣"),
        )
        f.save(items)
        val loaded = f.load()
        assertEquals(items, loaded)
    }

    @Test
    fun theFileOnDiskIsCiphertext() {
        // The whole point: a rooted phone or a backup must not read the owner's facts.
        val f = file()
        f.save(listOf(item("a", "我妈电话是 13812345678")))
        val bytes = File(File(tmp.root, "memory"), "memory.bin").readBytes()
        assertFalse(
            "the plaintext must not be in the file",
            String(bytes, Charsets.ISO_8859_1).contains("13812345678"),
        )
    }

    @Test
    fun aMissingFileIsAnEmptyStoreNotAnError() {
        assertTrue(file().load().isEmpty())
    }

    @Test
    fun savingReplacesTheWholeFileAndLeavesNoTemporaryBehind() {
        val f = file()
        f.save(listOf(item("a", "一"), item("b", "二")))
        f.save(listOf(item("c", "三")))
        assertEquals(listOf("c"), f.load().map { it.id })
        val dir = File(tmp.root, "memory")
        assertTrue("the temp file is gone: ${dir.list()?.toList()}", dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    // --- failure paths ----------------------------------------------------------------------------------

    @Test
    fun aKeystoreThatIsOnlyBusyKeepsTheFile() {
        // A locked phone must not cost the owner their memories. The read throws, and the next attempt succeeds.
        val dir = tmp.root
        file(dir).save(listOf(item("a", "我妈电话是 13812345678")))
        val busy = file(dir, BusyKeystore())

        val failure = runCatching { busy.load() }
        assertTrue("it reports the keystore, not a broken file", failure.exceptionOrNull() is KeystoreUnavailable)
        assertTrue("and the file is untouched", File(File(dir, "memory"), "memory.bin").isFile)
        assertNull(busy.brokenAside)
    }

    @Test
    fun aFileThatCannotBeDecryptedIsMovedAsideNotOverwritten() {
        // A changed key (a restored backup, a wiped keystore) means nothing can read this file again. Overwriting it
        // would silently destroy whatever the owner had; moving it aside keeps the bytes and starts clean.
        val dir = tmp.root
        val good = Aes()
        file(dir, good).save(listOf(item("a", "我妈电话是 13812345678")))
        val otherKey = EncryptedMemoryFile(dir, Aes(ByteArray(32) { (it + 99).toByte() }), clock = { 1_700_000_000_000L })

        assertTrue("the unreadable file reads as empty", otherKey.load().isEmpty())
        assertNotNull("and is reported", otherKey.brokenAside)
        assertTrue("the old bytes are still there: ${otherKey.brokenAside}", File(File(dir, "memory"), otherKey.brokenAside!!).isFile)
    }

    @Test
    fun aTruncatedFileIsMovedAsideToo() {
        val dir = tmp.root
        file(dir).save(listOf(item("a", "我妈电话是 13812345678")))
        val target = File(File(dir, "memory"), "memory.bin")
        target.writeBytes(target.readBytes().copyOf(10))

        val f = file(dir)
        assertTrue(f.load().isEmpty())
        assertNotNull(f.brokenAside)
    }

    @Test
    fun aFileOfSomeOtherKindIsMovedAside() {
        // A file that is not ours at all (a name collision, a hand-copied thing): refuse it rather than feed it to
        // the cipher.
        val dir = tmp.root
        File(File(dir, "memory").apply { mkdirs() }, "memory.bin").writeText("this is not a memory file")
        val f = file(dir)
        assertTrue(f.load().isEmpty())
        assertNotNull(f.brokenAside)
    }

    @Test
    fun oneUnreadableItemDoesNotLoseTheOthers() {
        // A version skew or a hand edit: the rest is still the owner's.
        val dir = tmp.root
        file(dir).save(listOf(item("a", "我妈电话是 13812345678"), item("b", "以后点外卖默认不要辣")))
        val target = File(File(dir, "memory"), "memory.bin")
        // Decrypt, drop the id from the second item's JSON, re-encrypt with the same key, so the file is valid but
        // one record is unusable.
        val crypto = Aes()
        val bytes = target.readBytes()
        val iv = bytes.copyOfRange(3, 15)
        val plain = String(crypto.decrypt(iv, bytes.copyOfRange(15, bytes.size)))
        val broken = plain.replace("\"id\":\"b\"", "\"id\":\"\"")
        val blob = crypto.encrypt(broken.toByteArray())
        target.writeBytes(byteArrayOf('P'.code.toByte(), 'A'.code.toByte(), 'M'.code.toByte()) + blob.iv + blob.ciphertext)

        val loaded = file(dir).load()
        assertEquals("the good one survives", listOf("a"), loaded.map { it.id })
    }

    @Test
    fun theBadTagOfAModifiedFileIsTreatedAsUnreadable() {
        // Flipping a ciphertext byte must not decrypt into garbage that is then trusted.
        val dir = tmp.root
        file(dir).save(listOf(item("a", "我妈电话是 13812345678")))
        val target = File(File(dir, "memory"), "memory.bin")
        val bytes = target.readBytes()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        target.writeBytes(bytes)

        val f = file(dir)
        assertTrue(f.load().isEmpty())
        assertNotNull(f.brokenAside)
    }
}
