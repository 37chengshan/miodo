package dev.pocketagent.model

import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * M5 (tt 11-28): "思考深度也是自动获取 + 可以自定义", under review §1 P0's three constraints — the choice is per
 * (account, model, role), a manual ladder is validated, and **unsupported** is a different state from **unknown**.
 *
 * Each case is one claim a plainer implementation gets wrong:
 *
 *  - detection has an order and reports which step answered, so a preset is never shown as an API list or a guess;
 *  - "the API says this model cannot reason" and "nobody knows" render differently and are tested separately;
 *  - a stored ladder wins over every detection after a restart (it is stored, not remembered), and is validated;
 *  - the level a page shows for a role is the level that role's request carries — the main, vision and fallback
 *    models may be three different families;
 *  - one chosen level reaches all three wire protocols, each in its own field.
 */
class ReasoningLevelsTest {

    private val prefs = MemoryKeyValueStore()
    private val config = ModelConfigStore(prefs)

    private fun ref(model: String, account: String = Providers.DEEPSEEK) = ModelRef(account, model)

    /**
     * Task 2: a model id's family is recognised **regardless of provider**.
     *
     * The emulator case is the first row: the seeded Open Design account serves `deepseek-v4.1-flash-eco` under the
     * `custom` provider, and the old provider-keyed table answered `Generic` — so the settings page said "nobody
     * declared this" for a model whose family documents its ladder, while a `deepseek` provider id (a different
     * endpoint for the same family) answered `Preset`.
     *
     * Every row is on one table because that is the claim: the *id* decides the family, the provider only decides the
     * wire field. Support stays [ReasoningSupport.Inferred] — a proxy may rename anything — never `Declared`.
     */
    @Test
    fun aModelIdsFamilyIsRecognisedWhateverProviderServesIt() {
        fun inferred(provider: String, model: String) = ReasoningCatalog.detect(provider, model)

        val cases = listOf(
            // ---- DeepSeek: the versioned and suffixed ids, under a gateway and under its own provider ----
            Triple(Providers.CUSTOM, "deepseek-v4.1-flash-eco", listOf("none", "low", "high", "max")),
            Triple(Providers.CUSTOM, "deepseek-chat", listOf("none", "low", "high", "max")),
            // On its own provider the preset *declares* the same ladder, which outranks the inference — that ordering
            // is the point of having both, so this row is kept but not asserted as `Inferred` below.
            Triple(Providers.DEEPSEEK, "deepseek-chat", listOf("none", "low", "high", "max")),
            Triple(Providers.OPENROUTER, "deepseek/deepseek-v3.2", listOf("none", "low", "high", "max")),
            // The reasoner cannot switch thinking off, so its ladder has no `none`.
            Triple(Providers.CUSTOM, "deepseek-reasoner", listOf("low", "high", "max")),
            // ---- Anthropic ----
            Triple(Providers.CUSTOM, "claude-sonnet-4-5", listOf("none", "low", "high")),
            Triple(Providers.ANTHROPIC, "claude-opus-4-1", listOf("none", "low", "high")),
            Triple(Providers.OPENROUTER, "anthropic/claude-3.7-sonnet", listOf("none", "low", "high")),
            // ---- OpenAI ----
            Triple(Providers.OPENAI, "gpt-5-mini", listOf("low", "medium", "high")),
            Triple(Providers.CUSTOM, "gpt-5.1-codex", listOf("low", "medium", "high")),
            Triple(Providers.CUSTOM, "o3-mini", listOf("low", "medium", "high")),
            Triple(Providers.CUSTOM, "o4-mini", listOf("low", "medium", "high")),
            // ---- Gemini ----
            Triple(Providers.CUSTOM, "gemini-2.5-flash", listOf("none", "low", "high")),
            Triple(Providers.CUSTOM, "gemini-2.5-pro", listOf("low", "high")),
            Triple(Providers.CUSTOM, "gemini-3-pro-preview", listOf("low", "high")),
            // ---- Qwen ----
            Triple(Providers.CUSTOM, "qwen3-max", listOf("none", "high")),
            Triple(Providers.CUSTOM, "qwq-32b", listOf("none", "high")),
            // ---- 智谱 GLM ----
            Triple(Providers.CUSTOM, "glm-4.6", listOf("none", "high")),
            // ---- Kimi ----
            Triple(Providers.CUSTOM, "kimi-k2-thinking", listOf("none", "high")),
        )
        for ((provider, model, expected) in cases) {
            val options = inferred(provider, model)
            assertEquals("$provider/$model", expected, options.levels)
            if (provider == Providers.DEEPSEEK) {
                // Its own preset says the same words, and a declaration outranks an inference. Same ladder either way.
                assertEquals(ReasoningSource.Preset, options.source)
            } else {
                assertEquals("$provider/$model is an inference", ReasoningSupport.Inferred, options.support)
                assertEquals(ReasoningSource.Inferred, options.source)
            }
        }

        // The families that document no level, and the ids that are not thinking models at all, stay Generic/Unknown —
        // a table that recognised everything would be the same as no table.
        for ((provider, model) in listOf(
            Providers.CUSTOM to "some-gateway-model",
            Providers.OPENAI to "gpt-4o-mini",
            Providers.CUSTOM to "text-embedding-3-large",
            Providers.CUSTOM to "qwen-max-latest",
            Providers.CUSTOM to "moonshot-v1-8k",
            Providers.CUSTOM to "glm-4-flash",
            Providers.CUSTOM to "llama-3.3-70b-versatile",
        )) {
            val options = inferred(provider, model)
            assertEquals("$model has no declared family", ReasoningSupport.Unknown, options.support)
        }

        // And the answer is provider-independent in both directions: the same id gives the same ladder anywhere.
        val a = ReasoningCatalog.detect(Providers.CUSTOM, "deepseek-v4.1-flash-eco")
        val b = ReasoningCatalog.detect(Providers.DEEPSEEK, "deepseek-v4.1-flash-eco")
        assertEquals(a.levels, b.levels)
        assertEquals("deepseek", ReasoningCatalog.familyOf("deepseek-v4.1-flash-eco"))
        assertNull(ReasoningCatalog.familyOf("llama-3.3-70b-versatile"))
    }

