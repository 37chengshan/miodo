package dev.pocketagent.model

import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The address/key pair, in the order it reaches disk, including what a failure leaves behind. */
class ModelSaverTest {

    private class RecordingStore : MemoryKeyValueStore() {
        val writes = ArrayList<String>()

        override fun put(key: String, value: String): Boolean {
            if (!super.put(key, value)) return false
            writes.add(key)
            return true
        }

        override fun putAll(values: Map<String, String>): Boolean {
            if (!super.putAll(values)) return false
            writes.addAll(values.keys)
            return true
        }
    }

    // One store for both, so the order of every write is observable (the app uses two prefs files).
    private val configPrefs = RecordingStore()
    private val secretPrefs = configPrefs
    private val config = ModelConfigStore(configPrefs)
    private val crypto = AesGcmCrypto()
    private val secrets = SecretStore(secretPrefs, crypto)
    private val saver = ModelSaver(config, secrets)

    @Test
    fun theKeyIsStoredBeforeTheAddress() {
        assertEquals(ModelSaveResult.Saved, saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-order"))
        assertEquals(
            listOf("secret." + SecretStore.LLM, ModelConfigStore.KEY_PROVIDER, ModelConfigStore.KEY_BASE_URL, ModelConfigStore.KEY_MODEL),
            configPrefs.writes,
        )
        assertEquals("sk-test-order", secrets.get(SecretStore.LLM))
        assertEquals("https://api.deepseek.com/v1", config.read().baseUrl)
    }

    @Test
    fun anInvalidKeyIsRejectedBeforeAnythingIsWritten() {
        val result = saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-bad\nkey")
        assertTrue(result is ModelSaveResult.Rejected)
        assertEquals(SaveProblem.KeyBadCharacters, (result as ModelSaveResult.Rejected).reason)
        assertTrue(configPrefs.writes.isEmpty())
        assertFalse(config.hasSaved())
    }

    @Test
    fun anInvalidAddressIsRejectedBeforeTheKeyIsWritten() {
        val result = saver.save("deepseek", "ftp://api.deepseek.com", "deepseek-chat", "sk-test-unused")
        assertTrue(result is ModelSaveResult.Rejected)
        assertTrue(configPrefs.writes.isEmpty())
        assertFalse(config.hasSaved())
    }

    @Test
    fun aRefusedKeyWriteLeavesTheAddressAlone() {
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val before = configPrefs.values.toMap()
        secretPrefs.refuseWrites = true
        val result = saver.save("openai", "https://api.openai.com", "gpt-4o-mini", "sk-test-new")
        assertTrue(result is ModelSaveResult.Rejected)
        assertEquals("the address must not move without its key", before, configPrefs.values)
        assertNull(secrets.get(SecretStore.LLM))
    }

    @Test
    fun aRefusedKeyWriteRestoresThePreviousKey() {
        secrets.put(SecretStore.LLM, "sk-test-previous")
        secretPrefs.refuseWrites = true

        val result = saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-new")

        assertTrue(result is ModelSaveResult.Rejected)
        secretPrefs.refuseWrites = false
        assertEquals("the rejected save must not lose the saved key", "sk-test-previous", secrets.get(SecretStore.LLM))
    }

    @Test
    fun aRefusedConfigWriteRestoresThePreviousKey() {
        secrets.put(SecretStore.LLM, "sk-test-previous")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        configPrefs.refuseWrites = true

        val result = saver.save("openai", "https://api.openai.com", "gpt-4o-mini", "sk-test-new")

        assertTrue(result is ModelSaveResult.Rejected)
        configPrefs.refuseWrites = false
        assertEquals("the previous pair must survive", "sk-test-previous", secrets.get(SecretStore.LLM))
        assertEquals("https://api.deepseek.com/v1", config.read().baseUrl)
    }

    /** A blank key means "keep the saved one": a failed config write must not touch the secret at all. */
    @Test
    fun aConfigOnlySaveNeverRollsBackTheKey() {
        secrets.put(SecretStore.LLM, "sk-test-untouched")
        configPrefs.refuseWrites = true

        val result = saver.save("openai", "https://api.openai.com", "gpt-4o-mini", "   ")

        assertTrue(result is ModelSaveResult.Rejected)
        configPrefs.refuseWrites = false
        assertEquals("sk-test-untouched", secrets.get(SecretStore.LLM))
        assertTrue(
            "an untouched key is never deleted",
            configPrefs.values.containsKey("secret." + SecretStore.LLM),
        )
    }

    @Test
    fun aBlankKeyKeepsTheStoredOne() {
        secrets.put(SecretStore.LLM, "sk-test-keep")
        assertEquals(ModelSaveResult.Saved, saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "  "))
        assertEquals("sk-test-keep", secrets.get(SecretStore.LLM))
        assertEquals("deepseek-chat", config.read().model)
    }

    @Test
    fun aSavedPairReadsBackTogether() {
        saver.save("anthropic", "https://api.anthropic.com/v1/messages", "claude-sonnet-4-5", "sk-test-pair")
        val settings = config.read()
        assertEquals("anthropic", settings.provider)
        assertEquals("https://api.anthropic.com", settings.baseUrl)
        assertFalse(settings.invalid)
        assertEquals("sk-test-pair", secrets.get(SecretStore.LLM))
    }

