package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.Providers
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.model.ThinkingDepth
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1 of the round-2 review: the Old screen loop's first step is one connection, not a single-client argument.
 *
 * `ModelDisplayPlanner.from` used to build only the main client and leave the constructor's `failover` at null, so a
 * 429 on the first screen step kept asking the same main model while the owner's fallback slots sat unused. This
 * drives the real planner with a chain: the main client refuses, the fallback answers, and the usage row names the
 * fallback that actually ran (not a legacy pair re-read after the answer).
 */
class DisplayPlannerChainTest {

    private class RecordingClient(
        private val fail: Throwable? = null,
    ) : ChatClient {
        var calls = 0
        var lastModel: String? = null

        override fun start(request: ChatRequest): PendingTurn = start(request, object : dev.pocketagent.llm.TurnListener {})
        override fun start(request: ChatRequest, listener: dev.pocketagent.llm.TurnListener): PendingTurn {
            calls++
            lastModel = request.model
            fail?.let { throw it }
            val turn = Turn(
                text = null,
                reasoning = null,
                toolCalls = listOf(ToolCall("c1", "tap", """{"ref":"n0-1"}""")),
                stop = StopReason.ToolUse,
                usage = dev.pocketagent.llm.Usage(inputTokens = 5, outputTokens = 2, cachedInputTokens = 0, reasoningTokens = 0),
                attempts = 1,
            )
            return object : PendingTurn {
                override fun await(): Turn = turn
                override fun cancel() = Unit
            }
        }
    }

    private fun binding(id: String, model: String, level: String? = null, baseUrl: String = "https://$id.example") =
        RoleBinding.Ready(
            accountId = id,
            modelId = model,
            keySlot = "llm.profile.$id",
            providerId = Providers.CUSTOM,
            baseUrl = baseUrl,
            vision = null,
            thinkingDepth = ThinkingDepth.Deep,
            configEpoch = 0,
            reasoningLevel = level,
        )

    private fun settings(binding: RoleBinding.Ready) = ModelSettings(
        provider = binding.providerId,
        baseUrl = binding.baseUrl,
        model = binding.modelId,
        thinkingDepth = binding.thinkingDepth ?: ThinkingDepth.Deep,
        reasoningLevel = binding.reasoningLevel,
    )

    @Test
    fun aRateLimitedFirstScreenStepReachesTheSnapshotFallbackWithItsOwnLevel() = runBlocking<Unit> {
        val main = binding("acc-main", "m-main", level = "low")
        val fallback = binding("acc-f", "m-f", level = "max")
        val mainClient = RecordingClient(fail = LlmError.Http(429, "slow down", attempts = 1))
        val fallbackClient = RecordingClient()
        val samples = mutableListOf<ModelDisplayPlanner.UsageSample>()
        var fallbackSettings: ModelSettings? = null

        val failover = PlannerFailover(
            rest = listOf(fallback),
            attach = { b ->
                val resolved = settings(b).also { fallbackSettings = it }
                BoundDisplayModel(b, resolved, fallbackClient, "fallback")
            },
        )
        val planner = ModelDisplayPlanner(
            client = mainClient,
            model = main.modelId,
            language = "en",
            failover = failover,
            binding = main,
            settings = settings(main),
            requestId = "req-test",
            onUsage = { samples += it },
        )

        val tool = planner.next("打开它", listOf(PlanningNode("n0-1", ElementRole.BUTTON, "OK")), emptyList())

        assertTrue("the fallback's answer was used: $tool", tool is DisplayTool.Tap)
        assertEquals("the main connection was tried once", 1, mainClient.calls)
        assertEquals("and the fallback took the step", 1, fallbackClient.calls)
        assertEquals("the request was retargeted to the fallback's model", "m-f", fallbackClient.lastModel)
        assertNotNull("the fallback's own settings built its client", fallbackSettings)
        assertEquals("with the fallback role's level", "max", fallbackSettings!!.reasoningLevel)

        assertEquals("one row per logical attempt", 2, samples.size)
        val failed = samples.first()
        assertEquals("the failed step names main's account", "acc-main", failed.accountId)
        assertEquals("main", failed.role)
        val answered = samples.last()
        assertEquals("the answered step names the fallback account", "acc-f", answered.accountId)
        assertEquals("the fallback that ran", "m-f", answered.model)
        assertEquals("fallback", answered.role)
        assertEquals("and carries the message's request id", "req-test", answered.requestId)
    }

    @Test
    fun theProductionFactoryWalksTheSnapshotsChain() {
        // Source wiring, the repo's pattern for EngineSession/factory seams that need an Android Context to run:
        // a factory that builds one client and leaves `failover` null compiles and passes every behavioral test that
        // constructs the planner by hand, while a real run keeps asking main after a 429.
        val source = java.io.File("src/main/java/dev/pocketagent/agent/display/ModelDisplayPlanner.kt").readText()
        val from = source.substringAfter("internal fun from(")
        assertTrue("the fallbacks come from the snapshot", "val rest = snap.chain.drop(1)" in from)
        assertTrue("they are wired into the planner", "failover = failover," in from)
        assertTrue("the main binding is passed", "binding = main," in from)
        assertTrue("and so is the request id", "requestId = requestId," in from)

        val session = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val factory = session.substringAfter("private fun modelDisplayPlanner(")
        assertTrue("the session passes its frozen reader", "models = models.snapshots," in factory)
        assertTrue("and its frozen snapshot", "snapshot = models.snapshot," in factory)
        assertTrue("and the message's request id", "requestId = activeRequestId," in factory)
    }
}
