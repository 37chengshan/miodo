package dev.pocketagent.model

import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W5c: several providers, one primary, the rest as fallbacks — and the split between "try the next one" and "tell
 * the owner".
 *
 * The split is the feature. Failover that retries an auth failure spends the owner's quota on nine providers to
 * arrive at the same error and hides the one thing they need to see.
 */
class ProviderListTest {

    /** The repo's own in-memory store; a second fake would drift from the interface. */
    private fun memory() = dev.pocketagent.secrets.MemoryKeyValueStore()

    private fun secrets() = SecretStore(memory(), AesGcmCrypto())

    private fun store(kv: KeyValueStore = memory(), s: SecretStore = secrets()) = ProviderListStore(kv, s) to s

    private fun profile(id: String, vision: Boolean = false) = ProviderProfile(
        id = id,
        name = id,
        flavor = ApiFlavor.OpenAi,
        baseUrl = "https://$id.example",
        model = "m",
        vision = vision,
    )

    // ---------------------------------------------------------------- migration

    @Test
    fun theLegacySettingBecomesTheFirstEntryWithoutLosingAnything() {
        // An update must not stop a working setup from working: same provider, address, model, and the key still
        // attached.
        val s = secrets()
        s.put(SecretStore.LLM, "sk-legacy-key")
        val kv = memory()
        val store = ProviderListStore(kv, s)
        val legacy = ModelSettings(provider = Providers.DEEPSEEK, baseUrl = "https://api.deepseek.com", model = "deepseek-chat")

        val list = store.read(legacy)

        assertEquals(1, list.profiles.size)
        val p = list.primary!!
        assertEquals("https://api.deepseek.com", p.baseUrl)
        assertEquals("deepseek-chat", p.model)
        assertEquals(ApiFlavor.OpenAi, p.flavor)
        assertEquals("sk-legacy-key", store.key(p))
    }

    @Test
    fun migratingTwiceYieldsTheSameIdSoTheKeyIsNotOrphaned() {
        // A second read must not mint a second profile: its key id would point at nothing.
        val s = secrets()
        s.put(SecretStore.LLM, "sk-legacy")
        val kv = memory()
        val store = ProviderListStore(kv, s)
        val legacy = ModelSettings(provider = Providers.DEEPSEEK, baseUrl = "https://api.deepseek.com", model = "deepseek-chat")

        val first = store.read(legacy)
        val second = store.read(legacy)

        assertEquals(first.profiles.map { it.id }, second.profiles.map { it.id })
        assertEquals("sk-legacy", store.key(second.primary!!))
    }

    @Test
    fun theLegacyKeyIsCopiedNotMovedSoARollbackStillFindsIt() {
        val s = secrets()
        s.put(SecretStore.LLM, "sk-legacy")
        val store = ProviderListStore(memory(), s)
        store.read(ModelSettings(provider = Providers.DEEPSEEK, baseUrl = "https://api.deepseek.com", model = "deepseek-chat"))

        assertEquals("the old slot must still hold it", "sk-legacy", s.get(SecretStore.LLM))
    }

    @Test
    fun anEmptyStoreWithNoLegacySettingIsAnEmptyList() {
        val (store, _) = store()
        assertTrue(store.read(null).profiles.isEmpty())
    }

    // ---------------------------------------------------------------- order and keys

    @Test
    fun theFirstEntryIsThePrimaryAndTheOrderIsTheOwners() {
        val list = ProviderList(listOf(profile("a"), profile("b"), profile("c")))
        assertEquals("a", list.primary?.id)
        assertEquals(listOf("b", "c"), list.fallbacks.map { it.id })
    }

    @Test
    fun makingAnotherEntryPrimaryMovesItToTheFrontAndChangesNothingElse() {
        val list = ProviderList(listOf(profile("a"), profile("b"), profile("c")))
        val reordered = list.withPrimary("c")
        assertEquals(listOf("c", "a", "b"), reordered.profiles.map { it.id })
    }

