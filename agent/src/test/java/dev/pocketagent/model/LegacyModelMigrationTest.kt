package dev.pocketagent.model

import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.FailingCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyModelMigrationTest {

    private val legacy = MemoryKeyValueStore()
    private val pocketLlm = MemoryKeyValueStore()
    private val configPrefs = MemoryKeyValueStore()
    private val secretPrefs = MemoryKeyValueStore()
    private val config = ModelConfigStore(configPrefs)
    private val secrets = SecretStore(secretPrefs, AesGcmCrypto())

    private fun migrate(secrets: SecretStore = this.secrets, legacyStores: List<MemoryKeyValueStore> = listOf(legacy, pocketLlm)) =
        LegacyModelMigration.migrate(legacyStores, config, secrets)

    @Test
    fun movesThePlaintextKeyAndClearsTheOldFile() {
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.anthropic.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "claude-sonnet-4-5")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-legacy")

        assertTrue(migrate())

        assertEquals("sk-test-legacy", secrets.get(SecretStore.LLM))
        assertTrue("the plaintext copy must be gone", legacy.values.isEmpty())
        val settings = config.read()
        assertEquals("anthropic", settings.provider)
        assertEquals("https://api.anthropic.com", settings.baseUrl)
        assertEquals("claude-sonnet-4-5", settings.model)
        assertFalse(secretPrefs.values.getValue("secret." + SecretStore.LLM).contains("sk-test-legacy"))
    }

    @Test
    fun migratesConfigEvenWithoutAKey() {
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.openai.com/v1")
        legacy.put(LegacyModelMigration.KEY_MODEL, "gpt-4o-mini")

        assertFalse(migrate())

        val settings = config.read()
        assertEquals("openai", settings.provider)
        assertEquals("https://api.openai.com/v1", settings.baseUrl)
        assertEquals("gpt-4o-mini", settings.model)
        assertTrue(legacy.values.isEmpty())
    }

    @Test
    fun isIdempotent() {
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-once")

        assertTrue(migrate())
        assertFalse(migrate())
        assertEquals("sk-test-once", secrets.get(SecretStore.LLM))
        assertTrue(legacy.values.isEmpty())
    }

    @Test
    fun keepsThePlaintextWhenEncryptionFails() {
        val brokenSecrets = SecretStore(MemoryKeyValueStore(), FailingCrypto())
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-retry-me")

        assertFalse(migrate(brokenSecrets))

        assertEquals("sk-test-retry-me", legacy.get(LegacyModelMigration.KEY_API_KEY))
        assertNull(brokenSecrets.get(SecretStore.LLM))
        assertEquals("deepseek", config.read().provider)
    }

    @Test
    fun keepsThePlaintextWhenTheStoreRefusesTheWrite() {
        secretPrefs.refuseWrites = true
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-disk-full")

        assertFalse(migrate())

        assertEquals("sk-test-disk-full", legacy.get(LegacyModelMigration.KEY_API_KEY))
    }

    @Test
    fun theSecondLegacyFileIsUsedWhenTheFirstIsEmpty() {
        pocketLlm.put(LegacyModelMigration.KEY_BASE_URL, "https://api.openai.com")
        pocketLlm.put(LegacyModelMigration.KEY_MODEL, "gpt-4o-mini")
        pocketLlm.put(LegacyModelMigration.KEY_API_KEY, "sk-test-pocket")

        assertTrue(migrate())

        assertEquals("sk-test-pocket", secrets.get(SecretStore.LLM))
        assertEquals("openai", config.read().provider)
        assertTrue(pocketLlm.values.isEmpty())
    }

    /**
     * Two files naming two different servers are never combined: the key belongs to address B, so it
     * must not be attached to address A (and both records stay for the user to resolve).
     */
    @Test
    fun addressesFromDifferentFilesAreNotCombined() {
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")
        pocketLlm.put(LegacyModelMigration.KEY_BASE_URL, "https://api.openai.com")
        pocketLlm.put(LegacyModelMigration.KEY_MODEL, "gpt-4o-mini")
        pocketLlm.put(LegacyModelMigration.KEY_API_KEY, "sk-test-pocket")

        assertFalse(migrate())

        assertNull(secrets.get(SecretStore.LLM))
        assertFalse("no half-chosen address may be written", config.hasSaved())
        assertEquals("sk-test-pocket", pocketLlm.get(LegacyModelMigration.KEY_API_KEY))
        assertEquals("https://api.deepseek.com", legacy.get(LegacyModelMigration.KEY_BASE_URL))
    }

    @Test
    fun theSameAddressInBothFilesCanBeCombined() {
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")
        pocketLlm.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com/v1")
        pocketLlm.put(LegacyModelMigration.KEY_API_KEY, "sk-test-same")

        assertTrue(migrate())

        assertEquals("sk-test-same", secrets.get(SecretStore.LLM))
        assertEquals("https://api.deepseek.com/v1", config.read().baseUrl)
        assertTrue(legacy.values.isEmpty())
        assertTrue(pocketLlm.values.isEmpty())
    }

    @Test
    fun neverOverwritesANewerConfig() {
        config.save("gemini", "https://generativelanguage.googleapis.com", "gemini-2.5-flash")
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")

        migrate()

        assertEquals("gemini", config.read().provider)
        assertEquals("gemini-2.5-flash", config.read().model)
    }

    @Test
    fun aNewerStoredKeyWinsOverTheLegacyOne() {
        secrets.put(SecretStore.LLM, "sk-test-new")
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-old")

        assertTrue(migrate())

        assertEquals("sk-test-new", secrets.get(SecretStore.LLM))
        assertTrue(legacy.values.isEmpty())
    }

    @Test
    fun emptyLegacyStoreDoesNothing() {
        assertFalse(migrate())
        assertFalse(config.hasSaved())
        assertTrue(secretPrefs.values.isEmpty())
    }

    @Test
    fun anInvalidLegacyAddressIsNotMigrated() {
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "ftp://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-keep")

        assertFalse(migrate())

        assertFalse("nothing may be written from an unusable address", config.hasSaved())
        assertEquals("sk-test-keep", legacy.get(LegacyModelMigration.KEY_API_KEY))
        assertNull(secrets.get(SecretStore.LLM))
    }

    /**
     * The OCR sequence: the new settings page saves address B with key B, and an old build left a
     * plaintext key A next to address A. Key A must not be attached to address B (it would be sent
     * there); it stays plaintext until the user resolves it, and address B stays untouched.
     */
    @Test
    fun aKeyFromAnotherAddressIsNotAttachedToTheNewOne() {
        config.save("openai", "https://api.openai.com", "gpt-4o-mini")
        secrets.put(SecretStore.LLM, "sk-test-new-host-key")
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-old-host-key")

        assertFalse(migrate())

        assertEquals("https://api.openai.com/v1", config.read().baseUrl)
        assertEquals("sk-test-new-host-key", secrets.get(SecretStore.LLM))
        assertEquals("the conflicting plaintext must stay for the user", "sk-test-old-host-key", legacy.get(LegacyModelMigration.KEY_API_KEY))
    }

    @Test
    fun aKeyForTheSameAddressJoinsTheSavedConfig() {
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com/v1")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-same-host")

        assertTrue(migrate())

        assertEquals("sk-test-same-host", secrets.get(SecretStore.LLM))
        assertTrue(legacy.values.isEmpty())
        assertEquals("deepseek-chat", config.read().model)
    }

    @Test
    fun aPlaintextKeyWithNoAddressIsLeftAlone() {
        config.save("openai", "https://api.openai.com", "gpt-4o-mini")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-no-address")

        assertFalse(migrate())

        assertEquals("sk-test-no-address", legacy.get(LegacyModelMigration.KEY_API_KEY))
        assertEquals("https://api.openai.com/v1", config.read().baseUrl)
    }

    /** A key-only record must never write a defaulted configuration that then blocks every retry. */
    @Test
    fun aKeyOnlyRecordDoesNotWedgeTheNextRun() {
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-bare")

        assertFalse(migrate())
        assertFalse("no defaulted address may be written", config.hasSaved())
        assertFalse(migrate())
        assertEquals("sk-test-bare", legacy.get(LegacyModelMigration.KEY_API_KEY))
    }

    /** A temporarily unreadable stored key defers the migration: overwriting it would destroy it. */
    @Test
    fun anUnreadableStoredKeyDefersTheMigration() {
        secrets.put(SecretStore.LLM, "sk-test-newer")
        val savedCiphertext = secretPrefs.values.getValue("secret." + SecretStore.LLM)
        // The same prefs seen through a different keystore key: unreadable, not necessarily gone.
        val unreadable = SecretStore(secretPrefs, AesGcmCrypto())
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-legacy")

        assertEquals(
            dev.pocketagent.secrets.SecretState.Unreadable,
            unreadable.state(SecretStore.LLM),
        )
        assertFalse(migrate(unreadable))

        assertEquals("the ciphertext must not be replaced", savedCiphertext, secretPrefs.values.getValue("secret." + SecretStore.LLM))
        assertEquals("the plaintext stays for a later attempt", "sk-test-legacy", legacy.get(LegacyModelMigration.KEY_API_KEY))
    }
}
