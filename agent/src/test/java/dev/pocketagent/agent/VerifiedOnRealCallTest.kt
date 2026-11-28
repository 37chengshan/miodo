package dev.pocketagent.agent

import dev.pocketagent.llm.StopReason
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.model.CachedModel
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * A model that just answered is a model that works.
 *
 * Found on emulator-5554: after a run whose planner call returned a plan, the model page still said 还没测过 for the
 * very (account, model) that had just written that plan, because only a "test connection" press recorded
 * [ProviderAccount.verifiedModels]. The page then asked the owner to test something it had already proven.
 *
 * The write has to be cheap: one per (account, model) per process, not one per call — a run makes dozens of calls.
 */
class VerifiedOnRealCallTest {

    private val PLAN = """{"title":"发消息","app":"M0 Inbox","pkg":"dev.pocketagent.m0target","to":"妈妈","body":"我七点到家","steps":["打开"]}"""

    private fun okResponse(): MockResponse = MockResponse().setResponseCode(200).setBody(
        JSONObject().apply {
            put("id", "msg_1")
            put("type", "message")
            put("role", "assistant")
            put("model", "m")
            put(
                "content",
                org.json.JSONArray().put(JSONObject().apply { put("type", "text"); put("text", PLAN) }),
            )
            put("stop_reason", "end_turn")
            put("usage", JSONObject().apply { put("input_tokens", 9); put("output_tokens", 60) })
        }.toString(),
    )

    private class Fixture : AutoCloseable {
        val server = MockWebServer().also { it.start() }
        val kv = MemoryKeyValueStore()
        val secrets = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())
        val store = ProviderSettingsStore(kv, secrets)

