package dev.pocketagent.model

import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * P0-1: a stored key may only travel to the origin it was saved with.
 *
 * Both halves are the same rule seen from two sides. The page must not be able to *move* an account to another host and
 * have the existing credential sent there (found by review, `ModelSettings.kt:748-760` saves the address alone); and a
 * request must never be assembled from an address and a credential read at two different moments, because a concurrent
 * edit can then pair origin A with the key saved for B.
 */
class AccountOriginBindingTest {

    private val servers = ArrayList<MockWebServer>()
    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)
    private val seq = AtomicInteger()

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.shutdown() } }
    }

    private fun start(dispatcher: Dispatcher? = null): MockWebServer {
        val server = MockWebServer()
        if (dispatcher != null) server.dispatcher = dispatcher
        server.start()
        servers += server
        return server
    }

    private fun url(server: MockWebServer) = server.url("/").toString().trimEnd('/')

    private fun controller() = ModelSettingsController(
        store = store,
        probe = ModelProbe(OkHttpClient.Builder().retryOnConnectionFailure(false).callTimeout(32, TimeUnit.SECONDS).build()),
        newId = { "acc-" + seq.incrementAndGet() },
        clock = { 1_000_000L },
    )

    private fun modelList(vararg ids: String) = MockResponse().setResponseCode(200).setBody(
        JSONObject().apply {
            put("data", org.json.JSONArray().also { array -> ids.forEach { array.put(JSONObject().put("id", it)) } })
        }.toString(),
    )

    /** An account on [server] with its own key, already fetched once. */
    private fun accountOn(server: MockWebServer, key: String = "sk-origin-a"): ProviderAccount = runBlocking {
        server.enqueue(modelList("m-one"))
        val account = controller().addAccount("custom", baseUrl = url(server), key = key, model = "m-one").getOrThrow()
        server.takeRequest(10, TimeUnit.SECONDS)
        account
    }

    // ---------------------------------------------------------------- the page's edit

    @Test
    fun movingAnAccountToAnotherOriginIsRefusedWithoutANewKey() = runBlocking {
        val a = start()
        val b = start()
        val account = accountOn(a)

        // The page's own call: change the address, no key (the form shows "a key is stored", so it sends none).
        val problem = controller().updateAccount(account.id, baseUrl = url(b))

        // The page's existing "a key is required here" line is what the owner sees; the stored key is not touched.
        assertEquals("the save is refused, not silently carried over", ModelSettingsProblem.KeyEmpty, problem)
        val after = store.read().account(account.id)!!
        assertEquals("the address did not move", account.baseUrl, after.baseUrl)
        assertEquals("and the key is still saved for that address", "sk-origin-a", secrets.get(after.keySlot))
        assertEquals("no request was sent to the new origin", 0, b.requestCount)
    }

    @Test
    fun aDifferentSchemeOrPortCountsAsADifferentOriginToo() = runBlocking {
        // Not just the host: http→https and :8080→:9090 are the same mistake (the key goes somewhere it was not typed
        // for), and the existing ModelSaver already treats them that way.
        val a = start()
        val account = accountOn(a)
        assertEquals(
            "a port change",
            ModelSettingsProblem.KeyEmpty,
            controller().updateAccount(account.id, baseUrl = "http://127.0.0.1:${a.port + 1}/v1"),
        )
        assertTrue("the account is untouched", store.read().account(account.id)!!.baseUrl == account.baseUrl)
    }

    @Test
    fun movingAnAccountWithANewKeyInTheSameEditIsAllowed() = runBlocking {
        val a = start()
        val b = start()
        b.enqueue(modelList("m-b"))
        val account = accountOn(a)

        val problem = controller().updateAccount(account.id, baseUrl = url(b), key = "sk-for-b")

        assertNull("a new key in the same edit is the owner's consent", problem)
        val after = store.read().account(account.id)!!
        assertEquals(url(b) + "/v1", after.baseUrl)
        assertEquals("the new key is the one that will be sent", "sk-for-b", secrets.get(after.keySlot))
        val sent = b.takeRequest(10, TimeUnit.SECONDS)!!
        assertEquals("and only that key reached the new origin", "Bearer sk-for-b", sent.getHeader("Authorization"))
    }

    @Test
    fun changingOnlyThePathOnTheSameOriginKeepsTheKey() = runBlocking {
        // A gateway moved from /v1 to /v2 is the owner's own server; refusing that would make the page unusable.
        val a = start()
        a.enqueue(modelList("m-two"))
        val account = accountOn(a)

        val problem = controller().updateAccount(account.id, baseUrl = url(a) + "/v2")

        assertNull(problem)
        assertEquals("sk-origin-a", secrets.get(store.read().account(account.id)!!.keySlot))
        val sent = a.takeRequest(10, TimeUnit.SECONDS)!!
        assertTrue("the path really moved", sent.path!!.startsWith("/v2/"))
        assertEquals("and the same key was sent to the same origin", "Bearer sk-origin-a", sent.getHeader("Authorization"))
    }

    @Test
    fun anAccountWithNoStoredKeyMayMoveFreely() = runBlocking {
        // Nothing to leak: a local server, or one whose key was never entered.
        val a = start()
        val b = start()
        b.enqueue(modelList("m-b"))
        a.enqueue(modelList("m-a"))
        val account = controller().addAccount("ollama", baseUrl = url(a)).getOrThrow()
        a.takeRequest(10, TimeUnit.SECONDS)

        assertNull(controller().updateAccount(account.id, baseUrl = url(b)))
        assertEquals(url(b) + "/v1", store.read().account(account.id)!!.baseUrl)
        assertEquals("no credential exists, so nothing can leak", null, secrets.get(account.keySlot))
    }

    @Test
    fun movingWithABlankKeyClearsTheSlotInsteadOfCarryingIt() = runBlocking {
        // The other allowed answer: the edit clears the credential as it moves, so the account becomes needs-key
        // rather than taking the stored key along. Nothing is sent, and the page can ask for a key for the new host.
        val a = start()
        val b = start()
        val account = accountOn(a)

        val problem = controller().updateAccount(account.id, baseUrl = url(b), key = "")

        assertNull(problem)
        val after = store.read().account(account.id)!!
        assertEquals(url(b) + "/v1", after.baseUrl)
        assertNull("the old key was cleared, not carried", secrets.get(after.keySlot))
        assertEquals("and no request went out without a key", 0, b.requestCount)
    }

    // ---------------------------------------------------------------- the race

    @Test
    fun aPairIsNeverBuiltFromAnAddressAndAKeyFromDifferentWrites() = runBlocking {
        // The review's second half, made observable: the writer changes the key, then pauses before writing the new
        // address. A reader of "account + own credential" must not be able to see the old address with the new key —
        // that is the pair that would send B's credential to A. The store's lock is what excludes the reader until
        // both writes are done; without it this test sees the mixed pair and fails.
        val gated = GatedKeyValueStore()
        val localSecrets = SecretStore(gated, AesGcmCrypto())
        val localStore = ProviderSettingsStore(gated, localSecrets)
        val a = start()
        val b = start()
        val llm = ModelSettingsController(store = localStore, newId = { "acc" })
        a.enqueue(modelList("m"))
        val account = llm.addAccount("custom", baseUrl = url(a), key = "sk-a", model = "m").getOrThrow()
        a.takeRequest(10, TimeUnit.SECONDS)

        val keyWritten = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        gated.afterSecretWrite = {
            keyWritten.countDown()
            releaseWriter.await(10, TimeUnit.SECONDS)
        }
        val observed = AtomicReference<AccountPair?>(null)
        val writer = kotlin.concurrent.thread {
            runBlocking { localStore.saveAccount(account.copy(baseUrl = url(b) + "/v1"), "sk-b") }
        }
        assertTrue("the writer reached the credential write", keyWritten.await(10, TimeUnit.SECONDS))
        val reader = kotlin.concurrent.thread { observed.set(localStore.pair(account.id)) }
        // The reader has had time to ask; the writer is still paused between key and address.
        Thread.sleep(150)
        releaseWriter.countDown()
        writer.join(10_000)
        reader.join(10_000)

        val pair = observed.get()!!
        assertEquals("the pair is the new address", url(b) + "/v1", pair.account.baseUrl)
        assertEquals(
            "with the key that was written for it, never the old address plus the new key",
            "sk-b",
            (pair.key as SecretState.Readable).value,
        )
    }

    @Test
    fun aFrozenRunBindingStopsResolvingOnceItsOriginMoved() = runBlocking {
        // A run freezes the address and protocol; the credential is read at the moment of use. After A→B with a new
        // key, an old binding must resolve to nothing rather than reading B's key for A's address.
        val a = start()
        val b = start()
        b.enqueue(modelList("m-b"))
        val account = accountOn(a)
        controller().setMainModel(account.id, "m-one")
        val snapshots = ModelSnapshots(store, secrets)

        val frozen = snapshots.snapshot().main as RoleBinding.Ready
        assertEquals("sk-origin-a", snapshots.credentialOf(frozen)?.value)

        assertNull(controller().updateAccount(account.id, baseUrl = url(b), key = "sk-for-b"))
        b.takeRequest(10, TimeUnit.SECONDS)

        assertNull(
            "an old binding must not read the key typed for the new origin",
            snapshots.credentialOf(frozen),
        )
        val fresh = snapshots.snapshot().main as RoleBinding.Ready
        assertEquals("the new snapshot names the new address", url(b) + "/v1", fresh.baseUrl)
        assertEquals("and its own key", "sk-for-b", snapshots.credentialOf(fresh)?.value)
    }

    @Test(timeout = 60_000)
    fun aFetchIssuedAfterAConfigChangeIsNotSwallowedByTheOldFlight() = runBlocking {
        // Review P2: a fetch called after the address/key change joined the old flight keyed only by account id,
        // returned its "idle", sent nothing to the new origin, and the old answer later masked itself as stale.
        val a = start()
        val account = accountOn(a)
        val llm = controller()
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        a.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                release.await(10, TimeUnit.SECONDS)
                return modelList("old-a")
            }
        }
        val oldFlight = kotlin.concurrent.thread { runBlocking { llm.fetchModels(account.id) } }
        assertTrue("the old fetch reached the old origin", arrived.await(10, TimeUnit.SECONDS))

        val b = start()
        b.enqueue(modelList("new-b"))
        assertNull(llm.updateAccount(account.id, baseUrl = url(b), key = "sk-b"))

        assertEquals("the new configuration made its own request", 1, b.requestCount)
        assertEquals(
            "and the page holds its answer (m-one was typed at add, so it survives as a typed entry)",
            "new-b",
            llm.state.value.account(account.id)!!.models!!.first().id,
        )
        assertTrue(
            "the column is not left on the old flight's word: ${llm.state.value.fetch(account.id)}",
            llm.state.value.fetch(account.id) is ModelFetch.Ok,
        )

        release.countDown()
        oldFlight.join(15_000)
        // The old answer arrived last; it must not replace the new one, and its model must not appear at all.
        val after = llm.state.value.account(account.id)!!
        assertEquals("new-b", after.models!!.first().id)
        assertFalse("the old origin's list did not land", after.knownModels.contains("old-a"))
        assertTrue(
            "the old flight's stale answer did not overwrite the new one: ${llm.state.value.fetch(account.id)}",
            llm.state.value.fetch(account.id) is ModelFetch.Ok,
        )
    }

    @Test
    fun aFetchForAStalePairIsDroppedRatherThanPublished() = runBlocking {
        // The same race, asserted on the *store*: a list that arrives for an account whose address changed while the
        // request was in flight describes a service the owner no longer points at.
        val a = start()
        val b = start()
        val gate = java.util.concurrent.CountDownLatch(1)
        val arrived = java.util.concurrent.CountDownLatch(1)
        a.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                gate.await()
                return modelList("stale-from-a")
            }
        }
        val account = controller().addAccount("custom", baseUrl = url(a), key = "sk-a", model = "m").getOrThrow()
        // The add's own fetch is the held one; a second fetch will queue behind it.
        arrived.await(10, TimeUnit.SECONDS)
        val before = store.read().account(account.id)!!.baseUrl

        store.write(store.read().let { state ->
            state.copy(accounts = state.accounts.map { if (it.id == account.id) it.copy(baseUrl = url(b) + "/v1") else it })
        })
        gate.countDown()
        Thread.sleep(300)

        val after = store.read().account(account.id)!!
        assertNotEquals(before, after.baseUrl)
        assertFalse(
            "the answer for the old address did not land on the new one",
            after.models?.any { it.id == "stale-from-a" } == true,
        )
    }
}

/**
 * A [MemoryKeyValueStore] that lets a test pause right after a secret's ciphertext landed — the open window between
 * the credential write and the state write that [ProviderSettingsStore.saveAccount] must hide from readers.
 */
private class GatedKeyValueStore : MemoryKeyValueStore() {
    @Volatile
    var afterSecretWrite: (() -> Unit)? = null

    override fun put(key: String, value: String): Boolean {
        val stored = super.put(key, value)
        if (key.startsWith("secret.")) {
            val hook = afterSecretWrite
            if (hook != null) {
                afterSecretWrite = null
                hook()
            }
        }
        return stored
    }
}
