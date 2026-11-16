package dev.pocketagent.apksize

object LlmRunner {
    fun run(endpoint: String, model: String, log: (String) -> Unit) {
        log("baseline: no LLM client linked in this flavor (endpoint $endpoint, model $model ignored)")
    }
}
