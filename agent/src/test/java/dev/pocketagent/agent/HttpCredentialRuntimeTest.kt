package dev.pocketagent.agent

import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.ProviderUrlException
import dev.pocketagent.model.Providers
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * R6 P1-1: a persisted public-http credential must not become a credentialed request, even when the document
 * predates the save/fetch checks. Both engines construct clients through [ProviderClients], and the old planner
 * refuses before any client is built.
 */
class HttpCredentialRuntimeTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())

    private fun legacyDocument(): ModelConfigStore {
        val config = ModelConfigStore(kv)
        config.save(Providers.CUSTOM, "http://api.example.com", "m")
        secrets.put(SecretStore.LLM, "sk-plain")
        return config
    }

    @Test
    fun aCredentialedClientIsRefusedOnPublicHttp() {
        val settings = ModelSettings(Providers.CUSTOM, "http://api.example.com", "m")
        val create = runCatching { ProviderClients.create(settings, PlannerCredential("sk-plain")) }
        assertTrue("the client was not built: ${create.exceptionOrNull()}", create.exceptionOrNull() is ProviderUrlException)
    }

    @Test
    fun aCredentialedProbeSpecIsRefusedOnPublicHttp() {
        val spec = Providers.spec(Providers.CUSTOM)
        val requestSpec = runCatching {
            ProviderClients.requestSpec(spec, PlannerCredential("sk-plain"), baseUrl = "http://api.example.com")
        }
        assertTrue("the probe spec was not built", requestSpec.exceptionOrNull() is ProviderUrlException)
    }

    @Test
    fun theLegacySnapshotHasNoCredentialForPublicHttp() {
        legacyDocument()
        val snapshots = ModelSnapshots.fromLegacy(ModelConfigStore(kv), secrets)
        val main = snapshots.snapshot().main as? RoleBinding.Ready
            ?: error("the legacy document still resolves a main role")
        assertNull("a readable key on public HTTP is not dispatched", snapshots.credentialOf(main))
    }

    @Test
    fun theOldPlannerRefusesBeforeBuildingAClient() {
        val config = legacyDocument()
        val created = AtomicInteger()
        val planner = LlmPlanner(
            config = config,
            secrets = secrets,
            snapshotsDelegate = { ModelSnapshots.fromLegacy(config, secrets) },
            createClient = { _, _ ->
                created.incrementAndGet()
                error("no client may be built")
            },
        )
        val result = runCatching { planner.plan("hi", PlanContext()) }
        assertTrue("the plan refused: $result", result.exceptionOrNull() is PlannerUnavailable)
        assertEquals("no client was constructed", 0, created.get())
    }

    @Test
    fun aStoredAccountWithAPublicHttpKeyHasNoRuntimeCredential() {
        val store = ProviderSettingsStore(kv, secrets)
        val account = ProviderAccount(
            id = "plain", providerId = Providers.CUSTOM, name = "plain",
            flavor = ApiFlavor.OpenAi, baseUrl = "http://api.example.com",
        )
        store.write(dev.pocketagent.model.ModelSettingsState(accounts = listOf(account)))
        secrets.put(ProviderCatalog.keySlot(account.id), "sk-plain")

        runBlocking {
            assertNull(
                "credentialFor must not hand a public-http key to a run",
                store.credentialFor(account.id, account.wireId, account.baseUrl, account.keySlot),
            )
        }
    }
}
