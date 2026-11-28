package dev.pocketagent.model

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * One rule: a level is keyed by the **snapshot's ModelRef plus a ReasoningRole**, written by the page and the
 * `settings` sentence, and read when the request for that role is built.
 *
 * Before this, two readers keyed it by the *legacy* single-provider configuration
 * (`ModelRef(settings.provider, settings.model)`) while every run's model came from the snapshot as
 * `ModelRef(accountId, modelId)` — so a page could write a chip, and a run could read nothing. That failure has no
 * error: it is a selected chip and a request with no field in it.
 *
 * These cases are chosen so each one fails on the old keying and passes on the new one:
 *
 *  1. the write goes through the entry point the page uses, and the **encoded request body** carries it (main role);
 *  2. the same for a fallback entry — a task that failed over used to drop the owner's choice entirely;
 *  3. the page and the run resolve the *same* ref (the account's, not the provider id's);
 *  4. the legacy single-provider form still works, keyed under the pair the snapshot reports;
 *  5. a role with no model is refused rather than written under an invented key.
 */
class ReasoningWiringTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)
    private val reasoning = ReasoningStore(kv)

    /** Two accounts, so "the provider id" and "the account id" cannot be the same string by accident. */
    private fun twoAccounts() {
        // One transaction, as the model page does it: accounts and the roles that name them are written together.
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "acc-main",
                        providerId = Providers.DEEPSEEK,
                        name = "main account",
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = "https://api.deepseek.com",
                    ),
                    ProviderAccount(
                        id = "acc-backup",
                        providerId = Providers.DEEPSEEK,
                        name = "backup account",
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = "https://api.deepseek.com",
                    ),
                ),
                roles = RoleChoices(
                    main = ModelRef("acc-main", "deepseek-chat"),
                    mainFallbacks = listOf(ModelRef("acc-backup", "deepseek-chat")),
                ),
            ),
        )
    }

    /** The one reader a page binds to: it answers options/level/writeLevel for the roles the snapshot resolves. */
    private fun settings(): ReasoningSettings = ReasoningSettings(
        store = reasoning,
        snapshots = ModelSnapshots(store = store, secrets = secrets),
    )

    /** A key in each account's own slot, so both roles resolve to Ready rather than NoKey. */
    private fun keys() {
        for (account in listOf("acc-main", "acc-backup")) {
            secrets.put(ProviderCatalog.keySlot(account), "sk-test")
        }
    }

    private fun request() = ChatRequest(
        model = "m",
        messages = listOf(Message.User(listOf(Part.Text("hi")))),
        tools = emptyList(),
        stream = false,
        timeoutMs = 5_000,
    )

    private fun MockWebServer.payload(): JSONObject =
        JSONObject(requireNotNull(takeRequest(5, TimeUnit.SECONDS)).body.readUtf8())

    @Test
    fun aLevelThePageWritesReachesTheEncodedBodyForTheMainRole() {
        twoAccounts()
        keys()
        val page = settings()
        val main = page.forRole(ReasoningRole.Main)
        assertNotNull("the main role resolved", main)
        // Exactly what a chip press does.
        val written = main!!.writeLevel(ReasoningRole.Main, "high")
        assertTrue("the page's write was stored: $written", written is ReasoningStore.LevelWrite.Written)

        // …and what a run does: build the client from the snapshot's binding for that role.
        val snapshot = ModelSnapshots(store = store, secrets = secrets,
            reasoningLevelOf = { ref, role -> reasoning.level(ref, role) }).snapshot()
        val binding = snapshot.main as RoleBinding.Ready
        val settingsOf = ModelSnapshots(store = store, secrets = secrets,
            reasoningLevelOf = { ref, role -> reasoning.level(ref, role) }).settingsOf(binding)
        assertEquals("the binding carries the role's level", "high", binding.reasoningLevel)
        assertEquals("and the settings a client is built from carries it too", "high", settingsOf.reasoningLevel)

        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
            // The custom provider speaks the same `reasoning_effort` field without the DeepSeek-host restriction
            // (`wantsReasoningEffort` deliberately withholds the field from a DeepSeek id on a foreign URL, which is
            // the behaviour `ReasoningRequestTest` pins; a mock server is a foreign URL).
            val wire = settingsOf.copy(
                provider = Providers.CUSTOM,
                baseUrl = server.url("/").toString(),
            )
            ProviderClients.create(wire, PlannerCredential("sk-test")).start(request()).await()
            assertEquals("the wire carries what the page chose", "high", server.payload().getString("reasoning_effort"))
        }
    }

    @Test
    fun aFallbackCarriesItsOwnLevelIntoTheEncodedBody() {
        twoAccounts()
        keys()
        val page = settings()
        // A fallback answering a step must not inherit the main model's chip: they are different slots.
        assertTrue(page.forRole(ReasoningRole.Main)!!.writeLevel(ReasoningRole.Main, "low") is ReasoningStore.LevelWrite.Written)
        assertTrue(page.forRole(ReasoningRole.Fallback)!!.writeLevel(ReasoningRole.Fallback, "high") is ReasoningStore.LevelWrite.Written)

        val snapshots = ModelSnapshots(store = store, secrets = secrets,
            reasoningLevelOf = { ref, role -> reasoning.level(ref, role) })
        val snapshot = snapshots.snapshot()
        assertEquals("the main entry keeps its own", "low", (snapshot.main as RoleBinding.Ready).reasoningLevel)
        val fallback = snapshot.fallbacks.single()
        assertEquals("the fallback entry carries its own", "high", fallback.reasoningLevel)

        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
            // Same reason as the main-role case: the custom provider is the one that carries the field to a mock URL.
            val settingsOf = snapshots.settingsOf(fallback).copy(
                provider = Providers.CUSTOM,
                baseUrl = server.url("/").toString(),
            )
            ProviderClients.create(settingsOf, PlannerCredential("sk-test")).start(request()).await()
            assertEquals(
                "a request that failed over must carry the fallback's level, not nothing",
                "high",
                server.payload().getString("reasoning_effort"),
            )
        }
        // The failover's own builder (`LlmPlanner.activeFor`) reads the same key: the level is stored under the pair the
        // derived profile names, so an entry reached by failover cannot be built without it.
        assertEquals(
            "the derived profile's account pair is the key the page wrote",
            "high",
            reasoning.level(ModelRef(fallback.accountId, fallback.modelId), ReasoningRole.Fallback),
        )
    }

    @Test
    fun thePageAndTheRunResolveTheSameRef() {
        twoAccounts()
        keys()
        val page = settings()
        val main = page.forRole(ReasoningRole.Main)!!
        // The bug's shape: the provider id and the account id are different strings here, and only the account one is
        // the key a run reads. A page keyed by the provider id would write a level nothing ever reads.
        assertEquals("acc-main", main.ref.accountId)
        assertEquals(Providers.DEEPSEEK, main.providerId)

        assertTrue(main.writeLevel(ReasoningRole.Main, "max") is ReasoningStore.LevelWrite.Written)
        assertEquals("max", reasoning.level(ModelRef("acc-main", "deepseek-chat"), ReasoningRole.Main))
        assertNull(
            "nothing was written under the provider id — that key belongs to no run",
            reasoning.level(ModelRef(Providers.DEEPSEEK, "deepseek-chat"), ReasoningRole.Main),
        )
        // And the catch-all the old code used reads the same value only because it now goes through the snapshot.
        assertEquals("max", page.forRole(ReasoningRole.Main)!!.level(ReasoningRole.Main))
    }

    @Test
    fun theLegacySingleProviderFormStillReachesTheWire() {
        // No accounts: the snapshot reports the legacy binding under LEGACY_ACCOUNT, so that is the key the form writes
        // and the key the request reads. One model, one level, whichever form the owner is on.
        val legacy = ModelSettings(Providers.DEEPSEEK, "https://api.deepseek.com", "deepseek-chat")
        // The legacy binding reads the chat slot, which is where the single-provider form puts its key.
        secrets.put(SecretStore.LLM, "sk-legacy")
        val snapshots = ModelSnapshots(
            store = store,
            secrets = secrets,
            legacy = { legacy },
            reasoningLevelOf = { ref, role -> reasoning.level(ref, role) },
        )
        // The page writes through the same entry point the account form uses.
        val page = ReasoningSettings(store = reasoning, snapshots = snapshots)
        val main = page.forRole(ReasoningRole.Main)!!
        assertEquals(ModelRunSnapshotFactory.LEGACY_ACCOUNT, main.ref.accountId)
        assertTrue(main.writeLevel(ReasoningRole.Main, "medium") is ReasoningStore.LevelWrite.Written)

        val binding = snapshots.snapshot().main as? RoleBinding.Ready
        assertNotNull("the legacy form still resolves a main model", binding)
        assertEquals(
            "the page wrote under the pair the snapshot reports: ${main.ref} vs ${binding!!.accountId}:${binding.modelId}",
            main.ref,
            ModelRef(binding.accountId, binding.modelId),
        )
        assertEquals("medium", snapshots.settingsOf(binding).reasoningLevel)
    }

    @Test
    fun aFreshInstallKeysByTheModelItsFirstRunWouldUseRatherThanAnInventedOne() {
        // Nothing configured at all — no account and no saved legacy form. The page must still be able to hold a level,
        // because the first run still has a model (the planner's default), and a page with no chip row on a new phone
        // is a page where the setting does not exist. What it must NOT do is invent a third key: the pair is the exact
        // one [ModelRunSnapshotFactory.resolveLegacy] reports, which is what that first request is built from.
        val page = settings()
        val main = page.forRole(ReasoningRole.Main)
        assertNotNull("a fresh install still names a model", main)
        assertEquals(ModelRunSnapshotFactory.LEGACY_ACCOUNT, main!!.ref.accountId)
        assertEquals(ModelSettings.default().model, main.ref.modelId)
        // And a write under it is the key the first run reads: one pair, no invented third one.
        assertTrue(main.writeLevel(ReasoningRole.Main, "low") is ReasoningStore.LevelWrite.Written)
        assertEquals("low", reasoning.level(main.ref, ReasoningRole.Main))
        assertNull(
            "nothing was written under a provider id, which no run keys by",
            reasoning.level(ModelRef(Providers.DEEPSEEK, "deepseek-chat"), ReasoningRole.Main),
        )
    }

    @Test
    fun writingALevelTheProtocolCannotCarryIsRefused() {
        twoAccounts()
        keys()
        val page = settings()
        val main = page.forRole(ReasoningRole.Main)!!
        // DeepSeek's effort field takes words; a budget is an Anthropic/Gemini level and must not be stored here.
        val refused = main.writeLevel(ReasoningRole.Main, "budget:8192")
        assertTrue("refused: $refused", refused is ReasoningStore.LevelWrite.Refused)
        assertNull("nothing was written", reasoning.level(main.ref, ReasoningRole.Main))
        // A cleared level is not a refusal: it is "restore the provider's default".
        assertTrue(main.writeLevel(ReasoningRole.Main, "low") is ReasoningStore.LevelWrite.Written)
        assertTrue(main.writeLevel(ReasoningRole.Main, null) is ReasoningStore.LevelWrite.Written)
        assertNull(main.level(ReasoningRole.Main))
    }

    @Test
    fun optionsAreDetectedFromTheAccountsCachedHintsAndTheOwnersLadder() {
        twoAccounts()
        keys()
        // A model list that disclosed the vendor's ladder, as SMC-M's refresh stores it.
        val account = store.read().account("acc-main")!!
        store.write(
            store.read().let { state ->
                state.copy(
                    accounts = state.accounts.map { existing ->
                        if (existing.id != "acc-main") existing else existing.withModels(
                            listOf(CachedModel(id = "deepseek-chat", reasoningEfforts = listOf("minimal", "high"))),
                            atMs = 1L,
                        )
                    },
                )
            },
        )
        val page = settings()
        val main = page.forRole(ReasoningRole.Main)!!
        assertEquals(ReasoningSource.Api, main.options().source)
        assertEquals(listOf("minimal", "high"), main.options().levels)

        // The owner's own ladder wins over everything detected, and clearing it restores detection.
        assertTrue(main.setCustom(listOf("low", "high")) is ReasoningLadder.Checked.Ok)
        assertEquals(ReasoningSource.Manual, main.options().source)
        assertEquals(listOf("low", "high"), main.options().levels)
        assertTrue(main.clearCustom())
        assertEquals(ReasoningSource.Api, main.options().source)

        // A ladder the protocol cannot carry is refused and nothing is stored.
        assertTrue(main.setCustom(listOf("ultra")) is ReasoningLadder.Checked.Refused)
        assertEquals(ReasoningSource.Api, main.options().source)
    }

    @Test
    fun theVisionRoleHasItsOwnLevel() {
        twoAccounts()
        keys()
        // The vision role names a different account, which is the case a shared key cannot express.
        store.setVision(RoleChoice.Model(ModelRef("acc-backup", "deepseek-chat")))
        val page = settings()
        assertTrue(page.forRole(ReasoningRole.Main)!!.writeLevel(ReasoningRole.Main, "low") is ReasoningStore.LevelWrite.Written)
        assertTrue(page.forRole(ReasoningRole.Vision)!!.writeLevel(ReasoningRole.Vision, "max") is ReasoningStore.LevelWrite.Written)

        val snapshot = ModelSnapshots(store = store, secrets = secrets,
            reasoningLevelOf = { ref, role -> reasoning.level(ref, role) }).snapshot()
        assertEquals("low", (snapshot.main as RoleBinding.Ready).reasoningLevel)
        assertEquals("max", (snapshot.vision as RoleBinding.Ready).reasoningLevel)
    }

    @Test
    fun theVisionRoleFallsBackToMainOnlyWhenItNamesMain() {
        twoAccounts()
        keys()
        store.setVision(RoleChoice.SameAsMain)
        val page = settings()
        assertTrue(page.forRole(ReasoningRole.Main)!!.writeLevel(ReasoningRole.Main, "high") is ReasoningStore.LevelWrite.Written)
        val snapshot = ModelSnapshots(store = store, secrets = secrets,
            reasoningLevelOf = { ref, role -> reasoning.level(ref, role) }).snapshot()
        assertEquals(
            "a role that follows main follows its level too, and was asked for as Main",
            "high",
            (snapshot.vision as RoleBinding.Ready).reasoningLevel,
        )
    }

    @Test
    fun aChosenLevelThatLeavesTheLadderIsCleared() {
        // P2: the page can remove a level from the owner's manual ladder (or restore auto-detection). A chosen level
        // for any role of that model that is no longer offered must be cleared — otherwise the chip row shows nothing
        // selected while the request still carries the removed value, the silent disagreement this store exists to
        // prevent. Runs on every role, because main and fallback are separate chips over one model.
        twoAccounts()
        keys()
        val page = settings()
        val main = page.forRole(ReasoningRole.Main)!!
        val fallback = page.forRole(ReasoningRole.Fallback)!!

        assertTrue(main.setCustom(listOf("low", "high", "max")) is ReasoningLadder.Checked.Ok)
        assertTrue(main.writeLevel(ReasoningRole.Main, "high") is ReasoningStore.LevelWrite.Written)
        assertTrue(fallback.setCustom(listOf("low", "high", "max")) is ReasoningLadder.Checked.Ok)
        assertTrue(fallback.writeLevel(ReasoningRole.Fallback, "max") is ReasoningStore.LevelWrite.Written)

        // Removing the level each role had chosen clears that role's stored value on the model it belongs to.
        assertTrue(main.setCustom(listOf("low")) is ReasoningLadder.Checked.Ok)
        assertNull(
            "main's removed chip is no longer stored",
            reasoning.level(main.ref, ReasoningRole.Main),
        )
        assertTrue(fallback.setCustom(listOf("low")) is ReasoningLadder.Checked.Ok)
        assertNull(
            "the fallback's removed chip is no longer stored",
            reasoning.level(fallback.ref, ReasoningRole.Fallback),
        )

        // Restoring auto changes the ladder too: DeepSeek's preset has no "medium", so a level chosen under the owner's
        // manual list cannot survive the switch to detection.
        assertTrue(main.setCustom(listOf("low", "medium", "high")) is ReasoningLadder.Checked.Ok)
        assertTrue(main.writeLevel(ReasoningRole.Main, "medium") is ReasoningStore.LevelWrite.Written)
        assertEquals(
            "the manual list offered it",
            "medium",
            main.level(ReasoningRole.Main),
        )
        assertTrue(main.clearCustom())
        assertNull(
            "auto-detection does not offer medium, so the stale choice is cleared",
            reasoning.level(main.ref, ReasoningRole.Main),
        )
    }

    @Test
    fun twoFallbackSlotsWithDifferentModelsAreEditedSeparately() {
        // P2: `forRole(Fallback)` answers slot zero, so a page drawing two fallback rows wrote slot zero's model when
        // slot one's chip was pressed. The identity is per slot; the store key stays (account, model, role), so two
        // slots naming different models cannot collide.
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "acc-main", providerId = Providers.DEEPSEEK, name = "main",
                        flavor = ApiFlavor.OpenAi, baseUrl = "https://api.deepseek.com",
                    ),
                    ProviderAccount(
                        id = "acc-f0", providerId = Providers.DEEPSEEK, name = "backup one",
                        flavor = ApiFlavor.OpenAi, baseUrl = "https://api.deepseek.com",
                    ),
                    ProviderAccount(
                        id = "acc-f1", providerId = Providers.DEEPSEEK, name = "backup two",
                        flavor = ApiFlavor.OpenAi, baseUrl = "https://api.deepseek.com",
                    ),
                ),
                roles = RoleChoices(
                    main = ModelRef("acc-main", "m-main"),
                    mainFallbacks = listOf(ModelRef("acc-f0", "m-f0"), ModelRef("acc-f1", "m-f1")),
                ),
            ),
        )
        for (account in listOf("acc-main", "acc-f0", "acc-f1")) {
            secrets.put(ProviderCatalog.keySlot(account), "sk-test")
        }

        val page = settings()
        assertEquals(ModelRef("acc-f0", "m-f0"), page.forFallback(0)!!.ref)
        assertEquals(ModelRef("acc-f1", "m-f1"), page.forFallback(1)!!.ref)
        assertNull("there is no third slot", page.forFallback(2))

        assertTrue(page.forFallback(0)!!.writeLevel(ReasoningRole.Fallback, "low") is ReasoningStore.LevelWrite.Written)
        assertTrue(page.forFallback(1)!!.writeLevel(ReasoningRole.Fallback, "high") is ReasoningStore.LevelWrite.Written)
        assertEquals("low", reasoning.level(ModelRef("acc-f0", "m-f0"), ReasoningRole.Fallback))
        assertEquals("high", reasoning.level(ModelRef("acc-f1", "m-f1"), ReasoningRole.Fallback))
        assertEquals("low", page.forFallback(0)!!.level(ReasoningRole.Fallback))
        assertEquals("high", page.forFallback(1)!!.level(ReasoningRole.Fallback))
    }

    @Test
    fun aCustomAccountsChosenFallbackLevelUsesItsWireProtocol() {
        // Gemini P1-4's agent half: ofChosen passed the catalogue id ("custom"), so a custom Anthropic/Gemini account
        // was keyed as OpenAI and its chosen level never reached the provider's own field.
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "acc-custom", providerId = Providers.CUSTOM, name = "proxy",
                        flavor = ApiFlavor.Anthropic, baseUrl = "https://proxy.example",
                    ),
                ),
                roles = RoleChoices(mainFallbacks = listOf(ModelRef("acc-custom", "claude-sonnet-4-5"))),
            ),
        )
        // No key: the binding is unavailable, so the page resolves the owner's chosen ref through ofChosen.
        val fallback = settings().forFallback(0)!!

        assertEquals(ModelRef("acc-custom", "claude-sonnet-4-5"), fallback.ref)
        assertEquals("the account's wire protocol, not 'custom'", "anthropic", fallback.providerId)
    }

    @Test
    fun theAppsOneUsageBookIsOneInstancePerFile() {
        // M9: two books over one file each write the whole file, so the second's flush erases the first's entries. The
        // page and the engines must therefore share one instance; `forApp` and `shared` are the only way to get one.
        val dir = java.nio.file.Files.createTempDirectory("usage-shared").toFile()
        val file = java.io.File(dir, "usage.json")
        val a = dev.pocketagent.agent.usage.UsageBook.shared(file)
        val b = dev.pocketagent.agent.usage.UsageBook.shared(java.io.File(dir, "sub/../usage.json"))
        assertTrue("the same file is the same book", a === b)
        val other = dev.pocketagent.agent.usage.UsageBook.shared(java.io.File(dir, "other.json"))
        assertFalse("a different file is a different book", a === other)
        dir.deleteRecursively()
    }

    @Test
    fun anEmptyReadingIsNotEmptyByAccident() {
        // The control for the whole file: with no write, nothing reaches the wire. A test that only checks the
        // positive case cannot tell "the level was carried" from "a field was always sent".
        twoAccounts()
        keys()
        val snapshots = ModelSnapshots(store = store, secrets = secrets,
            reasoningLevelOf = { ref, role -> reasoning.level(ref, role) })
        val settingsOf = snapshots.settingsOf(snapshots.snapshot().main as RoleBinding.Ready)
        assertNull(settingsOf.reasoningLevel)
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
            ProviderClients.create(
                settingsOf.copy(baseUrl = server.url("/").toString()),
                PlannerCredential("sk-test"),
            ).start(request()).await()
            assertFalse("no chip, no field", server.payload().has("reasoning_effort"))
        }
    }

    /** Never used in production: keeps the compiler honest about [SecretState] being imported for its side effect. */
    private fun absentState() = SecretState.Absent
}
