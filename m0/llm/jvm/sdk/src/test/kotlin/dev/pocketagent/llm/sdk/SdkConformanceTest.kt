package dev.pocketagent.llm.sdk

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.conformance.ConformanceSuite

/** M0-D oracle: the same cases as the hand-written OkHttp client, run against the SDK adapter. */
class SdkConformanceTest : ConformanceSuite() {
    override fun client(baseUrl: String, apiKey: String): ChatClient = SdkChatClient(baseUrl, apiKey)
}
