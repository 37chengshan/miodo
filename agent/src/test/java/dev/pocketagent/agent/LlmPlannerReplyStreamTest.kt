package dev.pocketagent.agent

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.TurnListener
import dev.pocketagent.llm.Usage
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C1 at the planner seam: what the session is told while an answer is being written.
 *
 * The plan request is one JSON document, so "the words the owner will read" is a field of a document that is still
 * arriving. These tests drive the real [LlmPlanner] through a scripted transport and assert the snapshots it hands
 * [`PlanContext.reply`] — the session's own use of them is `EngineReplyStreamTest`'s business.
 *
 * The interesting defect this pins is the *negative* one: a task's JSON has letters in it too, and publishing a
 * fragment of it would flash `{"title":"发` at the owner before a task card appears.
 */
class LlmPlannerReplyStreamTest {

    private val config = ModelConfigStore(MemoryKeyValueStore())
    private val secrets = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())

    /** A transport whose reply is scripted piece by piece; the pieces are also what a streaming provider would send. */
    private fun planner(pieces: List<String>, whole: String, stop: StopReason = StopReason.EndTurn, raw: List<String> = emptyList()): LlmPlanner {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-reasoner")
        return LlmPlanner(config, secrets) { _, _ ->
            object : ChatClient {
                override fun start(request: ChatRequest): PendingTurn = start(request, object : TurnListener {})

                override fun start(request: ChatRequest, listener: TurnListener): PendingTurn = object : PendingTurn {
                    override fun await(): Turn {
                        raw.forEach { listener.onReasoning(it) }
                        pieces.forEach { listener.onText(it) }
                        return Turn(whole, raw.joinToString("").ifEmpty { null }, emptyList(), stop, Usage(1, 1, 0, 0), 1)
                    }

                    override fun cancel() {}
                }
            }
        }
    }

    private fun context(seen: MutableList<String>) = PlanContext(language = "zh", reply = { seen += it })

    @Test fun progressStreamsFromItsFieldWhileRawTitleMetadataKeepsItsOwnChannel() {
        val thoughts = mutableListOf<String>()
        val diagnostic = mutableListOf<String>()
        val whole = """{"thought":"Read the connected Wi-Fi","reply":"answer","title":"internal title"}"""
        planner(listOf("{\"thought\":\"Read ", "the connected Wi-Fi\",\"reply\":\"answer\"}"), whole,
            raw = listOf("Title: \"Check connected WiFi\""))
            .plan("check wifi", PlanContext(thought = { thoughts += it }, reasoning = { diagnostic += it }))
        assertEquals(listOf("Read ", "Read the connected Wi-Fi"), thoughts)
        assertEquals(listOf("Title: \"Check connected WiFi\""), diagnostic)
    }

    @Test fun aWholeResponseUsesTheSameExplicitProgressField() {
        val thoughts = mutableListOf<String>()
        planner(emptyList(), """{"thought":"Read the network name","reply":"answer"}""", raw = listOf("Title: metadata"))
            .plan("x", PlanContext(thought = { thoughts += it }))
        assertEquals(listOf("Read the network name"), thoughts)
    }

    @Test fun aProviderWithoutAProgressFieldCannotBackfillItFromRawReasoning() {
        val thoughts = mutableListOf<String>()
        planner(emptyList(), """{"reply":"answer"}""", raw = listOf("Title: metadata"))
            .plan("x", PlanContext(thought = { thoughts += it }))
        assertTrue(thoughts.isEmpty())
    }

    @Test
    fun aReplyIsShownWhileItIsWritten() {
        val seen = mutableListOf<String>()
        planner(listOf("{\"reply\":\"", "今天", "晴", "\"}"), "{\"reply\":\"今天晴\"}")
            .plan("天气如何", context(seen))

        // No snapshot for the empty value (a field that has not started is not an answer), and the closing quote makes
        // no new text: `今天晴` is published once, and the planner dedupes an unchanged snapshot.
        assertEquals(listOf("今天", "今天晴"), seen)
        assertTrue("the snapshots grow", seen.zipWithNext().all { (a, b) -> b.startsWith(a) })
    }

    @Test
    fun aTaskNeverFlashesItsJson() {
        val seen = mutableListOf<String>()
        planner(
            listOf("{\"title\":\"发", "消息\",\"app\":\"微信\",\"pkg\":\"com.tencent.mm\""),
            "{\"title\":\"发消息\",\"app\":\"微信\",\"pkg\":\"com.tencent.mm\",\"steps\":[\"打开微信\"]}",
        ).plan("给妈妈发微信", context(seen))

        assertEquals("nothing of a task's document is a sentence", emptyList<String>(), seen)
    }

    @Test
    fun whatWasStreamedIsWhatWasParsed() {
        val seen = mutableListOf<String>()
        val plan = planner(listOf("{\"reply\":\"好", "的\"}"), "{\"reply\":\"好的\"}")
            .plan("x", context(seen))

        assertEquals("好的", plan.reply)
        assertEquals("the last snapshot is the answer, once", "好的", seen.last())
        assertEquals("never a second copy of it", 1, seen.count { it == "好的" })
    }

    @Test
    fun aClarifyStreamsThroughTheSameField() {
        val seen = mutableListOf<String>()
        val plan = planner(listOf("{\"clarify\":\"要发给", "谁？\"}"), "{\"clarify\":\"要发给谁？\"}")
            .plan("帮我发个消息", context(seen))

        assertEquals("要发给谁？", plan.clarify)
        assertEquals("要发给谁？", seen.last())
    }

    @Test
    fun aPlainProseAnswerStillArrivesWhole() {
        // G3c: a reply that is not JSON at all is prose, and it has no visible field to stream — the session publishes
        // it once the parse decides that is what it is.
        val seen = mutableListOf<String>()
        val plan = planner(listOf("你好呀", "，我是喵办。"), "你好呀，我是喵办。").plan("你是谁", context(seen))

        assertEquals("你好呀，我是喵办。", plan.reply)
        assertEquals("no snapshot claims a field the document does not have", emptyList<String>(), seen)
    }
}
