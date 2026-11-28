package dev.pocketagent.model

import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2: the settings store writes a state and its version in one `putAll`, honours the store's boolean, and never lets
 * an account edit leave the key and the address out of step.
 *
 * The failure modes are the device's, not a hypothetical: `SharedPreferences.commit(false)` can update the in-memory
 * map and fail the disk write, and a state write refused after the credential landed used to keep the new key on the
 * old address — the pair the owner never approved.
 */
class ProviderSettingsWriteTest {

    private fun secretStore(kv: KeyValueStore) = SecretStore(kv, AesGcmCrypto())

    @Test
    fun theStateAndItsVersionLandInOnePutAll() {
        val kv = RecordingKeyValueStore()
        val store = ProviderSettingsStore(kv, secretStore(kv))
        val account = ProviderAccount("a", "custom", "A", ApiFlavor.OpenAi, "https://a.example/v1", configEpoch = 1)

        assertTrue(store.write(ModelSettingsState(accounts = listOf(account), roles = RoleChoices(main = ModelRef("a", "m")))))

        val batch = kv.batches.single()
        assertEquals(
            "one transaction, both fields",
            setOf("provider_settings_v1", "provider_settings_version"),
            batch.keys,
        )
        assertEquals(listOf(account.id), store.read().accounts.map { it.id })
        assertEquals(1L, store.version())
    }

    @Test
    fun aRefusedWriteLeavesNeitherANewStateNorANewVersion() {
        val kv = MemoryKeyValueStore()
        val store = ProviderSettingsStore(kv, secretStore(kv))
        val before = ModelSettingsState(accounts = listOf(ProviderAccount("a", "custom", "A", ApiFlavor.OpenAi, "https://a.example/v1")))
        assertTrue(store.write(before))
        val version = store.version()

        // commit(false) as SharedPreferences really behaves: the in-memory map is updated, the disk write failed.
        kv.failAfterApplying = true
        val changed = before.copy(accounts = before.accounts.map { it.copy(baseUrl = "https://b.example/v1") })
        assertFalse("the store did not report success", store.write(changed))

        assertEquals("no new version was minted", version, store.version())
        assertEquals("and the previous state is what a reader sees", before, store.read())
    }

    @Test
    fun anEditWhoseStateWriteFailsRestoresTheKeyAndSaysNotSaved() = runBlocking {
        val kv = FailingPutAllStore()
        val secrets = secretStore(kv)
        val store = ProviderSettingsStore(kv, secrets)
        val controller = ModelSettingsController(store = store, newId = { "a" })
        val account = addAccount(controller, store)

        val version = store.version()
        kv.refusePutAll = true
        val problem = controller.updateAccount(account.id, baseUrl = "https://b.example/v1", key = "sk-for-b")
        kv.refusePutAll = false

        assertEquals("the save says it did not land", ModelSettingsProblem.NotSaved, problem)
        assertEquals("the new key was rolled back", "sk-origin-a", secrets.get(account.keySlot))
        val after = store.read().account(account.id)!!
        assertEquals("the address did not move", account.baseUrl, after.baseUrl)
        assertEquals("and no version was minted", version, store.version())
    }

    @Test
    fun aNewAccountWhoseStateWriteFailsLeavesNoKeyBehind() = runBlocking {
        val kv = FailingPutAllStore()
        val secrets = secretStore(kv)
        val store = ProviderSettingsStore(kv, secrets)
        val controller = ModelSettingsController(store = store, newId = { "a" })
        kv.refusePutAll = true

        val result = controller.addAccount("custom", baseUrl = "https://a.example/v1", key = "sk-new", model = "m")
        kv.refusePutAll = false

        val refusal = result.exceptionOrNull() as? ModelSettingsRefusal
        assertEquals(ModelSettingsProblem.NotSaved, refusal?.problem)
        assertTrue("no half-created account", store.read().accounts.isEmpty())
        assertNull("and no orphaned key either", secrets.get("llm.profile.a"))
        assertEquals(0L, store.version())
    }

    @Test
    fun aRefusedDeleteOfTheCredentialIsRetriedOnTheNextStoreOpen() = runBlocking {
        // Review risk route D: the row is gone, but the device refused to remove its ciphertext. It must be recorded
        // and retried rather than left behind forever.
        val kv = RefusingRemoveStore()
        val secrets = secretStore(kv)
        val store = ProviderSettingsStore(kv, secrets)
        val controller = ModelSettingsController(store = store, newId = { "a" })
        val account = addAccount(controller, store)
        val oldSlot = account.keySlot

        kv.refuseRemove = true
        assertTrue("the row is gone", controller.removeAccount(account.id))
        assertTrue("the ciphertext survived the refused delete", secrets.state(oldSlot) is SecretState.Readable)

        kv.refuseRemove = false
        ProviderSettingsStore(kv, secrets) // opening the store retries the recorded orphan
        assertEquals("the old ciphertext is gone after the retry", SecretState.Absent, secrets.state(oldSlot))
    }

