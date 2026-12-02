/*
 * The production construction of Mika's model. It lives beside the adapter rather than inside EngineSession so the
 * chain-walking and attribution halves can be driven with fake origins; the session still owns when a run starts.
 */
package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import dev.pocketagent.agent.NetworkStallState
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.ModelRunSnapshot
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.secrets.PlannerCredential

/**
 * Builds the model one Mika run uses: the snapshot's **whole chain**, not its main entry alone.
 *
 * P1-2: the snapshot already carries main plus the owner's fallbacks, each with its own reasoning level. Before this,
 * the run factory took only `snapshot.main`, so the two fallback slots the page draws were never reached by a real
 * task — a 429 ended the run while the owner's backups sat configured and unused.
 *
 * Every member is a [RoleBinding.Ready] frozen when the run starts (address, wire format, credential slot, level),
 * and the credential itself is read at the moment a member is tried. A member whose slot cannot be read right now is
 * left out of the chain: sending it would be a second failure for a configuration problem, and the next slot may still
 * answer. Authentication failures are **not** failover here — [FailoverChatModel] asks [MikaFailover], which reports
 * them, because the same key is wrong wherever it is sent.
 */
internal object MikaModelChain {

    fun build(
        snapshot: ModelRunSnapshot,
        /** The account's own credential slot, read fresh for each member; null when it cannot be read now. */
        credentialOf: (RoleBinding.Ready) -> PlannerCredential?,
        caps: Capabilities,
        /** Called with each readable key so the trace can redact it if it ever appears in an error. */
        redact: (String) -> Unit = {},
        onVisibleText: ((String) -> Unit)? = null,
        onReasoningPiece: ((String) -> Unit)? = null,
        onStallStateChanged: ((NetworkStallState?) -> Unit)? = null,
        clientFactory: ((ModelSettings, PlannerCredential) -> ChatClient)? = null,
        onEvent: (RoleBinding.Ready, MikaTraceEvent) -> Unit = { _, _ -> },
        onUsage: ((RoleBinding.Ready, MikaTraceEvent) -> Unit)? = null,
        context: () -> MikaRunContext = { MikaRunContext.NONE },
        now: () -> Long = System::currentTimeMillis,
    ): FailoverChatModel {
        val chain = snapshot.chain.filter { credentialOf(it) != null }
        return FailoverChatModel(
            chain = chain,
            clientFor = { member, depth ->
                val key = credentialOf(member) ?: return@FailoverChatModel null
                redact(key.value)
                val settings = member.asSettings(depth)
                clientFactory?.invoke(settings, key)
                    ?: ProviderClients.createForAgentLoop(settings, key, onStallStateChanged = onStallStateChanged)
            },
            caps = caps,
            onVisibleText = onVisibleText,
            onReasoningPiece = onReasoningPiece,
            onEvent = onEvent,
            onUsage = onUsage,
            context = context,
            now = now,
            onStallStateChanged = onStallStateChanged,
        )
    }

    /**
     * Which role a chain member plays in a request: `main` for the snapshot's main pair, `fallback` otherwise.
     *
     * A word rather than an enum in the book, matching the existing rows (`main`/`planner`). Two equal pairs in the
     * chain are one model and one level, so naming the first occurrence main is the truthful answer.
     */
    fun roleOf(member: RoleBinding.Ready, snapshot: ModelRunSnapshot): String {
        val main = snapshot.main as? RoleBinding.Ready ?: return "fallback"
        return if (member.accountId == main.accountId && member.modelId == main.modelId) "main" else "fallback"
    }
}
