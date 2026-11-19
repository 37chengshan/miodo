package dev.pocketagent.m0c.display

import kotlinx.coroutines.flow.StateFlow

@JvmInline
value class DebugConnectionId(val value: String)

enum class DebugDisconnectReason {
    NETWORK_LOST,
    DEBUGGING_DISABLED,
    CONNECTION_TIMEOUT,
}

sealed interface DebugConnectionState {
    data object Unpaired : DebugConnectionState
    data object AuthorizationRevoked : DebugConnectionState
    data object Pairing : DebugConnectionState
    data object Connecting : DebugConnectionState
    data class Ready(val id: DebugConnectionId) : DebugConnectionState
    data class Disconnected(val reason: DebugDisconnectReason) : DebugConnectionState
}

/** S1. Raw shell, pairing credentials and endpoint discovery stay behind this port. */
interface WirelessDebugging {
    val state: StateFlow<DebugConnectionState>

    /** User-initiated local pairing. Supports caller cancellation; the caller clears [code]. */
    suspend fun pair(port: Int, code: CharArray)

    /** Bounded reconnect for an existing pairing. A successful attempt mints a new connection ID. */
    suspend fun reconnect()

    /** Cancel any attempt and delete local pairing material before publishing Unpaired. */
    suspend fun forget()
}
