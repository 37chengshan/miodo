package dev.pocketagent.agent.vision

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.CachedModel
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelRole
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelRunSnapshotFactory
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.ReasoningStore
import dev.pocketagent.model.ThinkingDepth
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.model.RoleChoice
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.model.RoleUnavailable
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M3: the vision role decides who may be shown a screenshot — and a custom endpoint is the owner's call.
 *
 * The defect was a contradiction: `ProviderClients.supportsImages` answered "yes" for a custom endpoint while
 * `VisionAccess.resolve` demanded a *catalogue preset* that declared vision, which a custom id can never have. So the
 * planner offered the feature and the fallback then refused every picture. Both halves now read one declaration.
 */
class VisionRoleAccessTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)

    private class NeverAsked : ChatClient {
        override fun start(request: ChatRequest): PendingTurn = error("must not be called")
    }

    private fun account(id: String, providerId: String, vision: Boolean? = null, baseUrl: String = "https://$id.example") =
        ProviderAccount(
            id = id,
            providerId = providerId,
            name = id,
            flavor = ApiFlavor.OpenAi,
            baseUrl = baseUrl,
            models = listOf(CachedModel("m-$id")),
            typedModels = setOf("m-$id"),
            visionDeclared = vision,
        )

    private val reasoning = ReasoningStore(kv)

    private fun state(account: ProviderAccount, vision: RoleChoice) = ModelSettingsState(
        accounts = listOf(account),
        roles = RoleChoices(main = ModelRef(account.id, "m-${account.id}"), vision = vision),
    ).also { secrets.put(account.keySlot, "sk-${account.id}") }

    /** The production reader: the state is written, then the same snapshot/credential path a run uses. */
    private fun snapshots(): ModelSnapshots = ModelSnapshots(
        store = store,
        secrets = secrets,
        depthOf = { role -> if (role == ModelRole.Vision) ThinkingDepth.Fast else ThinkingDepth.Deep },
        reasoningLevelOf = reasoning::level,
    )

    private fun pairFor(state: ModelSettingsState): ModelPair? {
        store.write(state)
        val reader = snapshots()
        val binding = reader.snapshot().vision as? RoleBinding.Ready ?: return null
        return reader.pairOf(binding)
    }

    @Test
    fun aCustomEndpointWithADeclarationResolvesToReady() {
        // tt: "自定义服务商由用户声明它支不支持看图". Before this, a custom provider could never see a picture.
        val custom = account("mine", "custom", vision = true)
        val resolved = VisionAccess(planner = { pairFor(state(custom, RoleChoice.SameAsMain)) })
            .resolve()

        assertTrue("a declared custom endpoint resolves: $resolved", resolved is VisionAccess.Resolution.Ready)
        assertFalse("and its label carries no key", (resolved as VisionAccess.Resolution.Ready).label.contains("sk-"))
        assertTrue("the label says which model", resolved.label.contains("m-mine"))
    }

    @Test
    fun aCustomEndpointThatDeclaresNoPictureIsRefused() {
        val custom = account("mine", "custom", vision = false)
        val resolved = VisionAccess(planner = { pairFor(state(custom, RoleChoice.SameAsMain)) })
            .resolve()
        assertEquals(
            VisionAccess.Reason.NO_VISION_PROVIDER,
            (resolved as VisionAccess.Resolution.None).reason,
        )
    }

    @Test
    fun aCatalogueProviderThatCannotSeeIsRefusedEvenWhenTheRoleNamesIt() {
        // The role says *which* model; the provider's own answer says whether a picture is acceptable at all.
        val groq = account("g", "groq")
        val resolved = VisionAccess(planner = { pairFor(state(groq, RoleChoice.SameAsMain)) })
            .resolve()
        assertEquals(
            VisionAccess.Reason.NO_VISION_PROVIDER,
            (resolved as VisionAccess.Resolution.None).reason,
        )
    }

    @Test
    fun theOwnerTurningTheRoleOffIsNotTheSameAsHavingNoProvider() {
        // Three different next steps: "turn it on", "finish setting up a model", "the address is broken".
        val custom = account("mine", "custom", vision = true)
        val off = VisionAccess(planner = { pairFor(state(custom, RoleChoice.Off)) }).resolve()
        assertEquals(VisionAccess.Reason.NO_PROVIDER, (off as VisionAccess.Resolution.None).reason)

        val noMain = VisionAccess(planner = { pairFor(ModelSettingsState()) }).resolve()
        assertEquals(
            "nothing configured at all",
            VisionAccess.Reason.NO_PROVIDER,
            (noMain as VisionAccess.Resolution.None).reason,
        )
    }

    @Test
    fun theVisionRoleMayNameAnotherAccountThanMain() {
        // A cheap text model plans and an expensive one looks at screenshots; both are legitimate.
        val main = account("planner", "deepseek")
        val looker = account("looker", "custom", vision = true)
        secrets.put(looker.keySlot, "sk-looker")
        val both = ModelSettingsState(
            accounts = listOf(main, looker),
            roles = RoleChoices(
                main = ModelRef("planner", "m-planner"),
                vision = RoleChoice.Model(ModelRef("looker", "m-looker")),
            ),
        )
        val pair = pairFor(both)!!
        assertEquals("the vision role's own account", "https://looker.example", pair.settings.baseUrl)
        assertEquals("m-looker", pair.settings.model)
        assertEquals("and its own key", "sk-looker", pair.key.value)
    }

    @Test
    fun aRoleThatNamesADeletedAccountIsNoProviderRatherThanACrash() {
        val main = account("planner", "deepseek")
        val both = ModelSettingsState(
            accounts = listOf(main),
            roles = RoleChoices(
                main = ModelRef("planner", "m-planner"),
                vision = RoleChoice.Model(ModelRef("gone", "m")),
            ),
        )
        assertNull(pairFor(both))
        // The snapshot says why, so the page can show it.
        val binding = ModelRunSnapshotFactory.resolve(both, 1, secrets).vision
        assertEquals(RoleUnavailable.AccountGone, (binding as RoleBinding.Unavailable).reason)
    }

    @Test
    fun sameAsMainUsesMainsKeySlotNotAnotherAccounts() {
        // The pairing property: an address and a credential, by account.
        val main = account("planner", "custom", vision = true)
        val both = state(main, RoleChoice.SameAsMain)
        secrets.put(main.keySlot, "sk-main")
        val target = pairFor(both)!!
        assertEquals("sk-main", target.key.value)
        assertEquals("https://planner.example", target.settings.baseUrl)
        assertEquals(ModelRole.Vision, ModelRole.Vision)
    }

    @Test
    fun aLocalLookerWithoutAKeyStillResolves() {
        // M8 again, on the vision role: a local server has no key, and refusing it would be a second copy of the bug.
        val local = ProviderAccount(
            id = "ollama-1",
            providerId = "ollama",
            name = "Ollama",
            flavor = ApiFlavor.OpenAi,
            baseUrl = "http://127.0.0.1:11434/v1",
            models = listOf(CachedModel("llava")),
            visionDeclared = true,
        )
        val pair = pairFor(
            ModelSettingsState(accounts = listOf(local), roles = RoleChoices(main = ModelRef(local.id, "llava"), vision = RoleChoice.SameAsMain)),
        )
        assertTrue("a keyless local looker resolves", pair != null)
        assertEquals("", pair!!.key.value)
    }

    @Test
    fun anOwnerSelectedCompatibilityEndpointAcceptsAPictureByDefault() {
        // Regression (ui-smc + smc-m): `ProviderClients.supportsImages` always said yes for a custom endpoint, and the
        // catalogue's default then said no, so an attached photo was dropped before any request. An endpoint the owner
        // chose and configured is assumed to accept one, and they can still declare otherwise per account.
        for (declared in listOf(null, true)) {
            val settings = dev.pocketagent.model.ModelSettings(
                provider = dev.pocketagent.model.Providers.CUSTOM,
                baseUrl = "http://localhost:1/v1",
                model = "fixture",
                vision = declared,
            )
            assertTrue(
                "declared=$declared: an attached photo must reach the model, not vanish",
                dev.pocketagent.llm.ProviderClients.supportsImages(settings),
            )
        }
        // The declaration is still the owner's: an account that says no keeps its no.
        val refused = dev.pocketagent.model.ModelSettings(
            provider = dev.pocketagent.model.Providers.CUSTOM,
            baseUrl = "http://localhost:1/v1",
            model = "fixture",
            vision = false,
        )
        assertFalse("an explicit no is honoured", dev.pocketagent.llm.ProviderClients.supportsImages(refused))
        // And a provider whose catalogue entry says it is text-only stays text-only with nothing declared.
        val textOnly = dev.pocketagent.model.ModelSettings(
            provider = dev.pocketagent.model.Providers.DEEPSEEK,
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-chat",
        )
        assertFalse(dev.pocketagent.llm.ProviderClients.supportsImages(textOnly))
    }

    @Test
    fun theSessionBuildsVisionFromItsFrozenSnapshotNotAFreshAccountTable() {
        // Source wiring: `visionFor` needs an Android Context to run, so what it must not do is asserted at the seam
        // that regressed before — a fresh store read and a raw-slot pair on every picture.
        val session = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val visionFor = session.substringAfter("private fun visionFor(")
        assertTrue("the run's frozen reader", "visionAccessFor(models.snapshots, models.snapshot)" in visionFor)
        assertFalse("the account-table read is gone", "ProviderSettingsStore.forApp(context)" in visionFor)
        assertFalse("the raw-slot resolver is gone", "VisionRoleAccess" in visionFor)
    }

    @Test
    fun theVisionRoleCarriesItsOwnReasoningLevelAndDepth() {
        // P1: the old entry point built settings with ThinkingDepth.Deep and no level, so a vision chip the owner
        // chose never reached a screenshot request. The snapshot's vision binding carries both.
        val looker = account("looker", "custom", vision = true)
        secrets.put(looker.keySlot, "sk-looker")
        val both = ModelSettingsState(
            accounts = listOf(looker),
            roles = RoleChoices(
                main = ModelRef("looker", "m-looker"),
                vision = RoleChoice.Model(ModelRef("looker", "m-looker")),
            ),
        )
        reasoning.setLevel(ModelRef("looker", "m-looker"), ReasoningRole.Vision, "high")
        val pair = pairFor(both)!!
        assertEquals("the vision role's own named level", "high", pair.settings.reasoningLevel)
        assertEquals("and the depth the snapshot chose for vision", ThinkingDepth.Fast, pair.settings.thinkingDepth)
    }

    @Test
    fun aFrozenVisionBindingDoesNotReadAKeyTypedForAnotherOrigin() {
        // P0-1a: the role was chosen while A was configured; the slot is read after the owner saved B. A frozen
        // binding must ask the store for A's pair and be refused, not send B's fresh key to A.
        val a = MockWebServer().also { it.start() }
        val b = MockWebServer().also { it.start() }
        try {
            val looker = ProviderAccount(
                id = "looker",
                providerId = Providers.CUSTOM,
                name = "looker",
                flavor = ApiFlavor.OpenAi,
                baseUrl = a.url("/").toString().trimEnd('/'),
                models = listOf(CachedModel("m-looker")),
                typedModels = setOf("m-looker"),
                visionDeclared = true,
            )
            secrets.put(looker.keySlot, "sk-a")
            val state = ModelSettingsState(
                accounts = listOf(looker),
                roles = RoleChoices(
                    main = ModelRef("looker", "m-looker"),
                    vision = RoleChoice.Model(ModelRef("looker", "m-looker")),
                ),
            )
            store.write(state)
            val reader = snapshots()
            val frozen = reader.snapshot()
            val binding = frozen.vision as RoleBinding.Ready
            // The owner's edit lands between the role choice (the snapshot) and the credential read.
            store.saveAccount(
                looker.copy(baseUrl = b.url("/").toString().trimEnd('/')),
                typedKey = "sk-b",
            )

            var created = false
            val access = visionAccessFor(reader, frozen) { _, _ ->
                created = true
                error("no client may be built for a moved origin")
            }
            val resolved = access.resolve()
            assertTrue("the frozen pair is refused: $resolved", resolved is VisionAccess.Resolution.None)
            assertFalse("no client was built", created)
            assertEquals("A received no request", 0, a.requestCount)
            assertEquals("B received none either", 0, b.requestCount)
            assertNull("and the binding itself no longer pairs", reader.pairOf(binding))
        } finally {
            runCatching { a.shutdown() }
            runCatching { b.shutdown() }
        }
    }

    @Test
    fun theSnapshotAndTheClientAgreeAboutEveryProvider() {
        // The contradiction M3 exists for: the planner's "may I attach this picture" and the fallback's answer must be
        // one answer. Both now read ModelSettings.vision ?: the catalogue.
        for (entry in dev.pocketagent.model.ProviderCatalog.all) {
            for (declared in listOf(null, true, false)) {
                val settings = dev.pocketagent.model.ModelSettings(
                    provider = entry.id,
                    baseUrl = entry.baseUrl.ifEmpty { "https://x.example" },
                    model = "m",
                    vision = declared,
                )
                val client = dev.pocketagent.llm.ProviderClients.supportsImages(settings)
                val access = VisionAccess(
                    planner = {
                        dev.pocketagent.model.ModelPair(settings, dev.pocketagent.secrets.PlannerCredential("sk"))
                    },
                    create = { _, _ -> NeverAsked() },
                ).resolve()
                val offered = access !is VisionAccess.Resolution.None ||
                    (access as VisionAccess.Resolution.None).reason != VisionAccess.Reason.NO_VISION_PROVIDER
                assertEquals(
                    "${entry.id} declared=$declared: the client and the fallback must agree",
                    client,
                    offered,
                )
            }
        }
    }
}
