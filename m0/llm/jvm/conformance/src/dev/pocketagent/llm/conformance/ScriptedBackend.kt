package dev.pocketagent.llm.conformance

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Replays a case's scripted responses in order; never blocks, so a buggy client fails fast. */
internal class ScriptedBackend(
    private val responses: List<CaseResponse>,
    private val otherServerBaseUrl: () -> String?,
    /** cancelRace cases need the same scripted response for every iteration. */
    private val repeat: Boolean = false,
) : Dispatcher() {

    private val nextResponse = AtomicInteger()
    private val completed = AtomicInteger()

    /** Requests the server fully received (the HTTP request line/headers/body were parsed). */
    val completedRequestCount: Int
        get() = completed.get()

    override fun dispatch(request: RecordedRequest): MockResponse {
        completed.incrementAndGet()
        val index = nextResponse.getAndIncrement()
        val response = if (repeat && responses.isNotEmpty()) {
            responses[index % responses.size]
        } else {
            responses.getOrNull(index)
        }
            ?: return MockResponse()
                .setResponseCode(500)
                .setBody("conformance suite: unexpected request #${index + 1}; the scripted responses are exhausted")
        return response.toMockResponse(otherServerBaseUrl())
    }
}

private const val OTHER_SERVER_PLACEHOLDER = "OTHER_SERVER/"

private fun CaseResponse.toMockResponse(otherServerBaseUrl: String?): MockResponse {
    val bytes = bodyBytes ?: bodyText?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
    val response = MockResponse().setResponseCode(status)
    response.setHeader("Content-Type", contentType)
    for ((name, value) in headers) {
        val resolved = if (otherServerBaseUrl == null) value
        else value.replace(OTHER_SERVER_PLACEHOLDER, otherServerBaseUrl)
        response.setHeader(name, resolved)
    }
    response.setBody(Buffer().write(bytes))
    when (val configured = behavior) {
        null -> Unit
        is Behavior.DisconnectAfterBytes -> {
            // Write only N body bytes, declare the full length, then close the socket: the client
            // observes a connection drop in the middle of the body.
            response.setBody(Buffer().write(bytes.copyOfRange(0, minOf(configured.bytes, bytes.size))))
            response.setHeader("Content-Length", bytes.size)
            response.socketPolicy = SocketPolicy.DISCONNECT_AT_END
        }
        is Behavior.ChunkBytes ->
            // Flush small pieces rather than handing the whole body to one socket write.
            // MockWebServer's throttled transfer writes `bytes` at a time and flushes.
            response.throttleBody(configured.bytes.toLong(), 1, TimeUnit.MILLISECONDS)
        is Behavior.DisconnectAtEof -> {
            // Abrupt close after the last byte; there is no clean HTTP end beyond the body.
            response.socketPolicy = SocketPolicy.DISCONNECT_AT_END
        }
        is Behavior.DelayHeadersMs -> response.setHeadersDelay(configured.millis, TimeUnit.MILLISECONDS)
        is Behavior.ThrottleBytesPer100ms ->
            response.throttleBody(configured.bytesPer100ms.toLong(), 100, TimeUnit.MILLISECONDS)
    }
    return response
}