    @Test
    fun aNewOriginWithoutANewKeyIsRejectedAndNothingMoves() {
        saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-ds")
        val before = configPrefs.values.toMap()
        val result = saver.save("custom", "https://proxy.example", "deepseek-chat", null)
        assertEquals(ModelSaveResult.Rejected(SaveProblem.NewAddressNeedsKey), result)
        assertEquals(before, configPrefs.values)
        assertEquals("sk-test-ds", secrets.get(SecretStore.LLM))
    }

    @Test
    fun theSameOriginWithAnotherPathOrModelKeepsTheKey() {
        saver.save("openai", "https://api.openai.com", "gpt-4o-mini", "sk-test-oa")
        assertEquals(ModelSaveResult.Saved, saver.save("custom", "https://api.openai.com/v1/", "gpt-4.1", null))
        assertEquals("sk-test-oa", secrets.get(SecretStore.LLM))
    }

    @Test
    fun aNewOriginWithItsOwnKeyIsFine() {
        saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-ds")
        assertEquals(ModelSaveResult.Saved, saver.save("custom", "https://proxy.example", "m", "sk-test-proxy"))
        assertEquals("sk-test-proxy", secrets.get(SecretStore.LLM))
    }

    @Test
    fun aProbeOnlyGetsTheStoredKeyForItsOwnOrigin() {
        saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-ds")
        assertEquals("sk-test-ds", saver.keyForProbe("deepseek", "api.deepseek.com/v1/chat/completions", null))
        assertNull(saver.keyForProbe("custom", "https://api.deepseek.com.evil.example", null))
        assertNull(saver.keyForProbe("custom", "http://api.deepseek.com", null))
        assertNull(saver.keyForProbe("custom", "https://api.deepseek.com:8443", null))
        assertNull(saver.keyForProbe("custom", "ftp://x", null))
        assertEquals("sk-test-typed", saver.keyForProbe("custom", "https://other.example", " sk-test-typed "))
    }

    /**
     * The origin guard must ask "is there a key entry", not "does it decrypt right now": a key that
     * is momentarily unreadable is still the user's, and would be paired with the new address on the
     * next successful read.
     */
    @Test
    fun anUnreadableStoredKeyStillBlocksMovingToAnotherOrigin() {
        val flaky = FlakyOnceCrypto()
        secrets.put(SecretStore.LLM, "sk-test-flaky")
        val failingStore = SecretStore(secretPrefs, flaky)
        val guard = ModelSaver(config, failingStore)
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")

        // First read fails: get() returns null, but the entry is still there.
        assertNull(failingStore.get(SecretStore.LLM))
        assertEquals(dev.pocketagent.secrets.SecretState.Unreadable, failingStore.state(SecretStore.LLM))

        val result = guard.save("openai", "https://api.openai.com", "gpt-4o-mini", null)

        assertEquals(ModelSaveResult.Rejected(SaveProblem.NewAddressNeedsKey), result)
        assertEquals("the address must not move", "https://api.deepseek.com/v1", config.read().baseUrl)
        // And once the keystore recovers, the key is still the one saved for the old origin.
        assertEquals("sk-test-flaky", secrets.get(SecretStore.LLM))
    }

    @Test
    fun aSameOriginMoveNeedsNoNewKey() {
        secrets.put(SecretStore.LLM, "sk-test-same-origin")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")

        val result = saver.save("deepseek", "https://api.deepseek.com/v1/chat/completions", "deepseek-reasoner", null)

        assertEquals(ModelSaveResult.Saved, result)
        assertEquals("sk-test-same-origin", secrets.get(SecretStore.LLM))
        assertEquals("deepseek-reasoner", config.read().model)
    }

    @Test
    fun movingToAnotherOriginWithANewKeyIsAllowed() {
        secrets.put(SecretStore.LLM, "sk-test-old-origin")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")

        assertEquals(
            ModelSaveResult.Saved,
            saver.save("openai", "https://api.openai.com", "gpt-4o-mini", "sk-test-new-origin"),
        )
        assertEquals("sk-test-new-origin", secrets.get(SecretStore.LLM))
        assertEquals("https://api.openai.com/v1", config.read().baseUrl)
    }

    @Test
    fun keyForProbeOnlySharesTheStoredKeyWithItsOwnOrigin() {
        secrets.put(SecretStore.LLM, "sk-test-probe")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")

        assertEquals("sk-test-probe", saver.keyForProbe("deepseek", "https://api.deepseek.com/v1", null))
        assertNull(saver.keyForProbe("openai", "https://api.openai.com", null))
        assertEquals("sk-test-typed", saver.keyForProbe("openai", "https://api.openai.com", "sk-test-typed"))
        assertNull(saver.keyForProbe("deepseek", "ftp://nope", null))
    }

