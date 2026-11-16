package dev.pocketagent.llm.okhttp

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.conformance.ConformanceSuite

class OkHttpConformanceTest : ConformanceSuite() {
    override fun client(baseUrl: String, apiKey: String): ChatClient =
        OkHttpChatClient(baseUrl, apiKey)
}
