package dev.pocketagent.apksize

/**
 * The `verify` flavor is driven by [VerifyActivity]; the shared launcher path is not used.
 */
object LlmRunner {
    fun run(endpoint: String, model: String, log: (String) -> Unit) {
        log("verify flavor: launch .VerifyActivity for the in-app conformance replay")
    }
}