    @Test
    fun aKeyIsStoredPerProfileAndNeverInTheList() {
        val s = secrets()
        val store = ProviderListStore(memory(), s)
        val a = profile("a")
        val b = profile("b")
        store.write(ProviderList(listOf(a, b)))
        store.putKey(a, "key-a")
        store.putKey(b, "key-b")

        assertEquals("key-a", store.key(a))
        assertEquals("key-b", store.key(b))
        // The serialised list must not contain either key: it is the value that gets copied into a report.
        val raw = memory().also { kv -> ProviderListStore(kv, s).write(ProviderList(listOf(a, b))) }
        assertTrue(raw.values.values.none { it.contains("key-a") || it.contains("key-b") })
    }

    @Test
    fun aKeylessProfileRefusesAKey() {
        // Open Design takes an address and a model; a secret written under it would have no reader.
        val s = secrets()
        val store = ProviderListStore(memory(), s)
        val design = profile("open-design").copy(keyless = true)
        assertFalse(store.putKey(design, "sk-should-not-be-stored"))
        assertNull(store.key(design))
    }

    @Test
    fun theListSurvivesARoundTripIncludingTheVisionFlag() {
        val kv = memory()
        val store = ProviderListStore(kv, secrets())
        store.write(ProviderList(listOf(profile("a"), profile("b", vision = true))))

        val read = store.read()
        assertEquals(listOf("a", "b"), read.profiles.map { it.id })
        assertFalse(read.profiles[0].vision)
        assertTrue("the vision flag decides whether W1e may offer a picture", read.profiles[1].vision)
    }

    // ---------------------------------------------------------------- failover

    @Test
    fun aRequestThatProducedNothingFailsOver() {
        listOf(FailureKind.UNREACHABLE, FailureKind.TIMEOUT, FailureKind.RATE_LIMITED, FailureKind.SERVER_ERROR)
            .forEach { kind ->
                assertEquals("$kind produced no answer, so another provider is worth trying",
                    FailoverDecision.NEXT_PROVIDER, Failover.decide(kind))
            }
    }

    @Test
    fun aWrongKeyOrABadRequestIsReportedRatherThanRetried() {
        // Nine providers would produce nine identical errors and one very confusing screen.
        assertEquals(FailoverDecision.REPORT, Failover.decide(FailureKind.AUTH))
        assertEquals(FailoverDecision.REPORT, Failover.decide(FailureKind.BAD_REQUEST))
    }

    @Test
    fun aCancelledCallTriesNothingAndIsNotAFailure() {
        assertEquals(FailoverDecision.CANCELLED, Failover.decide(FailureKind.CANCELLED))
    }

    @Test
    fun httpStatusesClassifyTheWayTheSplitNeeds() {
        assertEquals(FailureKind.AUTH, Failover.kindOf(401))
        assertEquals(FailureKind.AUTH, Failover.kindOf(403))
        assertEquals(FailureKind.RATE_LIMITED, Failover.kindOf(429))
        assertEquals(FailureKind.SERVER_ERROR, Failover.kindOf(503))
        assertEquals(FailureKind.BAD_REQUEST, Failover.kindOf(404))
        assertNull("a success is not a failure", Failover.kindOf(200))
        assertNull(Failover.kindOf(204))
    }

    @Test
    fun theNextProviderIsTheFirstNotYetTried() {
        val list = listOf(profile("a"), profile("b"), profile("c"))
        assertEquals("b", Failover.next(list, setOf("a"))?.id)
        assertEquals("c", Failover.next(list, setOf("a", "b"))?.id)
        assertNull("the list is exhausted", Failover.next(list, setOf("a", "b", "c")))
    }

    @Test
    fun aDuplicateEntryCannotMakeTheLoopRevisitAFailedProvider() {
        // The owner can add the same provider twice; a positional loop would try it again.
        val list = listOf(profile("a"), profile("a"), profile("b"))
        assertEquals("b", Failover.next(list, setOf("a"))?.id)
    }

    @Test
    fun aRunResumesFromTheProviderItIsAlreadyUsing() {
        // Starting again at entry one on every step would spend a failing request per step forever.
        val list = ProviderList(listOf(profile("a"), profile("b"), profile("c")))
        assertEquals(listOf("b", "c"), list.from("b").map { it.id })
        assertEquals(listOf("a", "b", "c"), list.from("a").map { it.id })
        assertEquals("an id that is gone starts over", listOf("a", "b", "c"), list.from("zzz").map { it.id })
    }