        override fun close() {
            runCatching { server.shutdown() }
        }
    }

    /** One account, one main model, pointing at a local server that answers like Anthropic. */
    private fun fixture(answers: Int): Fixture = Fixture().also { f ->
        val url = f.server.url("/").toString().trimEnd('/')
        f.secrets.put("llm.profile.acc", "sk-test")
        f.store.write(
            dev.pocketagent.model.ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "acc",
                        providerId = "custom",
                        name = "Mine",
                        flavor = ApiFlavor.Anthropic,
                        baseUrl = url,
                        models = listOf(CachedModel("worked-model")),
                        typedModels = setOf("worked-model"),
                    ),
                ),
                roles = dev.pocketagent.model.RoleChoices(
                    main = dev.pocketagent.model.ModelRef("acc", "worked-model"),
                ),
            ),
        )
        repeat(answers) { f.server.enqueue(okResponse()) }
    }

    private fun planner(f: Fixture) = LlmPlanner(
        ModelConfigStore(MemoryKeyValueStore()),
        f.secrets,
        store = { f.store },
    )

    @Test
    fun aRealPlanMarksItsModelVerifiedWithoutAnyTestPress() {
        fixture(answers = 1).use { f ->
            val plan = planner(f).plan("给妈妈发消息", PlanContext(language = "zh"))
            assertEquals("the call really succeeded", "M0 Inbox", plan.app)

            val account = f.store.read().accounts.single()
            assertTrue(
                "the model that just answered is the one the page must stop calling untested: ${account.verifiedModels}",
                account.verifiedModels.contains("worked-model"),
            )
            assertFalse("and it is no longer 'saved untested'", account.savedUntested)
            assertTrue(
                "a text answer is not the tool proof the probe writes: ${account.toolVerifiedModels}",
                account.toolVerifiedModels.isEmpty(),
            )
        }
    }

    @Test
    fun aFailedCallMarksNothing() {
        // A 401 proves the opposite of "this model works"; recording it would make the page lie in the other direction.
        fixture(answers = 0).use { f ->
            repeat(4) { f.server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"nope"}""")) }
            runCatching { planner(f).plan("给妈妈发消息", PlanContext(language = "zh")) }
            assertTrue(
                "nothing was verified by a failure",
                f.store.read().accounts.single().verifiedModels.isEmpty(),
            )
        }
    }

    @Test
    fun theWriteHappensOncePerModelNotOncePerCall() {
        // A run makes dozens of calls; one store write each would be a needless write amplification on the phone.
        fixture(answers = 4).use { f ->
            val planner = planner(f)
            // The first call is the one that learns this (account, model); the rest must not write.
            planner.plan("给妈妈发消息", PlanContext(language = "zh"))
            val versionAfterFirst = f.store.version()
            assertTrue(
                "the first success wrote the verification",
                f.store.read().accounts.single().verifiedModels.contains("worked-model"),
            )

            repeat(3) { planner.plan("给妈妈发消息", PlanContext(language = "zh")) }

            assertEquals(
                "three more successes on an already-verified model write nothing",
                versionAfterFirst,
                f.store.version(),
            )
            assertEquals(4, f.server.requestCount)
        }
    }

    @Test
    fun aModelThatWasAlreadyVerifiedIsNotWrittenAgain() {
        // The emulator's case after a test press: the page already knows, and a plan must not bump the version (which
        // a racing list fetch keys on).
        fixture(answers = 1).use { f ->
            f.store.setFallback(0, null)
            val before = f.store.read().let { state ->
                f.store.write(
                    state.copy(
                        accounts = state.accounts.map { it.copy(verifiedModels = setOf("worked-model")) },
                    ),
                )
                f.store.version()
            }
            planner(f).plan("给妈妈发消息", PlanContext(language = "zh"))
            assertEquals("no write for something already known", before, f.store.version())
        }
    }

    @Test
    fun aStaleAnswerCannotVerifyAConfigurationThatMoved() {
        // P1/R2: the mark belongs to the pair that answered. A key replaced while the answer was in flight moves the
        // account's slot generation and epoch, so the old binding must be refused — not paint the new config green.
        fixture(answers = 1).use { f ->
            val plan = planner(f).plan("给妈妈发消息", PlanContext(language = "zh"))
            assertEquals("the call succeeded", "M0 Inbox", plan.app)
            val before = f.store.read().accounts.single()
            val bindingBefore = RoleBinding.Ready(
                accountId = before.id,
                modelId = "worked-model",
                keySlot = before.keySlot,
                providerId = before.wireId,
                baseUrl = before.baseUrl,
                vision = null,
                thinkingDepth = null,
                configEpoch = before.configEpoch,
            )
            assertTrue("the answered pair is already proven", before.verifiedModels.contains("worked-model"))

            // The owner replaces the key while the answer is being recorded.
            f.store.saveAccount(before, typedKey = "sk-replaced")
            val after = f.store.read().accounts.single()
            assertTrue("the generation moved", after.keySlot != before.keySlot)
            assertTrue("the configuration moved", after.configEpoch != before.configEpoch)
            assertFalse("the old answer proves nothing about the new key", after.verifiedModels.contains("worked-model"))

            val recorder = dev.pocketagent.model.VerifiedModelRecorder(f.store)
            assertFalse(
                "a binding from the old pair may not write the mark",
                recorder.note(bindingBefore),
            )
            assertEquals(
                "and the new configuration stays untested",
                0,
                f.store.read().accounts.single().verifiedModels.size,
            )
        }
    }

    @Test
    fun mikaSAttemptedModelIsMarkedVerifiedFromTheSameCallback() {
        // The Mika engine's model is chosen inside the run (failover may answer on a fallback), so the trace event is
        // what names the model that actually answered. This pins the rule that callback applies, without driving a
        // whole run: no error plus produced text or a tool call is a success.
        val f = fixture(answers = 0)
        try {
            val recorder = dev.pocketagent.model.VerifiedModelRecorder(f.store)
            val account = f.store.read().accounts.single()
            val binding = RoleBinding.Ready(
                accountId = account.id,
                modelId = "worked-model",
                keySlot = account.keySlot,
                providerId = account.wireId,
                baseUrl = account.baseUrl,
                vision = null,
                thinkingDepth = null,
                configEpoch = account.configEpoch,
            )
            assertTrue("a success writes", recorder.note(binding))
            assertTrue(
                "and the page sees it in the field it already had",
                f.store.read().accounts.single().verifiedModels.contains("worked-model"),
            )
            assertFalse("a second one in the same process writes nothing", recorder.note(binding))
        } finally {
            f.close()
        }
    }

    @Test
    fun thePlannerStillPlansWithASingleProviderConfiguration() {
        // The legacy path must keep working: a single stored provider, no accounts, and the plan still succeeds. This
        // is the shape the seeded emulator build has once its migration has not run yet.
        Fixture().use { f ->
            f.server.enqueue(okResponse())
            val config = ModelConfigStore(MemoryKeyValueStore())
            config.save(Providers.ANTHROPIC, f.server.url("/").toString().trimEnd('/'), "worked-model")
            f.secrets.put(SecretStore.LLM, "sk-test")

            val plan = LlmPlanner(config, f.secrets).plan("给妈妈发消息", PlanContext(language = "zh"))
            assertEquals("M0 Inbox", plan.app)
        }
    }
}
