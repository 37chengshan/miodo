/*
 * The adapter's half of M9; the book itself is [dev.pocketagent.agent.usage.UsageBook].
 *
 * Mika's own metering lives in its model layer (core/.../usage/UsageLedger.kt, `UsageSink.record(source, usage,
 * httpAttempts)`), and that is the shape this file matches: one call, one attempt id, one entry.
 * See NOTICE for the Apache-2.0 / MIT provenance of the concept.
 */
package dev.pocketagent.agent.usage

import dev.pocketagent.agent.mika.MikaTraceEvent
import dev.pocketagent.agent.mika.MikaUsage

/**
 * Turns one [MikaTraceEvent] into one book entry, or null when the event is not a call that could cost anything.
 *
 * One rule, and it is the honest one: **every row the adapter emits is one request**. That includes the three shapes
 * that report no token block — an error row (a refused key is still a request), B3's finished-but-empty reply, and a
 * cancelled call (a Stop during a request leaves a request in flight). Each is recorded with
 * [UsageCost.callsWithoutUsage], so the page can say "N calls, M of them reported no usage" instead of quietly
 * adding zeroes and calling the total a bill.
 *
 * The only row not recorded is one with **no attempt number**: it cannot be deduplicated, and a book that might count
 * one attempt twice is worse than one that misses a row the trace still holds.
 *
 * The run id comes from the event when it has one (F5 fills it), else from [fallbackRunId]: a test that only exercises
 * the mapping should not need to know about runs.
 */
internal object MikaUsageRecord {

    /**
     * The entry for [event], or null when it is not a recordable call.
     *
     * [attemptId] is built from the run, the turn and the attempt, which are the three coordinates the trace already
     * uses; the same call reported twice (a success callback and a terminal one) therefore collides by construction.
     */
    fun of(
        event: MikaTraceEvent,
        fallbackRunId: String,
        accountId: String,
        providerId: String,
        role: String = "main",
        onVisibleTextOnly: Boolean = false,
        requestId: String? = null,
    ): Pair<UsageWho, UsageCost>? {
        if (event.attempt <= 0) return null
        if (onVisibleTextOnly) return null

        val runId = event.runId.ifEmpty { fallbackRunId }
        val who = UsageWho(
            runId = runId.takeIf { it.isNotEmpty() },
            requestId = requestId,
            accountId = accountId,
            providerId = providerId,
            model = event.model,
            role = role,
            attemptId = "$runId/${event.turn}/${event.attempt}",
            usageMissing = event.usage == null,
        )
        return who to costOf(event.usage)
    }

    /** The transport's usage as a [UsageCost]; a null block is one call with no tokens, not no call. */
    fun costOf(usage: MikaUsage?): UsageCost = UsageCost(
        inputTokens = usage?.inputTokens ?: 0,
        outputTokens = usage?.outputTokens ?: 0,
        cachedInputTokens = usage?.cachedInputTokens ?: 0,
        reasoningTokens = usage?.reasoningTokens ?: 0,
        calls = 1,
        callsWithoutUsage = if (usage == null) 1 else 0,
    )
}
