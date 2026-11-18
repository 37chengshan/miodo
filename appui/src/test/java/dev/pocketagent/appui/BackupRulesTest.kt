package dev.pocketagent.appui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The key must never leave the phone through a backup. `allowBackup=false` is the primary guard;
 * these rules are the second one, and `.xml.bak` leftovers are the copy people forget.
 */
class BackupRulesTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("missing $path (tests run in the module directory)", file.isFile)
        return file.readText()
    }

    private val manifest = read("src/main/AndroidManifest.xml")
    private val backupRules = read("src/main/res/xml/backup_rules.xml")
    private val extractionRules = read("src/main/res/xml/data_extraction_rules.xml")

    private val stores = listOf(
        "pocket_agent_secrets",
        "pocket_agent_model",
        "pocket_agent_voice",
        "llm",
        "pocket_agent_llm",
    )

    @Test
    fun backupsAreOffAndBothRuleFilesAreWired() {
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
        assertTrue(manifest.contains("android:fullBackupContent=\"@xml/backup_rules\""))
        assertTrue(manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))
    }

    @Test
    fun everyStoreAndItsBackupCopyIsExcludedFromLegacyBackup() {
        for (store in stores) {
            assertTrue("$store.xml must be excluded", backupRules.contains("path=\"$store.xml\""))
            assertTrue("$store.xml.bak must be excluded", backupRules.contains("path=\"$store.xml.bak\""))
        }
    }

    @Test
    fun cloudBackupAndDeviceTransferBothExcludeThem() {
        val cloud = extractionRules.substringAfter("<cloud-backup>").substringBefore("</cloud-backup>")
        val transfer = extractionRules.substringAfter("<device-transfer>").substringBefore("</device-transfer>")
        for (store in stores) {
            assertTrue("cloud backup must exclude $store.xml", cloud.contains("path=\"$store.xml\""))
            assertTrue("cloud backup must exclude $store.xml.bak", cloud.contains("path=\"$store.xml.bak\""))
            assertTrue("device transfer must exclude $store.xml", transfer.contains("path=\"$store.xml\""))
            assertTrue("device transfer must exclude $store.xml.bak", transfer.contains("path=\"$store.xml.bak\""))
        }
    }

    @Test
    fun noRuleFileNamesAKeyOrAValue() {
        assertFalse(backupRules.contains("secret=", ignoreCase = true))
        assertFalse(extractionRules.contains("value=", ignoreCase = true))
    }
}