    @Test
    fun aModelListEntryReachesTheCatalogueThroughOneBridge() {
        // SMC-M's list keeps the vendor's vocabulary on CachedModel; this is the one place it becomes a ladder, so a
        // caller with a model list never has to decide which field means what.
        val listed = dev.pocketagent.model.CachedModel(
            id = "deepseek-reasoner",
            reasoningEfforts = listOf("low", "high"),
            thinkingTypes = listOf("enabled"),
        )
        val hints = ReasoningHints.of(listed)
        assertEquals(listOf("low", "high"), hints?.declaredEfforts)
        assertEquals(
            ReasoningSource.Api,
            ReasoningCatalog.detect(Providers.OPENAI, "deepseek-reasoner", hints = hints).source,
        )

        // A mode list is not a level list: `adaptive` is a thinking *type*, never a `reasoning_effort` value.
        val modesOnly = ReasoningHints.of(
            dev.pocketagent.model.CachedModel(id = "m", thinkingTypes = listOf("adaptive", "disabled")),
        )
        assertNull("no levels were declared", modesOnly?.declaredEfforts)
        assertEquals(
            "the id's family decides, not a mode name",
            listOf("low", "medium", "high"),
            ReasoningCatalog.detect(Providers.OPENAI, "o3-mini", hints = modesOnly).levels,
        )

        // An empty mode list is a declaration that this model cannot think at all.
        val refuses = ReasoningHints.of(dev.pocketagent.model.CachedModel(id = "plain", thinkingTypes = emptyList()))
        assertEquals(
            ReasoningSupport.Unsupported,
            ReasoningCatalog.detect(Providers.OPENAI, "o3-mini", hints = refuses).support,
        )
        // A list entry that says nothing about thinking produces no hints, so nothing outranks the id's family.
        assertNull(ReasoningHints.of(dev.pocketagent.model.CachedModel(id = "m")))
    }

    @Test
    fun theOwnersLadderWinsAndSaysSo() {
        val auto = ReasoningCatalog.detect(Providers.DEEPSEEK, "deepseek-chat")
        assertEquals(ReasoningSource.Preset, auto.source)
        assertEquals(ReasoningSupport.Declared, auto.support)
        assertEquals(listOf("none", "low", "high", "max"), auto.levels)

        val manual = ReasoningCatalog.detect(Providers.DEEPSEEK, "deepseek-chat", manual = listOf("low", "high", "low"))
        assertEquals(ReasoningSource.Manual, manual.source)
        assertEquals(ReasoningSupport.Declared, manual.support)
        // A duplicate the owner typed is dropped by the canonical form rather than shown twice.
        assertEquals(listOf("low", "high"), manual.levels)
    }

