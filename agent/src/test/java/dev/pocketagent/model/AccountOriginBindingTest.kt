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
    fun changingOnlyThePathAsksForTheKeyToo() = runBlocking {
        // Review risk route B: one host can route /team-a/v1 and /team-b/v1 to different upstreams, so a path edit
        // moves the credential just like a host edit.
        val a = start()
        val account = accountOn(a)

        val problem = controller().updateAccount(account.id, baseUrl = url(a) + "/v2")

        assertEquals(ModelSettingsProblem.KeyEmpty, problem)
        assertEquals("the path did not move", account.baseUrl, store.read().account(account.id)!!.baseUrl)
        assertEquals("and the old key is still stored for that path", "sk-origin-a", secrets.get(account.keySlot))
        assertEquals("nothing was sent to the new path", 1, a.requestCount)
    }

    @Test
    fun changingThePathWithANewKeyInTheSameSaveIsAllowed() = runBlocking {
        val a = start()
        a.enqueue(modelList("m-two"))
        val account = accountOn(a)

        val problem = controller().updateAccount(account.id, baseUrl = url(a) + "/v2", key = "sk-for-v2")

        assertNull(problem)
        val sent = a.takeRequest(10, TimeUnit.SECONDS)!!
        assertTrue("the path really moved", sent.path!!.startsWith("/v2/"))
        assertEquals("and the new key is what was sent", "Bearer sk-for-v2", sent.getHeader("Authorization"))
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
    fun aNoKeyProviderSendsAStoredKeyAndAPathMoveAsksForIt() = runBlocking {
        // P1-5: needsKey false means "a key is optional", not "a stored key is ignored". A reverse-proxied Ollama
        // with a key must send it; moving its path then needs a key like any other credential move.
        val a = start()
        a.enqueue(modelList("llama3.1"))
        val llm = controller()
        val account = llm.addAccount("ollama", baseUrl = url(a), key = "proxy-key", model = "llama3.1").getOrThrow()
        assertEquals("the local provider sent its stored key", "Bearer proxy-key", a.takeRequest(10, TimeUnit.SECONDS)?.getHeader("Authorization"))
        assertEquals("proxy-key", llm.dispatchTarget(account.id)!!.key)
        assertEquals(
            "a snapshot binding names the stored slot, not no slot",
            "proxy-key",
            store.credentialFor(account.id, account.wireId, account.baseUrl, account.keySlot)?.value,
        )

        val moved = llm.updateAccount(account.id, baseUrl = url(a) + "/v2")
        assertEquals("the path move asks for a key", ModelSettingsProblem.KeyEmpty, moved)
        assertEquals("the old key is still stored", "proxy-key", secrets.get(account.keySlot))
    }

    @Test
    fun aNoKeyProviderWithNoStoredKeyMovesFreely() = runBlocking {
        val a = start()
        val b = start()
        b.enqueue(modelList("m-b"))
        a.enqueue(modelList("m-a"))
        val account = controller().addAccount("ollama", baseUrl = url(a)).getOrThrow()
        a.takeRequest(10, TimeUnit.SECONDS)

        assertNull("nothing to leak", controller().updateAccount(account.id, baseUrl = url(b)))
        assertEquals(url(b) + "/v1", store.read().account(account.id)!!.baseUrl)
    }

    @Test
    fun aKeyBearingAccountCannotBeSavedOnPublicPlainHttp() = runBlocking {
        // Review risk route A: addAccount auto-fetches, so accepting this pair would put the key on a clear-text wire.
        val refused = controller().addAccount(
            "custom", baseUrl = "http://api.example.com/v1", key = "sk-plain", model = "m",
        )
        assertTrue("the save is refused before any request", refused.isFailure)
        assertEquals(
            ModelSettingsProblem.BadAddress,
            (refused.exceptionOrNull() as? ModelSettingsRefusal)?.problem,
        )
        assertTrue("no half-created account", store.read().accounts.isEmpty())
    }

    @Test
    fun aKeyedFetchOnPublicPlainHttpIsRefusedWithoutARequest() = runBlocking {
        val account = ProviderAccount(
            id = "plain", providerId = ProviderCatalog.custom.id, name = "plain", flavor = ApiFlavor.OpenAi,
            baseUrl = "http://api.example.com/v1", models = listOf(CachedModel("m")),
        )
        store.write(ModelSettingsState(accounts = listOf(account)))
        secrets.put(account.keySlot, "sk-plain")

        val fetch = controller().fetchModels(account.id)

        assertTrue("the fetch failed at the guard: $fetch", fetch is ModelFetch.Failed)
        // The guard's own answer, not a DNS/TLS/network classification: no request was attempted.
        assertEquals(ProbeFailure.Unexpected(0), (fetch as ModelFetch.Failed).cause)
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
        // Review P0-1b: `forApp` builds a new store on every call, and the old lock was per instance. The writer and
        // the reader here are **different store instances** over one backing store. The writer pauses after staging
        // the new credential but before committing the address; the reader must not complete with the old address
        // plus the new key (it is excluded until the commit, and the committed generation is what it reads).
        val gated = GatedKeyValueStore()
        val localSecrets = SecretStore(gated, AesGcmCrypto())
        val writerStore = ProviderSettingsStore(gated, localSecrets)
        val readerStore = ProviderSettingsStore(gated, localSecrets)
        val a = start()
        val b = start()
        val llm = ModelSettingsController(store = writerStore, newId = { "acc" })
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
            runBlocking { writerStore.saveAccount(account.copy(baseUrl = url(b) + "/v1"), "sk-b") }
        }
        assertTrue("the writer reached the credential write", keyWritten.await(10, TimeUnit.SECONDS))
        val reader = kotlin.concurrent.thread { observed.set(readerStore.pair(account.id)) }
        // The reader has asked while the writer is paused between key and address. Every store in this process shares
        // the pairing lock, so it cannot have completed — and so cannot have seen a half-written pair.
        Thread.sleep(150)
        assertNull("another store's reader must not observe the write in progress", observed.get())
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
    fun aKeyStagedByAKilledSaveIsNeverUsedAfterRestart() = runBlocking {
        // The restart half of P0-1b: the old code overwrote the account's fixed slot with the new key and then tried
        // to commit the address. A process kill (and a refused rollback) left "old address + new key" on disk. The
        // generation design stages the key at a slot nothing points at until the state commit lands, so a reopen
        // reads the old generation's key with the old address.
        val kv = CrashAfterSecretWriteStore()
        val localSecrets = SecretStore(kv, AesGcmCrypto())
        val store = ProviderSettingsStore(kv, localSecrets)
        val a = start()
        val b = start()
        a.enqueue(modelList("m"))
        val llm = ModelSettingsController(store = store, newId = { "acc" })
        val account = llm.addAccount("custom", baseUrl = url(a), key = "sk-old", model = "m").getOrThrow()
        a.takeRequest(10, TimeUnit.SECONDS)

        kv.armed = true
        val problem = llm.updateAccount(account.id, baseUrl = url(b), key = "sk-new")
        assertEquals("the save reports the refused commit", ModelSettingsProblem.NotSaved, problem)
        // Let the staged ciphertext survive, as a process kill after the key write would.
        kv.armed = false
        kv.blocked = false

        val reopened = ProviderSettingsStore(kv, localSecrets)
        val after = reopened.read().account(account.id)!!
        assertEquals("the address never moved", url(a) + "/v1", after.baseUrl)
        a.enqueue(modelList("after-restart"))
        ModelSettingsController(store = reopened).fetchModels(account.id)
        val sent = a.takeRequest(10, TimeUnit.SECONDS)!!
        assertEquals(
            "the reopened store uses the committed generation's key, not the staged one",
            "Bearer sk-old",
            sent.getHeader("Authorization"),
        )
        assertEquals(
            "and the pair reports the old key",
            "sk-old",
            (reopened.pair(account.id)!!.key as SecretState.Readable).value,
        )
        assertEquals("nothing was sent to the abandoned origin", 0, b.requestCount)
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

    @Test(timeout = 60_000)
    fun aRoleWriteThatReadAnOldDocumentCannotUndoACrossOriginMove() = runBlocking {
        // Review P0-1b's negative control: a whole-document read-modify-write in one store instance, then a
        // cross-origin move in another, then the stale writer writes. The move must survive and the role change must
        // still land — the transaction patches the latest document.
        val kv = HookedKeyValueStore()
        val localSecrets = SecretStore(kv, AesGcmCrypto())
        val roleStore = ProviderSettingsStore(kv, localSecrets)
        val moveStore = ProviderSettingsStore(kv, localSecrets)
        val a = start()
        val b = start()
        a.enqueue(modelList("m"))
        val setup = ModelSettingsController(store = roleStore, newId = { "acc" })
        val account = setup.addAccount("custom", baseUrl = url(a), key = "sk-a", model = "m").getOrThrow()
        a.takeRequest(10, TimeUnit.SECONDS)

        b.enqueue(modelList("m-b"))
        val moved = CountDownLatch(1)
        val fired = java.util.concurrent.atomic.AtomicBoolean(false)
        kv.onStateRead = {
            if (fired.compareAndSet(false, true)) {
                // `thread {}` starts immediately; the move blocks on the store lock until this writer commits.
                kotlin.concurrent.thread {
                    runBlocking {
                        ModelSettingsController(store = moveStore, newId = { "x" })
                            .updateAccount(account.id, baseUrl = url(b), key = "sk-b")
                    }
                    moved.countDown()
                }
                // Under the shared lock the move cannot finish while this transaction holds it; under an instance
                // lock it finishes now and this writer then puts the old address back.
                moved.await(500, TimeUnit.MILLISECONDS)
            }
        }
        val roleWriter = kotlin.concurrent.thread { runBlocking { roleStore.setAutoRefresh(false) } }
        roleWriter.join(15_000)
        assertTrue("the move completed", moved.await(15, TimeUnit.SECONDS))

        val state = roleStore.read()
        assertEquals("the cross-origin move was not undone", url(b) + "/v1", state.account(account.id)!!.baseUrl)
        assertFalse("and the role write still landed", state.account(account.id)!!.autoRefreshDaily)
    }

    @Test(timeout = 60_000)
    fun twoAccountsFetchingConcurrentlyBothKeepTheirLists() = runBlocking {
        // Review R2 P2: the global version made one account's save discard another account's in-flight fetch. The
        // fence is the account's own epoch, so both lists are kept even though B wrote while A was in flight.
        val a = start()
        val b = start()
        a.enqueue(modelList("a-initial"))
        b.enqueue(modelList("b-initial"))
        val llm = controller()
        val accA = llm.addAccount("custom", baseUrl = url(a), key = "sk-a").getOrThrow()
        val accB = llm.addAccount("custom", baseUrl = url(b), key = "sk-b").getOrThrow()
        a.takeRequest(10, TimeUnit.SECONDS)
        b.takeRequest(10, TimeUnit.SECONDS)

        val holdA = CountDownLatch(1)
        val arrivedA = CountDownLatch(1)
        val holdB = CountDownLatch(1)
        val arrivedB = CountDownLatch(1)
        a.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrivedA.countDown()
                holdA.await(10, TimeUnit.SECONDS)
                return modelList("a-new")
            }
        }
        b.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrivedB.countDown()
                holdB.await(10, TimeUnit.SECONDS)
                return modelList("b-new")
            }
        }
        val flightA = kotlin.concurrent.thread { runBlocking { llm.fetchModels(accA.id) } }
        val flightB = kotlin.concurrent.thread { runBlocking { llm.fetchModels(accB.id) } }
        assertTrue("A's fetch reached A", arrivedA.await(10, TimeUnit.SECONDS))
        assertTrue("B's fetch reached B", arrivedB.await(10, TimeUnit.SECONDS))

        holdB.countDown()
        flightB.join(15_000)
        assertEquals("B's list is stored", "b-new", llm.state.value.account(accB.id)!!.models!!.first().id)
        holdA.countDown()
        flightA.join(15_000)
        assertEquals(
            "A's list is kept even though B wrote before A's answer",
            "a-new",
            llm.state.value.account(accA.id)!!.models!!.first().id,
        )
    }
}

/**
 * A store that lets a test run another edit **during** one whole-document read, so the stale-writer window is real
 * rather than assumed.
 */
private class HookedKeyValueStore : MemoryKeyValueStore() {
    @Volatile
    var onStateRead: (() -> Unit)? = null

    override fun get(key: String): String? {
        val value = super.get(key)
        if (key == "provider_settings_v1") {
            val hook = onStateRead
            if (hook != null) {
                onStateRead = null
                hook()
            }
        }
        return value
    }
}

/**
 * A store that lets one secret write land, then refuses every later write — a process killed between the staged key
 * and the account commit, with a rollback that could not land either.
 */
private class CrashAfterSecretWriteStore : MemoryKeyValueStore() {
    @Volatile
    var armed = false

    @Volatile
    var blocked = false

    override fun put(key: String, value: String): Boolean {
        if (blocked) return false
        val stored = super.put(key, value)
        if (armed && key.startsWith("secret.")) blocked = true
        return stored
    }

    override fun putAll(values: Map<String, String>): Boolean = if (blocked) false else super.putAll(values)

    override fun remove(key: String): Boolean = if (blocked) false else super.remove(key)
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
