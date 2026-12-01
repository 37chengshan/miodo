package dev.pocketagent.appui.f2

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.ui.BackupEngine
import dev.pocketagent.appui.ui.BackupPage
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretCrypto
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupEngineTest {

    private class ReversingCrypto : SecretCrypto {
        var encryptCalls = 0
            private set

        override fun encrypt(plain: ByteArray): CipherBlob {
            encryptCalls++
            return CipherBlob(ByteArray(12) { 0x2A }, plain.reversedArray())
        }

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray =
            ciphertext.reversedArray()
    }

    @Test
    fun excludesWirelessAdbPathsAndPrivateKeys() {
        assertTrue(BackupEngine.isExcludedPath("noBackupFilesDir/adb/adbkey"))
        assertTrue(BackupEngine.isExcludedPath("adb/adb_pairing_secret"))
        assertTrue(BackupEngine.isExcludedPath("prefs/wireless_adb_port"))
        assertFalse(BackupEngine.isExcludedPath("routes/jd_order.json"))
        assertFalse(BackupEngine.isExcludedPath("memory/facts.enc"))

        val payload = BackupEngine.buildExportPayload(
            modelConfigsJson = """{"provider":"deepseek"}""",
            wirelessAdbPrivateKey = "-----BEGIN PRIVATE KEY-----\nSECRET_ADB_KEY\n-----END PRIVATE KEY-----",
            apiKeys = mapOf(SecretStore.ASR to "sk-asr-test-1234", "adb_pairing_secret" to "should-drop"),
        )
        assertFalse(payload.contains("SECRET_ADB_KEY"))
        assertFalse(payload.contains("should-drop"))
        assertTrue(payload.contains("sk-asr-test-1234"))
        assertTrue(BackupEngine.hasCredentials(payload))
        assertTrue(BackupPage.requiresStrongConfirmationForImport())
    }

    @Test
    fun zipRoundTripReencryptsSecretsWithDeviceCrypto() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sourceCrypto = ReversingCrypto()
        val archive = ByteArrayOutputStream()

        // Seed preferences + a sample route file + an adb decoy directory that must stay excluded
        ctx.getSharedPreferences("miodo_ui_prefs", Context.MODE_PRIVATE)
            .edit().putString("reasoning_display_mode", "expanded").commit()
        val routeFile = File(ctx.filesDir, "routes/sample.json").apply {
            parentFile?.mkdirs()
            writeText("""{"id":"r1"}""")
        }
        val adbFile = File(ctx.filesDir, "adb/adbkey").apply {
            parentFile?.mkdirs()
            writeText("PRIVATE_ADB_MATERIAL")
        }
        val manifest = BackupEngine.buildExportPayload(
            modelConfigsJson = "{}",
            apiKeys = mapOf(SecretStore.ASR to "sk-voice-demo-999"),
            prefs = mapOf("miodo_ui_prefs" to mapOf("reasoning_display_mode" to "expanded")),
        )
        java.util.zip.ZipOutputStream(archive).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
            zip.write(manifest.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry("files/routes/sample.json"))
            zip.write(routeFile.readBytes())
            zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry("files/adb/adbkey"))
            zip.write(adbFile.readBytes())
            zip.closeEntry()
        }

        // Wipe local route/prefs before restoring
        routeFile.delete()
        adbFile.delete()
        ctx.getSharedPreferences("miodo_ui_prefs", Context.MODE_PRIVATE).edit().clear().commit()

        val summary = BackupEngine.importFromZip(
            context = ctx,
            input = ByteArrayInputStream(archive.toByteArray()),
            secretCryptoFactory = { sourceCrypto },
        )

        assertEquals(1, summary.restoredFiles)
        assertTrue("ADB key entry must never be restored", !adbFile.exists())
        assertTrue("Route file must be restored", routeFile.isFile)
        assertTrue("Secrets must be re-encrypted with target device SecretCrypto", sourceCrypto.encryptCalls >= 1)
        assertEquals(
            "expanded",
            ctx.getSharedPreferences("miodo_ui_prefs", Context.MODE_PRIVATE).getString("reasoning_display_mode", null),
        )
        val restoredSecretStore = SecretStore(
            PrefsKeyValueStore(ctx.getSharedPreferences("pocket_agent_secrets", Context.MODE_PRIVATE)),
            sourceCrypto,
        )
        assertEquals("sk-voice-demo-999", restoredSecretStore.get(SecretStore.ASR))
    }
}