    @Test
    fun theApiListOutranksThePresetAndThePresetOutranksAGuess() {
        val api = ReasoningCatalog.detect(
            Providers.DEEPSEEK,
            "deepseek-chat",
            hints = ReasoningHints(apiSupportsReasoning = true, declaredEfforts = listOf("minimal", "high")),
        )
        assertEquals(ReasoningSource.Api, api.source)
        assertEquals(listOf("minimal", "high"), api.levels)

        // OpenAI documents no level in this app's table, but the id is a thinking model's.
        val inferred = ReasoningCatalog.detect(Providers.OPENAI, "o3-mini")
        assertEquals(ReasoningSource.Inferred, inferred.source)
        assertEquals(ReasoningSupport.Inferred, inferred.support)
        assertFalse("an inference is not a declaration", inferred.source.declared)
        assertEquals(listOf("low", "medium", "high"), inferred.levels)

        // Nothing at all: the generic ladder, marked as unknown (Mika's third-party-gateway case).
        val generic = ReasoningCatalog.detect(Providers.CUSTOM, "some-gateway-model")
        assertEquals(ReasoningSource.Generic, generic.source)
        assertEquals(ReasoningSupport.Unknown, generic.support)
        assertFalse("the page must say nobody declared this", generic.source.declared)
        assertEquals("none", generic.defaultWire)
    }

    @Test
    fun unsupportedIsNotTheSameStateAsUnknown() {
        // "The API says this model cannot reason": no ladder at all, and the source that said so.
        val unsupported = ReasoningCatalog.detect(
            Providers.OPENAI,
            "gpt-4o-mini",
            hints = ReasoningHints(apiSupportsReasoning = false, apiRefusesReasoning = true),
        )
        assertEquals(ReasoningSupport.Unsupported, unsupported.support)
        assertTrue(unsupported.levels.isEmpty())
        assertFalse("a page must not draw a chip row for it", unsupported.selectable)

        // "Nobody knows": a ladder to render, unconfirmed, and none of it is sent until the owner picks one.
        val unknown = ReasoningCatalog.detect(Providers.CUSTOM, "some-gateway-model")
        assertEquals(ReasoningSupport.Unknown, unknown.support)
        assertTrue(unknown.selectable)
        assertEquals(ReasoningCatalog.GENERIC, unknown.levels)
        // Two different states, two different answers: this assertion is the whole point of the pair.
        assertNotEquals(unsupported.support, unknown.support)
        assertNotEquals(unsupported.selectable, unknown.selectable)
    }

    @Test
    fun theStoreKeepsOneLevelPerRoleAndOneLadderPerModel() {
        val store = ReasoningStore(prefs)
        val main = ref("deepseek-chat")
        assertNull(store.level(main))
        assertTrue(store.setLevel(main, ReasoningRole.Main, "high"))
        assertEquals("high", store.level(main))
        // Another role is a different entry: a fallback answering a step must not inherit the main level.
        assertNull(store.level(main, ReasoningRole.Fallback))
        assertTrue(store.setLevel(main, ReasoningRole.Fallback, "low"))
        assertEquals("low", store.level(main, ReasoningRole.Fallback))

        // Another model is a different entry too: switching models must not carry the previous choice.
        assertNull(store.level(ref("deepseek-reasoner")))
        assertEquals(mapOf(ReasoningRole.Main to "high", ReasoningRole.Fallback to "low"), store.levels(main))

        assertTrue(store.setCustom(main, listOf("low", "high")))
        assertEquals(listOf("low", "high"), store.custom(main))
        assertEquals(listOf(main), store.refs())

        // An empty ladder is "restore auto-detection", not an empty chip row.
        assertTrue(store.setCustom(main, emptyList()))
        assertNull(store.custom(main))
        // The role levels are still there, so the ref is still listed.
        assertEquals(listOf(main), store.refs())
        assertTrue(store.forgetLevels(main))
        assertTrue(store.refs().isEmpty())
    }

    @Test
    fun anIdWithSeparatorsRoundTrips() {
        val store = ReasoningStore(prefs)
        val odd = ModelRef(accountId = "acct/one", modelId = "org/team%model|v1")
        assertTrue(store.setLevel(odd, ReasoningRole.Main, "high"))
        assertEquals("high", store.level(odd))
        assertTrue(store.setCustom(odd, listOf("low")))
        assertEquals(listOf(odd), store.refs())
        // A reset finds every key it wrote, including that one.
        assertTrue(store.forget())
        assertNull(store.level(odd))
        assertNull(store.custom(odd))
        assertTrue(store.refs().isEmpty())
    }