    /** Fails decryption once, then works: a keystore hiccup, not a lost key. */
    /**
     * The keystore of the same key that wrote the entry, but busy for now: every read fails with a
     * transient error until [down] is cleared. (It once had its own AES key, which made the entry
     * dead for good rather than unreadable this minute.)
     */
    private inner class FlakyOnceCrypto : dev.pocketagent.secrets.SecretCrypto {
        var down = true

        override fun encrypt(plain: ByteArray): dev.pocketagent.secrets.CipherBlob = crypto.encrypt(plain)

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
            if (down) throw java.security.InvalidKeyException("keystore busy")
            return crypto.decrypt(iv, ciphertext)
        }
    }

    /**
     * OCR-F3 repro: key A is saved but *temporarily unreadable*; the user saves key B and the config
     * write fails. The old code removed the entry, losing A forever. The ciphertext of A must survive.
     */
    @Test
    fun aFailedConfigSaveKeepsTheCiphertextOfAnUnreadableKey() {
        val flaky = FlakyOnceCrypto()
        secrets.put(SecretStore.LLM, "sk-test-key-A")
        val flakyStore = SecretStore(secretPrefs, flaky)
        val saverOnFlaky = ModelSaver(config, flakyStore)
        val ciphertextOfA = secretPrefs.values.getValue("secret." + SecretStore.LLM)

        configPrefs.failAfterApplying = true
        val result = saverOnFlaky.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-key-B")
        configPrefs.failAfterApplying = false

        assertTrue(result is ModelSaveResult.Rejected)
        assertEquals(
            "key A must be byte-for-byte what it was",
            ciphertextOfA,
            secretPrefs.values.getValue("secret." + SecretStore.LLM),
        )
        assertEquals("sk-test-key-A", secrets.get(SecretStore.LLM))
    }

    @Test
    fun anUnreadableStoredKeyIsNeverReplacedBlindly() {
        val flaky = FlakyOnceCrypto()
        secrets.put(SecretStore.LLM, "sk-test-original")
        val ciphertext = secretPrefs.values.getValue("secret." + SecretStore.LLM)
        val saverOnFlaky = ModelSaver(config, SecretStore(secretPrefs, flaky))

        val result = saverOnFlaky.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-replacement")

        assertEquals(ModelSaveResult.Rejected(SaveProblem.KeyNotSaved), result)
        assertEquals("the unreadable entry is left alone", ciphertext, secretPrefs.values.getValue("secret." + SecretStore.LLM))
        assertEquals("sk-test-original", secrets.get(SecretStore.LLM))
    }

    /** A record that is dead for good (here: a different keystore key, as after a restore to a new phone) can be replaced. */
    @Test
    fun aPermanentlyDeadKeyCanBeReplaced() {
        secrets.put(SecretStore.LLM, "sk-test-original")
        val onNewPhone = SecretStore(secretPrefs, AesGcmCrypto())
        val result = ModelSaver(config, onNewPhone).save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-replacement")
        assertEquals(ModelSaveResult.Saved, result)
        assertEquals("sk-test-replacement", onNewPhone.get(SecretStore.LLM))
    }

    /** A refused commit that already changed memory must not leave the old key on the new address. */
    @Test
    fun aCommitThatChangedMemoryIsRolledBack() {
        secrets.put(SecretStore.LLM, "sk-test-key-A")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")

        configPrefs.failAfterApplying = true
        val result = saver.save("openai", "https://api.openai.com", "gpt-4o-mini", "sk-test-key-B")
        configPrefs.failAfterApplying = false

        assertTrue(result is ModelSaveResult.Rejected)
        assertEquals("sk-test-key-A", secrets.get(SecretStore.LLM))
        assertEquals("https://api.deepseek.com/v1", config.read().baseUrl)
        assertEquals("deepseek-chat", config.read().model)
        assertFalse(config.read().invalid)
    }

    /**
     * Separate stores (the real app has two prefs files): the key write succeeds, the configuration
     * write fails after publishing its values. The key must go back to the ciphertext it had.
     */
    @Test
    fun aFailedConfigWriteRestoresTheCiphertextWhenTheStoresAreSeparate() {
        val secretsPrefs = MemoryKeyValueStore()
        val secretsStore = SecretStore(secretsPrefs, AesGcmCrypto())
        val configPrefs = ModelConfigStorePrefs()
        val configOnly = ModelConfigStore(configPrefs)
        val saver = ModelSaver(configOnly, secretsStore)
        secretsStore.put(SecretStore.LLM, "sk-test-key-A")
        configOnly.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val ciphertextOfA = secretsPrefs.values.getValue("secret." + SecretStore.LLM)

        configPrefs.failConfig = true
        val result = saver.save("openai", "https://api.openai.com", "gpt-4o-mini", "sk-test-key-B")
        configPrefs.failConfig = false

        assertTrue(result is ModelSaveResult.Rejected)
        assertEquals(ciphertextOfA, secretsPrefs.values.getValue("secret." + SecretStore.LLM))
        assertEquals("sk-test-key-A", secretsStore.get(SecretStore.LLM))
    }

    private class ModelConfigStorePrefs : MemoryKeyValueStore() {
        @Volatile
        var failConfig = false

        override fun putAll(values: Map<String, String>): Boolean {
            if (!failConfig) return super.putAll(values)
            this.values.putAll(values)
            return false
        }
    }
}
