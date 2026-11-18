package dev.pocketagent.model

import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelConfigStoreTest {

    private val prefs = MemoryKeyValueStore()
    private val store = ModelConfigStore(prefs)

    @Test
    fun emptyStoreYieldsTheDefaultProvider() {
        val settings = store.read()
        assertEquals("deepseek", settings.provider)
        assertEquals("https://api.deepseek.com/v1", settings.baseUrl)
        assertEquals("deepseek-chat", settings.model)
        assertFalse(store.hasSaved())
    }

    @Test
    fun saveNormalizesWhatTheUserTyped() {
        val saved = store.save("deepseek", "https://api.deepseek.com/chat/completions/", "deepseek-chat")
        assertEquals("https://api.deepseek.com/v1", saved!!.baseUrl)
        assertEquals(saved, store.read())
        assertTrue(store.hasSaved())
    }

    @Test
    fun blankFieldsFallBackToTheProviderDefaults() {
        val saved = store.save("anthropic", "  ", " ")
        assertEquals("anthropic", saved!!.provider)
        assertEquals("https://api.anthropic.com", saved.baseUrl)
        assertEquals("claude-sonnet-4-5", saved.model)
    }

    @Test
    fun unknownProviderIdBecomesTheDefault() {
        val saved = store.save("gemini-pro-max", "https://x.example", "m")
        assertEquals("deepseek", saved!!.provider)
    }

    @Test
    fun readRepairsHandEditedValues() {
        prefs.put(ModelConfigStore.KEY_PROVIDER, "anthropic")
        prefs.put(ModelConfigStore.KEY_BASE_URL, "  api.anthropic.com/v1/messages  ")
        prefs.put(ModelConfigStore.KEY_MODEL, " models/claude-sonnet-4-5 ")
        val settings = store.read()
        assertEquals("https://api.anthropic.com", settings.baseUrl)
        // normalizeModel only strips the Gemini prefix; Anthropic keeps the id as typed.
        assertEquals("models/claude-sonnet-4-5", settings.model)
    }

    @Test
    fun anUnusableStoredAddressIsMarkedInsteadOfReplaced() {
        // Falling back to the provider default would send this configuration's key to a host the
        // user did not choose; the settings page must be able to ask for a repair instead.
        prefs.put(ModelConfigStore.KEY_BASE_URL, "ftp://nope")
        val settings = store.read()
        assertTrue(settings.invalid)
        assertEquals("ftp://nope", settings.baseUrl)
    }

    @Test
    fun anUnsetAddressUsesTheDefaultAndStaysValid() {
        assertFalse(store.read().invalid)
        assertEquals("https://api.deepseek.com/v1", store.read().baseUrl)
    }

    @Test
    fun anInvalidAddressIsRejectedAndNothingIsWritten() {
        store.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val before = prefs.values.toMap()

        assertThrows(ProviderUrlException::class.java) {
            store.save("deepseek", "ftp://api.deepseek.com/v1", "other-model")
        }

        assertEquals("the saved address must stay in force", before, prefs.values)
        assertEquals("deepseek-chat", store.read().model)
    }

    @Test
    fun aRefusedWriteReturnsNullAndLeavesTheOldValues() {
        store.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val before = prefs.values.toMap()
        prefs.refuseWrites = true
        assertNull(store.save("openai", "https://api.openai.com", "gpt-4o-mini"))
        assertEquals("all three fields move together or not at all", before, prefs.values)
    }

    @Test
    fun forgetClearsEverything() {
        store.save("openai", "https://api.openai.com", "gpt-4o-mini")
        assertTrue(store.hasSaved())
        store.forget()
        assertFalse(store.hasSaved())
        assertEquals("deepseek", store.read().provider)
    }

    /**
     * OCR-F3 #3/#5: `commit()` returns false *after* publishing the values to memory, so a naive
     * save leaves the new address behind while the caller believes nothing changed.
     */
    @Test
    fun aCommitThatPublishedItsValuesIsRolledBack() {
        store.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val before = prefs.values.toMap()

        prefs.failAfterApplying = true
        assertNull(store.save("openai", "https://api.openai.com", "gpt-4o-mini"))
        prefs.failAfterApplying = false

        assertEquals("the previous settings must be restored", before, prefs.values)
        assertEquals("https://api.deepseek.com/v1", store.read().baseUrl)
        assertEquals("deepseek-chat", store.read().model)
    }

    @Test
    fun aRollbackThatAlsoFailsMarksThePairUnusable() {
        // Seed a valid pair directly, then: the first transaction publishes its values and reports
        // failure, and the rollback refuses without applying anything — memory keeps the new address,
        // so no consistent pair exists any more.
        val stubborn = object : dev.pocketagent.secrets.MemoryKeyValueStore() {
            var calls = 0
            override fun putAll(values: Map<String, String>): Boolean {
                calls++
                if (calls == 1) {
                    this.values.putAll(values)
                    return false
                }
                return false
            }
        }
        stubborn.values["provider"] = "deepseek"
        stubborn.values["base_url"] = "https://api.deepseek.com/v1"
        stubborn.values["model"] = "deepseek-chat"
        val stubbornStore = ModelConfigStore(stubborn)

        assertNull(stubbornStore.save("openai", "https://api.openai.com", "gpt-4o-mini"))

        assertTrue("a half-written pair must not be trusted", stubbornStore.read().invalid)
    }
}