    @Test
    fun aRefusedOrphanRecordIsRetriedByTheNextRead() = runBlocking {
        // The optional R6 case: the credential delete failed, and the durable orphan record write also failed.
        // The slot must stay in the in-memory retry set, and the next read must clean the ciphertext once writes work.
        val kv = RefusingRemoveStore()
        val secrets = secretStore(kv)
        val store = ProviderSettingsStore(kv, secrets)
        val controller = ModelSettingsController(store = store, newId = { "a" })
        val account = addAccount(controller, store)
        val oldSlot = account.keySlot

        kv.refuseRemove = true
        kv.refuseOrphanRecord = true
        assertTrue("the row is gone", controller.removeAccount(account.id))
        assertTrue("the ciphertext is still there", secrets.state(oldSlot) is SecretState.Readable)

        kv.refuseRemove = false
        kv.refuseOrphanRecord = false
        store.read() // triggers the pending-orphan retry
        assertEquals("the retry removed it", SecretState.Absent, secrets.state(oldSlot))
    }

    @Test
    fun aRefusedKeyClearIsNotReportedAsCleared() = runBlocking {
        // The only key write path is saveAccount's generation staging. SecretStore.remove returns the device's
        // answer, and a refused clear must not claim the old slot is gone (review P0-1b). The old `putKey` shortcut,
        // which wrote the current slot without a generation, is gone so it cannot be reintroduced.
        val kv = MemoryKeyValueStore()
        val secrets = secretStore(kv)
        val store = ProviderSettingsStore(kv, secrets)
        val controller = ModelSettingsController(store = store, newId = { "a" })
        val account = addAccount(controller, store)

        kv.refuseWrites = true
        assertEquals(ModelSettingsProblem.KeyNotSaved, controller.setKey(account.id, ""))
        kv.refuseWrites = false
        assertEquals("the ciphertext is still the one a request would send", "sk-origin-a", secrets.get(account.keySlot))
        assertEquals("and the committed generation did not move", 0L, store.read().account(account.id)!!.credentialGeneration)
    }

    /** An account on a fake origin, added through the page's controller with its own key. */
    private suspend fun addAccount(controller: ModelSettingsController, store: ProviderSettingsStore): ProviderAccount {
        val server = okhttp3.mockwebserver.MockWebServer().also { it.start() }
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"data":[{"id":"m-one"}]}"""),
            )
            return controller.addAccount("custom", baseUrl = server.url("/").toString().trimEnd('/'), key = "sk-origin-a", model = "m-one")
                .getOrThrow()
        } finally {
            // The list fetch is the only request; the account and its key are what this test keeps.
            runCatching { server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) }
            server.shutdown()
        }
    }

    /** Delegates every write; `putAll` can be made to apply and then report failure, as `commit(false)` does. */
    private class FailingPutAllStore(val inner: MemoryKeyValueStore = MemoryKeyValueStore()) : KeyValueStore by inner {
        @Volatile
        var refusePutAll = false

        override fun putAll(values: Map<String, String>): Boolean {
            val applied = inner.putAll(values)
            return if (refusePutAll) false else applied
        }
    }

    private class RecordingKeyValueStore(val inner: MemoryKeyValueStore = MemoryKeyValueStore()) : KeyValueStore by inner {
        val batches = ArrayList<Map<String, String>>()

        override fun putAll(values: Map<String, String>): Boolean {
            batches += values
            return inner.putAll(values)
        }
    }

    /** Delegates every operation; [remove] can be made to report the device's refusal. */
    private class RefusingRemoveStore(val inner: MemoryKeyValueStore = MemoryKeyValueStore()) : KeyValueStore by inner {
        @Volatile
        var refuseRemove = false
        @Volatile
        var refuseOrphanRecord = false

        override fun remove(key: String): Boolean = if (refuseRemove) false else inner.remove(key)

        override fun put(key: String, value: String): Boolean =
            if (refuseOrphanRecord && key == "provider_settings_orphan_slots") false else inner.put(key, value)
    }
}
