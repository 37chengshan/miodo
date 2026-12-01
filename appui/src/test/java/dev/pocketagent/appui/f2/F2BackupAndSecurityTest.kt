package dev.pocketagent.appui.f2

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.ui.BackupEngine
import dev.pocketagent.appui.ui.BackupPage
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretCrypto
import dev.pocketagent.secrets.SecretStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class F2BackupAndSecurityTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private class JvmAesCrypto : SecretCrypto {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var encryptCalls = 0
            private set

        override fun encrypt(plain: ByteArray): CipherBlob {
            encryptCalls++
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            return CipherBlob(cipher.iv, cipher.doFinal(plain))
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return cipher.doFinal(ciphertext)
        }
    }

    @Test
    fun excludesWirelessDebuggingKeysAndPaths() {
        val sensitivePaths = listOf(
            "noBackupFilesDir/adb/adbkey",
            "adb/adbkey.pub",
            "files/adb_pairing_cert.pem",
            "wireless_adb_token",
            "pairing_key_rsa",
        )
        sensitivePaths.forEach { path ->
            assertTrue("Expected $path to be excluded", BackupEngine.isExcludedPath(path))
        }
        assertFalse(BackupEngine.isExcludedPath("routes/sample_route.json"))
        assertFalse(BackupEngine.isExcludedPath("memory/facts.enc"))
    }

    @Test
    fun buildExportPayloadScrubsWirelessAdbKeyAndFlagsCredentials() {
        val fakeAdbPrivateKey = "-----BEGIN PRIVATE KEY-----ADB_SECRET_998877-----END PRIVATE KEY-----"
        val payload = BackupEngine.buildExportPayload(
            modelConfigsJson = """{"version":1}""",
            wirelessAdbPrivateKey = fakeAdbPrivateKey,
            apiKeys = mapOf(
                SecretStore.LLM to "sk-live-test-12345",
                "adbkey" to "MUST_BE_DROPPED",
            ),
            prefs = mapOf(
                "app" to mapOf("live_overlay" to true, "adb_secret" to fakeAdbPrivateKey),
                "adb" to mapOf("host" to "127.0.0.1"),
            ),
        )
        assertFalse(payload.contains("ADB_SECRET_998877"))
        assertFalse(payload.contains("MUST_BE_DROPPED"))
        assertTrue(BackupEngine.hasCredentials(payload))
        assertTrue(BackupPage.requiresStrongConfirmationForImport())

        val noKeys = BackupPage.buildExportPayload(modelConfigsJson = "{}")
        assertFalse(BackupEngine.hasCredentials(noKeys))
    }

    @Test
    fun importReencryptsSecretsWithLocalKeyStoreAndRejectsTraversal() {
        val memoryDir = File(ctx.filesDir, "memory").apply { mkdirs() }
        val adbDir = File(ctx.noBackupFilesDir, "adb").apply { mkdirs() }
        File(adbDir, "adbkey").writeText("PRIVATE_ADB_KEY_MATERIAL")
        File(memoryDir, "user.json").writeText("""{"facts":["likes tea"]}""")

        val out = ByteArrayOutputStream()
        val manifest = JSONObject().apply {
            put("schema", BackupEngine.SCHEMA)
            put("credentials", JSONObject().apply {
                put(SecretStore.ASR, "sk-voice-reencrypted-999")
                put("adbkey", "must-never-import")
            })
            put("prefs", JSONObject().apply {
                put("miodo_ui_prefs", JSONObject().put("reasoning_display_mode", "expanded"))
                put("adb", JSONObject().put("port", 5555))
            })
        }

        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("files/routes/r1.json"))
            zip.write("""{"id":"r1"}""".toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            // Malicious path traversal & ADB entry must both be skipped
            zip.putNextEntry(ZipEntry("files/../../evil.txt"))
            zip.write("evil".toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("files/adb/adbkey"))
            zip.write("OVERWRITE_ATTEMPT".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }

        val testCrypto = JvmAesCrypto()
        val summary = BackupEngine.importFromZip(
            context = ctx,
            input = ByteArrayInputStream(out.toByteArray()),
            secretCryptoFactory = { testCrypto },
        )

        assertEquals(1, summary.restoredFiles)
        assertEquals(1, summary.reencryptedSecrets)
        assertTrue("SecretCrypto must encrypt imported key locally", testCrypto.encryptCalls >= 1)

        // Verify key is retrievable via SecretStore & NOT stored in plaintext in SharedPreferences
        val rawPrefs = ctx.getSharedPreferences("pocket_agent_secrets", Context.MODE_PRIVATE)
        val storedBlob = rawPrefs.getString("secret.${SecretStore.ASR}", null)
        assertNotNull(storedBlob)
        assertNotEquals("sk-voice-reencrypted-999", storedBlob)
        assertFalse(storedBlob!!.contains("sk-voice-reencrypted-999"))

        val store = SecretStore(PrefsKeyValueStore(rawPrefs), testCrypto)
        assertEquals("sk-voice-reencrypted-999", store.get(SecretStore.ASR))
        assertEquals(null, store.get("adbkey"))

        // Verify preference & traversal safety
        assertEquals(
            "expanded",
            ctx.getSharedPreferences("miodo_ui_prefs", Context.MODE_PRIVATE)
                .getString("reasoning_display_mode", null),
        )
        assertFalse(File(ctx.filesDir.parentFile, "evil.txt").exists())
        assertEquals("PRIVATE_ADB_KEY_MATERIAL", File(adbDir, "adbkey").readText())
        assertTrue(File(ctx.filesDir, "routes/r1.json").isFile)
    }
}
