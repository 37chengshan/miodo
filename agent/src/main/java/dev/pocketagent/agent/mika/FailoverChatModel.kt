/*
 * The chain shape follows wangzan101/Mika's `settings/ProviderStore.kt` fallback list (Apache-2.0, commit
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763) and this repo's `ProviderFailover` / `Failover` pair, which own the
 * retryable-or-not rule. Nothing here re-states that rule.
 */
package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.Failover
import dev.pocketagent.model.FailoverDecision
import dev.pocketagent.model.FailureKind
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.model.ThinkingDepth
import kotlin.coroutines.cancellation.CancellationException

/**
 * M4: one role's models, tried in the owner's order — the main model, then its fallbacks.
 *
 * The rule for *whether* to move on is not here: it is [ProviderFailover], which reads this app's own [ModelFailure]
 * table, and [Failover], which owns the switch record. This class is the part that needs a client — building one for
 * the next model and running the same request against it. That split is what makes this engine's failover and the old
 * one's the same behaviour rather than two that agree today.
 *
 * Every member is a [RoleBinding.Ready], i.e. an address **and** the slot its credential is read from, resolved once
 * when the run started. A cancelled call never moves on: the owner stopped it, so no provider is worth trying.
 */
class FailoverChatModel(
    /** The chain: main first, then the fallbacks, frozen when the run started. */
    private val chain: List<RoleBinding.Ready>,
    /** How to build a client for one member; null when that account's key cannot be read right now. */
    private val clientFor: (RoleBinding.Ready, ThinkingDepth) -> ChatClient?,
    /** Mika's capabilities for every member: this is the same app asking the same shapes. */
    private val caps: Capabilities,
    private val timeoutMs: Long = 60_000,
    /** Every non-empty visible text piece, for the UI's live line. */
    private val onVisibleText: ((String) -> Unit)? = null,
    /** F13: live reasoning piece callback forwarded to each chain member's [MikaChatModel]. */
    private val onReasoningPiece: ((String) -> Unit)? = null,
    /**
     * One row per logical call, **with the chain member that produced it**.
     *
     * The member is not decoration: the trace and the usage book must name the account and model that actually
     * received the request, and after a failover that is not the role's first entry. Passing it here is what keeps the
     * caller from re-reading the current configuration when the answer arrives (the P1-3 defect).
     */
    private val onEvent: (RoleBinding.Ready, MikaTraceEvent) -> Unit = { _, _ -> },
    /** The same row for the book, after [onEvent]; see [MikaChatModel.onUsage]'s contract. */
    private val onUsage: ((RoleBinding.Ready, MikaTraceEvent) -> Unit)? = null,
    private val context: () -> MikaRunContext = { MikaRunContext.NONE },
    private val now: () -> Long = System::currentTimeMillis,
    private val onStallStateChanged: ((dev.pocketagent.agent.NetworkStallState?) -> Unit)? = null,
) : StreamingChatModel {

    override val capabilities: Capabilities get() = caps

    /** What the last call actually used: the account/model that answered. */
    @Volatile
    var lastUsed: RoleBinding.Ready? = null
        private set

    /** The switch record for the last call, in [Failover.record]'s own form: ids and a reason word, never a key. */
    @Volatile
    var lastSwitch: String? = null
        private set

    /** Every member this run actually attempted, in order, for the trace. Ids only: no key, no URL. */
    @Volatile
    var attempted: List<String> = emptyList()
        private set

    /** The client in flight of the model currently being asked; cancelling it stops the call. */
    @Volatile
    private var delegate: MikaChatModel? = null

    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
        send(system, messages, tools, onText = null)

    override suspend fun completeStreaming(
        system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
    ): ModelReply = send(system, messages, tools, onText)

    /** Stops the call in flight. Mika's loop then sees the cancellation and ends without another request. */
    fun cancel() {
        delegate?.cancel()
    }

    private suspend fun send(
        system: String,
        messages: List<Message>,
        tools: List<ToolSpec>,
        onText: ((String) -> Unit)?,
    ): ModelReply {
        if (chain.isEmpty()) throw ModelError.BadResponse("no model is configured for this role")
        val tried = LinkedHashSet<String>()
        lastSwitch = null
        var firstFailure: Throwable? = null
        while (true) {
            val member = chain.firstOrNull { it.fingerprint() !in tried }
                ?: throw(firstFailure ?: ModelError.BadResponse("every model in the chain failed"))
            tried += member.fingerprint()
            attempted = tried.toList()
            val depth = member.thinkingDepth ?: ThinkingDepth.Fast
            val client = clientFor(member, depth)
            if (client == null) {
                // No readable key for this member: a configuration problem, not an outage, so it is reported the way a
                // 401 is rather than walked past — the next member would fail identically.
                throw(firstFailure ?: ModelError.BadResponse("no key for this model"))
            }
            val model = MikaChatModel(
                client = client,
                name = member.modelId,
                caps = caps,
                timeoutMs = timeoutMs,
                streams = ProviderClients.supportsStreaming(member.asSettings(depth)),
                onVisibleText = onVisibleText,
                onReasoningPiece = onReasoningPiece,
                onEvent = { event -> onEvent(member, event) },
                onUsage = onUsage?.let { sink -> { event -> sink(member, event) } },
                context = context,
                now = now,
            )
            delegate = model
            try {
                val reply = if (onText != null) model.completeStreaming(system, messages, tools, onText)
                else model.complete(system, messages, tools)
                lastUsed = member
                onStallStateChanged?.invoke(null)
                return reply
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                if (firstFailure == null) firstFailure = failure
                if (MikaFailover.decide(failure) != FailoverDecision.NEXT_PROVIDER) throw failure
                // The end of the chain reports the **first** reason, as the old planner does: "the last provider also
                // failed" is not the sentence the owner can act on, and it hides the one that names their problem.
                val next = chain.firstOrNull { it.fingerprint() !in tried } ?: throw firstFailure!!
                // One record per switch, key-free and URL-free by construction: ids and a reason word only.
                MikaFailover.kind(failure)?.let { kind ->
                    lastSwitch = Failover.record(member.profile(), next.profile(), kind)
                }
                onStallStateChanged?.invoke(
                    dev.pocketagent.agent.NetworkStallState(
                        phase = dev.pocketagent.agent.NetworkStallPhase.Reconnecting,
                        waitedSeconds = 0,
                        retryCount = tried.size,
                        detail = next.modelId,
                    ),
                )
            } finally {
                delegate = null
            }
        }
    }
}

/** `accountId:modelId`, what the trace and the switch line name a member by. */
internal fun RoleBinding.Ready.fingerprint(): String = "$accountId:$modelId"

/** Two throwaway descriptors so the switch wording stays [Failover.record]'s, never a second copy of it. */
internal fun RoleBinding.Ready.profile() = dev.pocketagent.model.ProviderProfile(
    id = fingerprint(),
    name = accountId,
    flavor = dev.pocketagent.model.Providers.spec(providerId).flavor,
    baseUrl = baseUrl,
    model = modelId,
)

/** The settings one call to this member is made with, carrying the owner's own level and vision declaration. */
internal fun RoleBinding.Ready.asSettings(depth: ThinkingDepth) = dev.pocketagent.model.ModelSettings(
    provider = providerId,
    baseUrl = baseUrl,
    model = modelId,
    thinkingDepth = depth,
    vision = vision,
    // P1-2: each chain member carries its own role's chosen level. Reading the main level for every member (or none
    // at all, as `asSettings` did before) silently dropped the fallback's chip on the exact request the owner set it
    // for; the adapter bakes this value into the client, so it has to be here.
    reasoningLevel = reasoningLevel,
)