    @Test
    fun theSwitchLineNamesProvidersAndReasonButNeverAKeyOrUrl() {
        // This line goes into the run record and can end up in a report; a URL can carry a token in its query.
        val line = Failover.record(profile("a"), profile("b"), FailureKind.TIMEOUT)
        assertTrue(line, line.contains("a"))
        assertTrue(line, line.contains("b"))
        assertTrue(line, line.contains("timeout"))
        assertFalse("no URL in the switch line: $line", line.contains("http"))
    }

    // ---------------------------------------------------------------- presets and hints

    @Test
    fun everyPresetSaysWhetherItCanLookAtAPicture() {
        // M3 needs this before it decides whether to offer the picture, and asking a provider costs a call. The
        // catalogue's flag is the default; an account may override it with the owner's own declaration.
        val catalogue = ProviderCatalog.all
        assertTrue("at least one provider must support vision", catalogue.any { it.vision })
        assertTrue("and at least one must not", catalogue.any { !it.vision })
        // The ones the tasks named, from either table.
        listOf("deepseek", "zhipu", "dashscope", "kimi", "openai", "anthropic", "gemini").forEach { id ->
            assertNotNull("missing provider: $id", ProviderCatalog.byId(id))
        }
    }

    @Test
    fun openDesignShipsItsEndpointAndStillTakesAKey() {
        val design = ProviderCatalog.byId("open-design")!!
        // The endpoint authenticates: a stored key must be accepted and sent (the emulator runs exactly this).
        assertTrue(design.needsKey)
        // Confirmed by tt 11-28; the model is still the owner's to pick from the service's own list.
        assertEquals("https://amr-link.open-design.ai/v1", design.baseUrl)
        assertEquals("", design.defaultModel)
        assertEquals(ProviderCategory.Subscription, design.category)
    }

    @Test
    fun everyLocalServerSaysItNeedsNoKey() {
        // M8: Ollama and LM Studio run on the owner's own machine. A preset that insisted on a key made them
        // unusable, which is the defect this pins.
        val local = ProviderCatalog.all.filter { it.category == ProviderCategory.Local }
        assertTrue("there must be at least one local server", local.isNotEmpty())
        for (entry in local) {
            assertFalse("${entry.id} runs locally and has no key", entry.needsKey)
        }
        assertNotNull(ProviderCatalog.byId("ollama"))
        assertNotNull(ProviderCatalog.byId("lmstudio"))
    }

    @Test
    fun anAnthropicKeySuggestsAnthropicConfidently() {
        val hint = KeyHints.suggest("sk-ant-api03-abcdefghijklmnop")!!
        assertEquals("anthropic", hint.providerId)
        assertTrue("the Anthropic prefix is conclusive", hint.confident)
    }

    @Test
    fun aPlainSkKeyIsAWeakHintBecauseProxiesShareIt() {
        // Telling someone their proxy key is an OpenAI key would send them to the wrong host.
        val hint = KeyHints.suggest("sk-proj-abcdefghijklmnop")!!
        assertEquals("openai", hint.providerId)
        assertTrue(hint.confident)
        val weak = KeyHints.suggest("sk-abcdefghijklmnop")!!
        assertEquals("openai", weak.providerId)
        assertFalse("sk- alone is shared by DeepSeek, OpenRouter and most proxies", weak.confident)
    }

    @Test
    fun aGoogleKeySuggestsGemini() {
        assertEquals("gemini", KeyHints.suggest("AIzaSyabcdefghijklmnop")?.providerId)
    }

    @Test
    fun aShortOrUnknownPasteSuggestsNothing() {
        // A two-character paste is not a key, and guessing on it puts a wrong hint in front of the owner at the
        // moment they are least sure.
        assertNull(KeyHints.suggest("sk-"))
        assertNull(KeyHints.suggest(""))
        assertNull(KeyHints.suggest(null))
        assertNull(KeyHints.suggest("hello-world-not-a-key"))
    }

    @Test
    fun aHintPointsAtARealDefaultAddress() {
        // A suggestion with no address is not actionable.
        val hint = KeyHints.suggest("sk-ant-abcdefghijklmnop")!!
        assertNotNull(hint.baseUrl)
        assertTrue(hint.baseUrl!!.startsWith("https://"))
    }
}
