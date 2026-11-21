package dev.pocketagent.m0c.display

import kotlinx.coroutines.flow.StateFlow

@JvmInline
value class DebugConnectionId(val value: String)

enum class DebugDisconnectReason {
    NETWORK_LOST,
    DEBUGGING_DISABLED,
    CONNECTION_TIMEOUT,

    /**
     * The pairing is fine; this app could not build its own shell to the phone's adbd.
     *
     * Separate from [CONNECTION_TIMEOUT] because that one is about an attempt that took too long, and telling an
     * owner who just paired successfully that it timed out is both wrong and unactionable.
     */
    LINK_FAILED,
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

    /**
     * Why the last pairing attempt ended without pairing, or null when there is nothing to explain.
     *
     * [state] already says the attempt is over — it goes back to Unpaired — but not *why*, so a page the owner is
     * still looking at could only fall silent: the device leg showed the five-minute window expiring with the page
     * going back to "未配对" while only the system notification explained it. This is that explanation, carried to
     * whoever is on the page.
     *
     * Null means "nothing to say": no attempt has ended, or the last one ended by pairing successfully. A new
     * [beginPairing] clears it for the same reason, so a stale "it expired" can never sit next to a fresh attempt.
     */
    val lastEnding: StateFlow<PairingNotice?>

    /**
     * Starts looking for the system's pairing service and, once found, asks the owner for the code.
     *
     * Non-suspending on purpose: the wait for a code is a person, not work, and it must survive the screen
     * being rotated or the app being backgrounded. The outcome arrives through [state] and a notification.
     */
    fun beginPairing()

    /** Stops any in-flight pairing attempt and drops the code. A no-op once [state] is Ready. */
    fun cancelPairing()

    /** User-initiated local pairing. Supports caller cancellation; the caller clears [code]. */
    suspend fun pair(port: Int, code: CharArray)

    /** Bounded reconnect for an existing pairing. A successful attempt mints a new connection ID. */
    suspend fun reconnect()

    /** Cancel any attempt and delete local pairing material before publishing Unpaired. */
    suspend fun forget()
}
