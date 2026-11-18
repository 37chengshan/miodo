package dev.pocketagent.appui.voice

import android.content.Context
import dev.pocketagent.agent.AgentSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The spoken call outlives the page that opened it.
 *
 * A call runs in a foreground service so it can go on with the screen off or another app in front, so the
 * [CallSession] cannot live in composition: a rotation or a trip to the home screen would drop the only
 * reference while the service kept the microphone. It lives here, next to the one agent session, with a
 * scope of its own; the chat page only binds to it and redraws the panel when it comes back.
 */
object CallHolder {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var call: CallSession? = null
    private var owner: AgentSession? = null

    private val _refusal = MutableStateFlow<CallSession.Refusal?>(null)
    /** The last reason a call did not start, until the page has said it ([consumeRefusal]). */
    val refusal: StateFlow<CallSession.Refusal?> = _refusal.asStateFlow()

    fun get(context: Context, session: AgentSession): CallSession {
        val held = call
        if (held != null && owner === session) return held
        // A different agent session (a test, or a reset holder): the old call belonged to it.
        held?.end()
        return CallSession(context.applicationContext, scope, session, onRefused = { _refusal.value = it })
            .also { call = it; owner = session }
    }

    fun consumeRefusal() { _refusal.value = null }
}
