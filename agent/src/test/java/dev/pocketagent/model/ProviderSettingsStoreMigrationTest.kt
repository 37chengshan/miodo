package dev.pocketagent.model

import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The upgrade must survive **whoever reads first**.
 *
 * Found in review: `read(legacy = null)` persisted an empty state, so the model page opening before the first plan
 * wrote "already migrated, nothing there" and the owner's working single-provider setup — and a seeded test build's
 * model — became unreachable forever. An empty answer must not be a decision.
 */
class ProviderSettingsStoreMigrationTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())

    private fun store() = ProviderSettingsStore(kv, secrets)

    private fun legacy() = ModelSettings(
        provider = Providers.DEEPSEEK,
        baseUrl = "https://api.deepseek.com",
        model = "deepseek-chat",
    )

    @Test
    fun anEmptyReadIsNeverPersisted() {
        // The first reader has no legacy configuration to offer; it must leave the store alone.
        val state = store().read()
        assertTrue("nothing to show yet", state.accounts.isEmpty())
        assertNull("and nothing was written", kv.get("provider_settings_v1"))
    }

    @Test
    fun aReaderWithNoLegacyCannotWipeTheFoldForALaterOne() {
        // The exact reported order: the page opens (no legacy), then the planner reads with one.
        secrets.put(SecretStore.LLM, "sk-legacy-key")
        store().read()

        val migrated = store().read(legacy())

        assertEquals("the upgrade still happened", 1, migrated.accounts.size)
        val account = migrated.accounts.single()
        assertEquals("https://api.deepseek.com", account.baseUrl)
        assertEquals("deepseek-chat", account.knownModels.first())
        assertEquals("and the key followed it", "sk-legacy-key", secrets.get(account.keySlot))
        assertEquals("the main role names it", ModelRef(account.id, "deepseek-chat"), migrated.roles.main)
    }

    @Test
    fun aSecondMigrationDoesNotMintASecondAccount() {
        val first = store().read(legacy())
        val second = store().read(legacy())
        assertEquals(1, second.accounts.size)
        assertEquals(first.accounts.single().id, second.accounts.single().id)
    }

    @Test
    fun aPageSaveAfterAnEmptyReadDoesNotBuryTheLegacySetup() {
        // A save with an empty state is a real write (the owner added an account); the legacy fold must still be able
        // to happen afterwards only if nothing was written. This pins that "empty" differs from "one account added".
        assertTrue(store().read().accounts.isEmpty())
        assertNull(kv.get("provider_settings_v1"))
        val migrated = store().readOrMigrate(legacy())
        assertEquals(1, migrated.accounts.size)
        assertNotNull(kv.get("provider_settings_v1"))
    }

    @Test
    fun anExistingStateIsNeverOverwrittenByALegacyFold() {
        // The owner already answered on the new page; a legacy file lying around must not resurrect itself.
        store().write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount("mine", "openai", "Mine", ApiFlavor.OpenAi, "https://api.openai.com/v1"),
                ),
            ),
        )
        val read = store().read(legacy())
        assertEquals(1, read.accounts.size)
        assertEquals("openai", read.accounts.single().providerId)
        assertFalse("no deepseek account appeared", read.accounts.any { it.providerId == "deepseek" })
    }
}
