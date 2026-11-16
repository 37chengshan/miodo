package dev.pocketagent.apksize

import dev.pocketagent.llm.okhttp.OkHttpChatClient

object LlmRunner {
    fun run(endpoint: String, model: String, log: (String) -> Unit) {
        Harness.run("OkHttpChatClient", endpoint, model, OkHttpChatClient(endpoint, Harness.API_KEY), log)
    }
}
