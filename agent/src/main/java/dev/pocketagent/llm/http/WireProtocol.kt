package dev.pocketagent.llm.http

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Turn
import okhttp3.Request

/** The part of one provider protocol a single probe request needs (no reply parsing). */
interface WireRequestSpec {
    /** Path relative to the configured base URL, e.g. `v1/messages`. */
    fun endpointPath(model: String): String

    /** Protocol headers. The API key header exists only here; it is never logged or stored. */
    fun applyHeaders(builder: Request.Builder)

    /** The non-stream request body. */
    fun encode(request: ChatRequest): String
}

/** A full adapter protocol: request shape plus 2xx body -> [Turn] (same Turn the OpenAI adapter returns). */
interface WireProtocol : WireRequestSpec {
    fun parse(payload: String, attempts: Int): Turn
}
