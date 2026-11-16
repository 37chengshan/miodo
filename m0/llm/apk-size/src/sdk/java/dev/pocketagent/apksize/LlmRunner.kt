package dev.pocketagent.apksize

import dev.pocketagent.llm.sdk.SdkChatClient

object LlmRunner {
    fun run(endpoint: String, model: String, log: (String) -> Unit) {
        Harness.run("SdkChatClient", endpoint, model, SdkChatClient(endpoint, Harness.API_KEY), log)
    }
}
