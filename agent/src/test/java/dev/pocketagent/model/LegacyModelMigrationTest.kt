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
    private val configPrefs = MemoryKeyValueStore()
    private val secretPrefs = MemoryKeyValueStore()
    private val config = ModelConfigStore(configPrefs)
    private val secrets = SecretStore(secretPrefs, AesGcmCrypto())

    @Test
    fun movesThePlaintextKeyAndClearsTheOldFile() {
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.anthropic.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "claude-sonnet-4-5")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-legacy")

        assertTrue(LegacyModelMigration.migrate(legacy, config, secrets))

        assertEquals("sk-test-legacy", secrets.get(SecretStore.LLM))
        assertTrue("the plaintext copy must be gone", legacy.values.isEmpty())
        val settings = config.read()
        assertEquals("anthropic", settings.provider)
        assertEquals("https://api.anthropic.com", settings.baseUrl)
        assertEquals("claude-sonnet-4-5", settings.model)
        val stored = secretPrefs.values.getValue("secret." + SecretStore.LLM)
        assertFalse(stored.contains("sk-test-legacy"))
    }

    @Test
    fun migratesConfigEvenWithoutAKey() {
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.openai.com/v1")
        legacy.put(LegacyModelMigration.KEY_MODEL, "gpt-4o-mini")

        assertFalse(LegacyModelMigration.migrate(legacy, config, secrets))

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

        assertTrue(LegacyModelMigration.migrate(legacy, config, secrets))
        assertFalse(LegacyModelMigration.migrate(legacy, config, secrets))
        assertEquals("sk-test-once", secrets.get(SecretStore.LLM))
        assertTrue(legacy.values.isEmpty())
    }

    @Test
    fun keepsThePlaintextWhenEncryptionFails() {
        val brokenSecrets = SecretStore(MemoryKeyValueStore(), FailingCrypto())
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-retry-me")

        assertFalse(LegacyModelMigration.migrate(legacy, config, brokenSecrets))

        assertEquals(
            "sk-test-retry-me",
            legacy.get(LegacyModelMigration.KEY_API_KEY),
        )
        assertNull(brokenSecrets.get(SecretStore.LLM))
        // The non-secret config still moved, so the next start only has the key left to do.
        assertEquals("deepseek", config.read().provider)
    }

    @Test
    fun neverOverwritesANewerConfig() {
        config.save("gemini", "https://generativelanguage.googleapis.com", "gemini-2.5-flash")
        legacy.put(LegacyModelMigration.KEY_BASE_URL, "https://api.deepseek.com")
        legacy.put(LegacyModelMigration.KEY_MODEL, "deepseek-chat")

        LegacyModelMigration.migrate(legacy, config, secrets)

        assertEquals("gemini", config.read().provider)
        assertEquals("gemini-2.5-flash", config.read().model)
    }

    @Test
    fun aNewerStoredKeyWinsOverTheLegacyOne() {
        secrets.put(SecretStore.LLM, "sk-test-new")
        legacy.put(LegacyModelMigration.KEY_API_KEY, "sk-test-old")

        assertTrue(LegacyModelMigration.migrate(legacy, config, secrets))

        assertEquals("sk-test-new", secrets.get(SecretStore.LLM))
        assertTrue(legacy.values.isEmpty())
    }

    @Test
    fun emptyLegacyStoreDoesNothing() {
        assertFalse(LegacyModelMigration.migrate(legacy, config, secrets))
        assertFalse(config.hasSaved())
        assertTrue(secretPrefs.values.isEmpty())
    }
}