    @Test
    fun theMainLevelThePageShowsIsTheLevelTheRequestCarries() {
        assertNull(config.read().reasoningLevel)
        val main = config.ref(Providers.DEEPSEEK, "deepseek-chat")
        assertTrue(config.reasoning.setLevel(main, ReasoningRole.Main, "minimal"))
        assertEquals("minimal", config.read().reasoningLevel)

        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
            // The planner's own path: the level comes from the store, not from a field the caller passed in.
            val settings = ModelSettings(Providers.CUSTOM, server.url("/").toString(), "m")
                .copy(reasoningLevel = config.read().reasoningLevel)
            ProviderClients.create(settings, PlannerCredential("synthetic")).start(request()).await()
            assertEquals("minimal", server.payload()!!.getString("reasoning_effort"))
        }
    }

    @Test
    fun aChosenOffLevelSendsNoEffortAndTheShortcutStillWorksWhenNothingIsChosen() {
        MockWebServer().use { server ->
            server.start()
            // "off" on an effort protocol means "do not send a level": there is no `reasoning_effort: "none"` on a
            // provider that only documents low/high/max as on-switches.
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
            val off = ModelSettings(Providers.CUSTOM, server.url("/").toString(), "m").copy(reasoningLevel = "none")
            ProviderClients.create(off, PlannerCredential("synthetic")).start(request()).await()
            assertFalse("the provider's own default thinking is the honest 'off'", server.payload()!!.has("reasoning_effort"))

            // The composer's + menu writes thinking_depth, not a level; that path keeps working unchanged.
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
            val fast = ModelSettings(Providers.CUSTOM, server.url("/").toString(), "m", thinkingDepth = ThinkingDepth.Fast)
            ProviderClients.create(fast, PlannerCredential("synthetic")).start(request()).await()
            assertEquals("low", server.payload()!!.getString("reasoning_effort"))
        }
    }

    @Test
    fun anthropicGetsThinkingAndTheCapThatPaysForIt() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(anthropicReply())
            val settings = ModelSettings(Providers.ANTHROPIC, server.url("/").toString(), "claude-sonnet-4-5")
                .copy(reasoningLevel = "high")
            ProviderClients.create(settings, PlannerCredential("synthetic"), maxTokens = 512).start(request()).await()
            val body = server.payload()!!
            assertEquals("adaptive", body.getJSONObject("thinking").getString("type"))
            assertEquals("summarized", body.getJSONObject("thinking").getString("display"))
            assertEquals("high", body.getJSONObject("output_config").getString("effort"))
            // Thinking tokens come out of max_tokens, so a 512 cap would be spent before the answer.
            assertNotEquals(512, body.getInt("max_tokens"))
            assertTrue(body.getInt("max_tokens") >= 16_000)

            // An explicit off is the protocol's own "disabled", and the caller's cap is left alone.
            server.enqueue(anthropicReply())
            ProviderClients.create(settings.copy(reasoningLevel = "none"), PlannerCredential("synthetic"), maxTokens = 512)
                .start(request()).await()
            val offBody = server.payload()!!
            assertEquals("disabled", offBody.getJSONObject("thinking").getString("type"))
            assertEquals(512, offBody.getInt("max_tokens"))
        }
    }

    @Test
    fun anthropicHonoursANumericBudgetTheOwnerTyped() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(anthropicReply())
            val settings = ModelSettings(Providers.ANTHROPIC, server.url("/").toString(), "claude-sonnet-4-5")
                .copy(reasoningLevel = "budget:8192")
            ProviderClients.create(settings, PlannerCredential("synthetic")).start(request()).await()
            val thinking = server.payload()!!.getJSONObject("thinking")
            assertEquals("enabled", thinking.getString("type"))
            assertEquals(8192, thinking.getInt("budget_tokens"))
        }
    }

    @Test
    fun geminiSendsTheOwnersBudgetAndTheFamilyDefaultWhenNobodyChose() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(geminiReply())
            val settings = ModelSettings(Providers.GEMINI, server.url("/").toString(), "gemini-2.5-flash")
            ProviderClients.create(settings, PlannerCredential("synthetic")).start(request("gemini-2.5-flash")).await()
            // No explicit choice keeps the shortcut's own arithmetic byte-identical: Deep adds min(1536, 4096/2) on top
            // of flash's 0 floor, exactly as before this change. (ModelSettings defaults to Deep.)
            assertEquals(
                "the shortcut's default when nobody chose",
                1_536,
                thinkingConfig(server).getInt("thinkingBudget"),
            )

            server.enqueue(geminiReply())
            ProviderClients.create(settings.copy(reasoningLevel = "budget:2048"), PlannerCredential("synthetic"))
                .start(request("gemini-2.5-flash")).await()
            assertEquals(2048, thinkingConfig(server).getInt("thinkingBudget"))

            // A 3.x model takes a named level instead.
            server.enqueue(geminiReply())
            val three = ModelSettings(Providers.GEMINI, server.url("/").toString(), "gemini-3-pro-preview")
                .copy(reasoningLevel = "high")
            ProviderClients.create(three, PlannerCredential("synthetic")).start(request("gemini-3-pro-preview")).await()
            assertEquals("HIGH", thinkingConfig(server).getString("thinkingLevel"))
        }
    }

    @Test
    fun aLadderIsValidatedBeforeItIsStored() {
        fun problem(levels: List<String>, provider: String = Providers.ANTHROPIC, model: String = "claude-sonnet-4-5") =
            (ReasoningLadder.validate(provider, model, levels) as? ReasoningLadder.Checked.Refused)?.problem

        assertEquals(ReasoningProblem.EmptyLevel, problem(listOf("high", " ")))
        assertEquals(ReasoningProblem.DuplicateLevel, problem(listOf("high", "HIGH")))
        assertEquals(ReasoningProblem.UnknownLevel, problem(listOf("ultra")))
        // Anthropic's documented floor is 1024 tokens; 10 would be a silently truncated request.
        assertEquals(ReasoningProblem.BudgetOutOfRange, problem(listOf("budget:10")))
        assertEquals(ReasoningProblem.TooManyLevels, problem((1..13).map { "budget:${1_024 * it}" }))

        // 关 and 恢复自动 are not errors: `none` is a level, an empty list is the store's clear.
        assertTrue(ReasoningLadder.validate(Providers.ANTHROPIC, "claude-sonnet-4-5", listOf("none")) is ReasoningLadder.Checked.Ok)
        assertTrue(ReasoningLadder.validate(Providers.ANTHROPIC, "claude-sonnet-4-5", emptyList()) is ReasoningLadder.Checked.Ok)

        val ok = ReasoningLadder.validate(Providers.ANTHROPIC, "claude-sonnet-4-5", listOf("none", "1024", "8192"))
        assertEquals(listOf("none", "budget:1024", "budget:8192"), (ok as ReasoningLadder.Checked.Ok).levels)

        // An effort protocol takes words, and refuses a number that would go out as reasoning_effort: "4096".
        assertEquals(
            ReasoningProblem.UnknownLevel,
            problem(listOf("4096"), provider = Providers.DEEPSEEK, model = "deepseek-chat"),
        )
    }

    @Test
    fun aBudgetTheApiDocumentedIsWhatTheLadderIsValidatedAgainst() {
        val hints = ReasoningHints(budgetRange = 0..1_000)
        assertEquals(
            ReasoningProblem.BudgetOutOfRange,
            (ReasoningLadder.validate(Providers.ANTHROPIC, "claude-sonnet-4-5", listOf("budget:2048"), hints)
                as? ReasoningLadder.Checked.Refused)?.problem,
        )
        assertEquals(0..1_000, ReasoningCatalog.budgetRange("claude-sonnet-4-5", hints))
        // Without the API's word, the family's own range applies.
        assertEquals(1024..32_000, ReasoningCatalog.budgetRange("claude-sonnet-4-5"))
    }

    private fun request(model: String = "m") = ChatRequest(
        model = model,
        messages = listOf(Message.User(listOf(Part.Text("hi")))),
        tools = emptyList(),
        stream = false,
        timeoutMs = 5_000,
    )

    private fun anthropicReply() = MockResponse().setBody(
        """{"content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}""",
    )

    private fun geminiReply() = MockResponse().setBody(
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""",
    )

    private fun MockWebServer.payload(): JSONObject? =
        takeRequest(5, TimeUnit.SECONDS)?.body?.readUtf8()?.let { JSONObject(it) }

    private fun thinkingConfig(server: MockWebServer): JSONObject =
        server.payload()!!.getJSONObject("generationConfig").getJSONObject("thinkingConfig")
}
