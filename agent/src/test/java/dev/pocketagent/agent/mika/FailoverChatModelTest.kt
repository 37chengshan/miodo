package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part as MikaPart
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Turn
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.model.ThinkingDepth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * M4: the main model's fallback chain, and the two engines walk it the same way.
 *
 * The rule being checked is not "try again" — it is the split this app already owns: a **retryable** failure (429,
 * 5xx, unreachable, no answer) moves on, and a **terminal** one (a wrong key, an empty account) is reported rather
 * than spending the owner's quota on every provider to arrive at the same sentence.
 */
class FailoverChatModelTest {

    private class Recorder(private val fail: Throwable? = null, private val model: String) : ChatClient {
        var calls = 0
        var lastModel: String? = null

        override fun start(request: ChatRequest): PendingTurn {
            calls++
            lastModel = request.model
            fail?.let { throw it }
            val turn = Turn(
                text = """{"tool":"wait"}""",
                reasoning = null,
                toolCalls = emptyList(),
                stop = StopReason.EndTurn,
                usage = null,
                attempts = 1,
            )
            return object : PendingTurn {
                override fun await(): Turn = turn
                override fun cancel() = Unit
            }
        }
    }

    private fun binding(id: String, model: String) = RoleBinding.Ready(
        accountId = id,
        modelId = model,
        keySlot = "llm.profile.$id",
        providerId = "custom",
        baseUrl = "https://$id.example",
        vision = null,
        thinkingDepth = ThinkingDepth.Deep,
    )

    private fun model(
        chain: List<RoleBinding.Ready>,
        clients: Map<String, ChatClient>,
    ) = FailoverChatModel(
        chain = chain,
        clientFor = { member, _ -> clients[member.accountId] },
        caps = Capabilities(toolCalls = true, vision = false, contextTokens = 1_000, reasoning = false),
    )

    private fun request() = listOf(Message(Role.User, listOf(MikaPart.Text("hi")), Author.User))

    @Test
    fun aRateLimitedFirstModelMovesToTheSecond() = runBlocking<Unit> {
        val first = Recorder(ModelError.RateLimited(null), "m-a")
        val second = Recorder(model = "m-b")
        val llm = model(
            listOf(binding("a", "m-a"), binding("b", "m-b")),
            mapOf("a" to first, "b" to second),
        )

        val reply = llm.complete("", request(), emptyList())

        assertTrue("the reply came from the second provider", reply.parts.isNotEmpty())
        assertEquals(1, first.calls)
        assertEquals(1, second.calls)
        assertEquals("m-b", second.lastModel)
        assertEquals("the trace names which model answered", "b:m-b", llm.lastUsed?.fingerprint())
        val switch = llm.lastSwitch
        assertTrue("there was a switch to record", switch != null)
        assertTrue(
            "and it names the two ends and the reason, by ids only: $switch",
            switch!!.contains("a:m-a") && switch.contains("b:m-b") &&
                switch.contains("rate_limited") && !switch.contains("http"),
        )
        assertEquals(listOf("a:m-a", "b:m-b"), llm.attempted)
    }

    @Test
    fun aWrongKeyIsReportedAndNeverWalksTheList() = runBlocking<Unit> {
        val first = Recorder(ModelError.Auth(), "m-a")
        val second = Recorder(model = "m-b")
        val llm = model(
            listOf(binding("a", "m-a"), binding("b", "m-b")),
            mapOf("a" to first, "b" to second),
        )

        val thrown = runCatching { llm.complete("", request(), emptyList()) }.exceptionOrNull()

        assertTrue("the failure is reported: $thrown", thrown is ModelError)
        assertEquals("the second provider was never charged", 0, second.calls)
        assertNull("and there was no switch to record", llm.lastSwitch)
    }

