package dev.pocketagent.llm.okhttp

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.Turn
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Random
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class RaceRateProbeTest {
    @Test
    fun rate() {
        val body = File(System.getProperty("pocketagent.llm.root"), "fixtures/synthetic/length.sse").readBytes()
        val server = MockWebServer()
        repeat(6000) {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(Buffer().write(body)),
            )
        }
        server.start()
        try {
            val chat = OkHttpChatClient(server.url("/v1/").toString(), "test-key")
            val req = ChatRequest("m", listOf(Message.System("s"), Message.User(listOf(Part.Text("hi")))), emptyList(), true, 5000)
            val random = Random(0x5EED)
            var turns = 0
            var cancelled = 0
            var violations = 0
            var other = 0
            repeat(5000) {
                val pending = chat.start(req)
                val result = AtomicReference<Any?>(null)
                val finishedAt = AtomicReference(0L)
                val t = thread {
                    result.set(
                        try {
                            pending.await()
                        } catch (e: Throwable) {
                            e
                        },
                    )
                    finishedAt.set(System.nanoTime())
                }
                Thread.sleep(random.nextInt(4).toLong())
                val cancelAt = System.nanoTime()
                pending.cancel()
                t.join(5000)
                when (val value = result.get()) {
                    is Turn -> {
                        turns++
                        if (finishedAt.get() >= cancelAt) violations++
                    }
                    is LlmError -> {
                        if (value is LlmError.Cancelled) cancelled++ else other++
                    }
                    else -> other++
                }
            }
            println("RACE turns=$turns cancelled=$cancelled other=$other violations=$violations requests=${server.requestCount}")
        } finally {
            server.shutdown()
        }
    }
}
