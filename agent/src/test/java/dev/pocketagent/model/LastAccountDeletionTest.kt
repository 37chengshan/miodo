package dev.pocketagent.model

import dev.pocketagent.agent.LlmPlanner
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.llm.StopReason
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import dev.pocketagent.llm.probe.ModelProbe
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * P0-2: "the owner deleted their only account" is not "this install was never migrated".
 *
 * The store folded the legacy single-provider setting in whenever the account list was empty, and a legacy
 * configuration is *kept* on disk on purpose (a downgrade reads it). So deleting the one account the migration created
 * left an empty list next to a readable old configuration, and every later snapshot silently rebuilt the deleted account
 * from it — the page showed no accounts while both engines kept sending requests.
 *
 * The line is now explicit: an empty list that was *saved* is authority, and the legacy setting is only a fallback for
 * an install the new store has never taken over.
 */
class LastAccountDeletionTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)
    private val servers = ArrayList<MockWebServer>()

    @After
    fun tearDown() { servers.forEach { runCatching { it.shutdown() } } }

    private fun server(): MockWebServer = MockWebServer().also { it.start(); servers += it }
    private fun url(s: MockWebServer) = s.url("/").toString().trimEnd('/')

    private fun legacySetting(b: String) =
        ModelSettings(provider = Providers.CUSTOM, baseUrl = b, model = "deepseek-v4.1-flash-eco")

    /** The install as an upgrade left it: a legacy configuration and a readable key, nothing migrated yet. */
    private fun upgraded(b: String) = legacySetting(b).also { secrets.put(SecretStore.LLM, "sk-legacy") }

    @Test
    fun deletingTheOnlyMigratedAccountLeavesBothEnginesNotConfigured() = runBlocking {
        val fake = server()
        fake.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[]}"""))
        val legacy = upgraded(url(fake))

        // The page opened first, so the migration happened and its account is what the owner deletes.
        val page = ModelSettingsController(store = store, legacy = legacy, probe = probe(), newId = { "only" })
        val account = store.read(legacy).accounts.single()
        assertEquals("the migration ran", "custom", account.providerId)
        assertTrue(page.removeAccount(account.id))

        // Both engines' real entry points, and both must refuse without sending.
        val before = fake.requestCount
        assertNull("the run snapshot resolves no main model", snapshots(legacy).snapshot().main.let {
            it as? RoleBinding.Ready
        })
        val planner = LlmPlanner(ModelConfigStore(MemoryKeyValueStore()), secrets, store = { store }, legacyOf = { legacy })
        val thrown = runCatching { planner.plan("hi", PlanContext(language = "zh")) }.exceptionOrNull()
        assertTrue("the old planner refuses: $thrown", thrown is dev.pocketagent.agent.PlannerUnavailable)
        assertEquals("and neither engine sent anything", before, fake.requestCount)
    }

    @Test
    fun afterARestartThePageAndThePlannerSeeNeitherTheDeletedAccountNorTheLegacySetting() = runBlocking {
        // The review's upgrade path, in one test: a legacy configuration is still on disk, only the migrated account
        // is deleted, and then every object that read the old process is recreated over the same bytes. The page must
        // show nothing, no run binding may resolve, and a real planner call must refuse without one request.
        val fake = server()
        val legacy = upgraded(url(fake))

        val firstPage = ModelSettingsController(store = store, legacy = legacy, probe = probe(), newId = { "only" })
        val migrated = store.read(legacy).accounts.single()
        assertTrue("the migration created one account", firstPage.removeAccount(migrated.id))

        // Restart: a new store, page and snapshot over the persisted empty list; the legacy key is still readable.
        val reopened = ProviderSettingsStore(kv, secrets)
        val page = ModelSettingsController(store = reopened, legacy = legacy, probe = probe(), newId = { "only" })
        assertTrue("the page shows no account", page.state.value.accounts.isEmpty())
        assertNull("and no main model", page.state.value.roles.main)
        assertNull(
            "the run reader resolves no binding",
            ModelSnapshots(reopened, secrets, legacy = { legacy }).snapshot().main as? RoleBinding.Ready,
        )

        val planner = LlmPlanner(ModelConfigStore(MemoryKeyValueStore()), secrets, store = { reopened }, legacyOf = { legacy })
        val thrown = runCatching { planner.plan("hi", PlanContext(language = "zh")) }.exceptionOrNull()
        assertTrue("the real planner refuses after the restart: $thrown", thrown is dev.pocketagent.agent.PlannerUnavailable)
        assertEquals("the fake origin saw no request", 0, fake.requestCount)
        assertTrue("the legacy key stays on disk for a downgrade", secrets.get(SecretStore.LLM) == "sk-legacy")
    }

    @Test
    fun aSavedEmptyListIsAuthorityOverALegacySettingThatIsStillOnDisk() {
        // The compatibility copy stays readable for a downgrade; the current build must not choose it.
        val legacy = legacySetting("https://amr-link.open-design.ai/v1")
        store.write(ModelSettingsState(accounts = emptyList(), roles = RoleChoices()))

        val state = store.readOrMigrate(legacy)

        assertTrue("the owner's saved state wins", state.accounts.isEmpty())
        assertNull(state.roles.main)
        assertTrue("and nothing is rebuilt in memory either", snapshots(legacy).snapshot().chain.isEmpty())
    }

    @Test
    fun aNeverMigratedInstallStillFoldsTheLegacySettingIn() {
        // The other side of the same line: nothing was ever saved, so the old configuration is the only thing there is.
        val legacy = legacySetting("https://amr-link.open-design.ai/v1")
        val state = store.readOrMigrate(legacy)
        assertEquals(1, state.accounts.size)
        assertEquals("https://amr-link.open-design.ai/v1", state.accounts.single().baseUrl)
    }

    @Test
    fun theDeletionSurvivesARestartEvenWithTheLegacyFileIntact() {
        // A fresh process over the same bytes: the empty list was persisted, so the reopen must not resurrect anything.
        val legacy = upgraded("https://amr-link.open-design.ai/v1")
        store.read(legacy).let { state ->
            store.write(ModelSettingsState(accounts = emptyList(), roles = RoleChoices()))
            assertEquals(1, state.accounts.size)
        }
        val reopened = ProviderSettingsStore(kv, secrets)
        assertTrue(reopened.readOrMigrate(legacy).accounts.isEmpty())
        assertTrue("the legacy file was left alone for a downgrade", secrets.get(SecretStore.LLM) == "sk-legacy")
    }

    @Test
    fun deletingEverythingThenAddingAnAccountIsNotAMigration() {
        // After a deletion the store has been taken over; a new account is a new account, and the old configuration
        // must not reappear beside it.
        val legacy = upgraded("https://amr-link.open-design.ai/v1")
        store.write(ModelSettingsState(accounts = emptyList(), roles = RoleChoices()))
        store.write(
            ModelSettingsState(
                accounts = listOf(ProviderAccount("new", "openai", "New", ApiFlavor.OpenAi, "https://api.openai.com/v1")),
            ),
        )
        val state = store.readOrMigrate(legacy)
        assertEquals(1, state.accounts.size)
        assertEquals("openai", state.accounts.single().providerId)
    }

    private fun probe() = ModelProbe(OkHttpClient.Builder().retryOnConnectionFailure(false).callTimeout(5, TimeUnit.SECONDS).build())

    private fun snapshots(legacy: ModelSettings?) = ModelSnapshots(store, secrets, legacy = { legacy })
}
