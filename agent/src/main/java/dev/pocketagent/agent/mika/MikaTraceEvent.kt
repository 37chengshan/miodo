package dev.pocketagent.agent.mika

/**
 * F3: one row of attempt-level evidence for a Mika model call, produced by [MikaChatModel] and handed to
 * [ModelTrace] as a `ModelTrace.TraceEvent` source. The fields are the ones the JD01 fixture is read by:
 *
 *  - `runId` / `turn` / `phase` / `attempt` place the call in a run, a loop step ("turn" in the trace file's own
 *    vocabulary) and the logical attempt (`ModelCaller` may retry one step, and the adapter's HTTP layer may have
 *    its own attempts — the two are counted separately, never multiplied).
 *  - `firstTokenMs` is measured from the first *effective* output of the whole logical call: a keepalive comment, a
 *    `role`-only delta or an empty `choices: []` chunk is not output and does not reset the deadline.
 *  - `durationMs` is the whole logical call, including a back-off the adapter waited through.
 *  - `callIds` ties the reply's tool calls to the tool results the loop writes next, so an error result can be
 *    followed back to the call that caused it.
 */
data class MikaTraceEvent(
    val runId: String,
    val turn: Int,
    val phase: String,
    val attempt: Int,
    val model: String,
    val firstTokenMs: Long?,
    val durationMs: Long,
    val reasoning: String?,
    val reply: String?,
    val toolCalls: List<MikaToolCall>,
    val callIds: List<String>,
    val usage: MikaUsage?,
    val error: String?,
    val httpAttempts: Int,
    val imageCount: Int = 0,
) {
    /** Summary for logcat. Provider error details belong in the redacted trace. */
    internal val errorKind: String? get() = error?.substringBefore(':')
}

/** One assistant tool call as the model emitted it. `argumentsJson` is raw model text, never re-encoded. */
data class MikaToolCall(val id: String, val name: String, val argumentsJson: String)

data class MikaUsage(
    val inputTokens: Int,
    val outputTokens: Int,
    val cachedInputTokens: Int,
    val reasoningTokens: Int,
)