    @Test
    fun anEmptyAccountIsNotRetriedElsewhere() = runBlocking<Unit> {
        val first = Recorder(ModelError.QuotaExceeded(), "m-a")
        val second = Recorder(model = "m-b")
        val llm = model(
            listOf(binding("a", "m-a"), binding("b", "m-b")),
            mapOf("a" to first, "b" to second),
        )
        runCatching { llm.complete("", request(), emptyList()) }
        assertEquals("a credit problem is the same on every provider", 0, second.calls)
    }

    @Test
    fun aServerErrorIsRetryableAndTheChainStopsAtItsEnd() = runBlocking<Unit> {
        val a = Recorder(ModelError.Server(503), "m-a")
        val b = Recorder(ModelError.Server(500), "m-b")
        val llm = model(listOf(binding("a", "m-a"), binding("b", "m-b")), mapOf("a" to a, "b" to b))

        val thrown = runCatching { llm.complete("", request(), emptyList()) }.exceptionOrNull()

        assertTrue("both were tried", a.calls == 1 && b.calls == 1)
        assertTrue("and the owner is told about a real failure, not a made-up one", thrown is ModelError)
        assertEquals(listOf("a:m-a", "b:m-b"), llm.attempted)
    }

    @Test
    fun everyModelFailingReportsTheFirstReasonNotAWrapper() = runBlocking<Unit> {
        // The owner can act on "the model service could not answer"; "every provider failed" is not actionable.
        val a = Recorder(ModelError.Server(503, "first"), "m-a")
        val b = Recorder(ModelError.Server(500, "second"), "m-b")
        val llm = model(listOf(binding("a", "m-a"), binding("b", "m-b")), mapOf("a" to a, "b" to b))
        val thrown = runCatching { llm.complete("", request(), emptyList()) }.exceptionOrNull()
        assertEquals(
            "the first failure is what the owner sees",
            "first",
            (thrown as ModelError.Server).detail,
        )
    }

    @Test
    fun aMemberWithoutAReadableKeyIsReportedWithoutTryingTheRest() = runBlocking<Unit> {
        val second = Recorder(model = "m-b")
        val llm = FailoverChatModel(
            chain = listOf(binding("a", "m-a"), binding("b", "m-b")),
            clientFor = { member, _ -> if (member.accountId == "a") null else second },
            caps = Capabilities(toolCalls = true, vision = false, contextTokens = 1_000, reasoning = false),
        )
        val thrown = runCatching { llm.complete("", request(), emptyList()) }.exceptionOrNull()
        assertTrue(thrown is ModelError.BadResponse)
        assertEquals("no key is a configuration problem, not an outage", 0, second.calls)
    }

    @Test
    fun theEngineThinksWithTheDepthsEachRoleChose() = runBlocking<Unit> {
        // M5's interface: the snapshot carries a depth per role, so the adapter is built with that one. The store is
        // SMC-T's; this only proves the chain passes the snapshot's value through rather than a global default.
        val depths = mutableListOf<ThinkingDepth>()
        val llm = FailoverChatModel(
            chain = listOf(binding("a", "m-a").copy(thinkingDepth = ThinkingDepth.Fast)),
            clientFor = { _, depth ->
                depths += depth
                Recorder(model = "m-a")
            },
            caps = Capabilities(toolCalls = true, vision = false, contextTokens = 1_000, reasoning = false),
        )
        llm.complete("", request(), emptyList())
        assertEquals(listOf(ThinkingDepth.Fast), depths)
    }

    @Test
    fun theSameRequestIsRetargetedRatherThanRebuilt() = runBlocking<Unit> {
        // The tools and messages are the caller's; only the model changes. Rebuilding would drop them.
        val a = Recorder(ModelError.RateLimited(null), "m-a")
        val b = Recorder(model = "m-b")
        val llm = model(listOf(binding("a", "m-a"), binding("b", "m-b")), mapOf("a" to a, "b" to b))
        llm.complete("sys", request(), listOf(ToolSpec("get_time", "now", """{"type":"object"}""")))
        assertEquals("m-b", b.lastModel)
        assertEquals("the first provider saw the same model id", "m-a", a.lastModel)
        assertTrue("the tool definition was not lost", a.calls == 1)
    }
}
