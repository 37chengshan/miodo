package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.LlmPlanner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.history.ChatCodec
import dev.pocketagent.agent.history.StoredChat
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.Providers
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.SecretCrypto
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * THINK-FIX1 items 2 and 5 through the real stack: the real [LlmPlanner], the real OkHttp client and
 * a provider that keeps its reply open. The question is not "did the row end" (a flag could fake
 * that) but "did Stop stop the HTTP call", and what a rejected event may leave behind.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineStreamStopTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Minimal in-memory stores: the secrets only have to be readable, the planner is the real one. */
    private class MapStore : KeyValueStore {
        // Filled from the client's worker thread, read by the test.
        private val values: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String): Boolean {
            values[key] = value
            return true
        }
        override fun putAll(values: Map<String, String>): Boolean {
            this.values.putAll(values)
            return true
        }

        override fun remove(key: String): Boolean = values.remove(key) != null
        override fun clear(): Boolean {
            values.clear()
            return true
        }
    }

    /** Test-only cipher: the AndroidKeyStore does not exist on the JVM. The IV must be non-empty. */
    private class PlainCrypto : SecretCrypto {
        override fun encrypt(plain: ByteArray): CipherBlob = CipherBlob(ByteArray(12), plain)
        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = ciphertext
    }

    private fun planner(baseUrl: String): LlmPlanner {
        val config = ModelConfigStore(MapStore())
        val secrets = SecretStore(MapStore(), PlainCrypto())
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save(Providers.DEEPSEEK, baseUrl, "deepseek-reasoner")
        return LlmPlanner(config, secrets)
    }

    /**
     * Answers one streaming request with [body] and then keeps the connection open, as a provider
     * that is still writing does. [clientHungUp] fires when the client closes the socket — the
     * observable difference between "Stop cancelled the call" and "Stop only stopped listening".
     */
    private class HangingSseServer(private val body: String) {
        private val server = ServerSocket(0)
        val baseUrl: String = "http://127.0.0.1:${server.localPort}"
        val clientHungUp = CountDownLatch(1)

        init {
            Thread {
                var client: Socket? = null
                try {
                    client = server.accept()
                    // This fixture has one response. Fail a retry immediately instead of leaving
                    // its socket queued on an open listener that will never accept it.
                    server.close()
                    client.soTimeout = 10_000
                    // Request headers; the JSON body after them is drained by the read loop below.
                    client.getInputStream().bufferedReader().run {
                        while (readLine()?.isNotEmpty() == true) Unit
                    }
                    val out = client.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(),
                    )
                    out.write(body.toByteArray(Charsets.UTF_8))
                    out.flush()
                    // Nothing more is ever sent: only a client that hangs up ends this loop.
                    val input = client.getInputStream()
                    while (input.read() != -1) Unit
                    clientHungUp.countDown()
                } catch (e: Exception) {
                    // A reset is a hang-up too.
                    clientHungUp.countDown()
                } finally {
                    runCatching { client?.close() }
                }
            }.apply { isDaemon = true }.start()
        }

        fun close() {
            runCatching { server.close() }
        }
    }

    private var probe: EngineSession? = null

    // Budget for a verdict, not a timing model: this waits on a real HTTP stream through MockWebServer, so it
    // cannot be driven by a fake clock, and a passing run returns as soon as the rows appear. 5 s was measured on
    // a quiet machine; at a load average of 30 (several agents' full suites at once) the same wait legitimately
    // takes longer, and failing there says nothing about the code.
    private fun awaitRows(timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms; rows=${probe?.state?.value?.rows}")
    }

    @Test
    fun stopClosesTheStreamNotOnlyTheRow() {
        // The row ends the moment Stop runs; the proof that the call was really cancelled is the
        // server seeing its socket closed while it still had the reply open (THINK-FIX1 item 2).
        val server = HangingSseServer(
            """data: {"choices":[{"index":0,"delta":{"reasoning_content":"Title: metadata","content":"{\"thought\":\"先想"}}]}""" + "\n\n",
        )
        val session = EngineSession(context, planner(server.baseUrl), clock = { 1_000L },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
            // These tests are about LlmPlanner's HTTP stream; the session default is Mika since 8a74e696.
            engineChoice = dev.pocketagent.agent.EngineChoice.Old,
        ).also { probe = it }
        try {
            session.send("给妈妈发消息")
            awaitRows {
                session.state.value.rows.filterIsInstance<Row.Thought>().any { it.text.isNotEmpty() }
            }
            assertEquals("only explicit progress is visible, never the raw title metadata", "先想",
                session.state.value.rows.filterIsInstance<Row.Thought>().single().text)
            session.stop()
            assertTrue(
                "the HTTP call must be cancelled, not just ignored",
                server.clientHungUp.await(5, TimeUnit.SECONDS),
            )
            val thought = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertNotNull("the row ended", thought.endedAt)
            assertTrue("a cancel is not a failure", session.state.value.rows.none { it is Row.Assistant })
        } finally {
            session.close()
            server.close()
        }
    }

    @Test
    fun aRejectedEventNeverPutsTheProvidersReasoningIntoTheRowOrHistory() {
        // The error envelope quotes reasoning; LlmError.Malformed is copied into an assistant row,
        // which the history file then keeps. Neither may carry the provider's text.
        val server = HangingSseServer("data: {\"error\":{\"message\":\"SECRET-REASONING-中\"}}\n\n")
        val session = EngineSession(context, planner(server.baseUrl), clock = { 1_000L },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
            // These tests are about LlmPlanner's HTTP stream; the session default is Mika since 8a74e696.
            engineChoice = dev.pocketagent.agent.EngineChoice.Old,
        ).also { probe = it }
        try {
            session.send("给妈妈发消息")
            // The failure is the app speaking, so it is a notice (ENGINE-1124), not an assistant row. What this test
            // protects is unchanged and now stricter: **nowhere** the provider's text could land may carry it — not
            // the chat, not the notices, not the history file.
            awaitRows { session.notices.value.isNotEmpty() }
            assertTrue("the failure is still reported", session.notices.value.any { it.text.isNotBlank() })
            val spoken = session.state.value.rows.filterIsInstance<Row.Assistant>().map { it.text } +
                session.notices.value.map { it.text }
            assertTrue(
                "the provider text reached a surface: $spoken",
                spoken.none { it.contains("SECRET-REASONING") },
            )

            val history = ChatCodec.encode(
                listOf(StoredChat(1, "t", 1, session.state.value.rows)),
            )
            assertFalse("the provider text reached the history file", history.contains("SECRET-REASONING"))
        } finally {
            session.close()
            server.close()
        }
    }
}
