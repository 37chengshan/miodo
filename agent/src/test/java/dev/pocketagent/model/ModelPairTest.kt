package dev.pocketagent.model

import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The planner reads settings and the key as one [ModelPair]; the settings page writes them under
 * the same lock. This test makes the race wide (every store call sleeps) and checks that a reader
 * never observes the new address with the previous key.
 */
class ModelPairTest {

    private class SlowStore : MemoryKeyValueStore() {
        @Volatile
        var delayMs = 0L

        override fun put(key: String, value: String): Boolean {
            pause()
            return super.put(key, value)
        }

        override fun get(key: String): String? {
            pause()
            return super.get(key)
        }

        private fun pause() {
            val delay = delayMs
            if (delay > 0) Thread.sleep(delay)
        }
    }

    private val store = SlowStore()
    private val configPrefs = store
    private val secretPrefs = store
    private val config = ModelConfigStore(store)
    private val secrets = SecretStore(store, AesGcmCrypto())
    private val saver = ModelSaver(config, secrets)

    @Test
    fun aReaderNeverSeesTheNewAddressWithTheOldKey() {
        saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-AAA")
        store.delayMs = 2

        val stop = AtomicBoolean(false)
        val reads = AtomicInteger()
        val torn = ConcurrentLinkedQueue<String>()
        val reader = Thread {
            while (!stop.get()) {
                val pair = ModelPair.read(config, secrets) ?: continue
                reads.incrementAndGet()
                val expected = when (pair.settings.provider) {
                    "deepseek" -> "sk-test-AAA"
                    "openai" -> "sk-test-BBB"
                    else -> "?"
                }
                if (pair.key.value != expected) torn.add("${pair.settings.provider} + ${pair.key}")
            }
        }
        reader.start()
        repeat(20) {
            saver.save("openai", "https://api.openai.com", "gpt-4o-mini", "sk-test-BBB")
            saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-AAA")
        }
        stop.set(true)
        reader.join(5_000)
        store.delayMs = 0

        assertTrue("the reader must have run during the writes", reads.get() > 0)
        assertTrue("torn pairs: $torn", torn.isEmpty())
    }

    @Test
    fun noKeyMeansNoPair() {
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        assertNull(ModelPair.read(config, secrets))
    }

    @Test
    fun thePairNeverPrintsItsKey() {
        saver.save("deepseek", "https://api.deepseek.com", "deepseek-chat", "sk-test-hidden")
        val pair = ModelPair.read(config, secrets)!!
        assertFalse(pair.toString().contains("sk-test-hidden"))
        assertTrue(pair.toString().contains("deepseek-chat"))
    }

    /** A present but unusable address must fail closed: the key never goes to a provider default. */
    @Test
    fun anUnusableStoredAddressNeedsRepair() {
        configPrefs.put(ModelConfigStore.KEY_BASE_URL, "ftp://nope")
        secrets.put(SecretStore.LLM, "sk-test-would-leak")
        assertEquals(ModelPairState.NeedsRepair, ModelPair.state(config, secrets))
        assertNull(ModelPair.read(config, secrets))
    }

    @Test
    fun anUnreadableStoredKeyNeedsRepair() {
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        secrets.put(SecretStore.LLM, "sk-test-temporarily-unreadable")
        val unreadable = SecretStore(secretPrefs, AesGcmCrypto())
        assertEquals(ModelPairState.NeedsRepair, ModelPair.state(config, unreadable))
        assertNull(ModelPair.read(config, unreadable))
    }

    @Test
    fun anUnsetAddressIsReadyWithTheDefault() {
        secrets.put(SecretStore.LLM, "sk-test-ready")
        val state = ModelPair.state(config, secrets)
        assertTrue(state is ModelPairState.Ready)
        assertEquals("https://api.deepseek.com/v1", (state as ModelPairState.Ready).pair.settings.baseUrl)
    }
}
