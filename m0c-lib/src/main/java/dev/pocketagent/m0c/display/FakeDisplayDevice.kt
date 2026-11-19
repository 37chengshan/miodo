package dev.pocketagent.m0c.display

import dev.pocketagent.engine.AppBlocklist
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** In-memory fixture for sequential host tests and previews. It never uses OS pairing or input. */
class FakeWirelessDebugging : WirelessDebugging {
    private val mutableState = MutableStateFlow<DebugConnectionState>(DebugConnectionState.Unpaired)
    override val state = mutableState.asStateFlow()

    override suspend fun pair(port: Int, code: CharArray) {
        require(port in 1..65535 && code.size == 6 && code.all { it in '0'..'9' })
        if (state.value != DebugConnectionState.Unpaired && state.value != DebugConnectionState.AuthorizationRevoked) return
        mutableState.value = DebugConnectionState.Pairing
        connect()
    }

    override suspend fun reconnect() {
        if (state.value is DebugConnectionState.Disconnected) connect()
    }

    override suspend fun forget() {
        mutableState.value = DebugConnectionState.Unpaired
    }

    fun disconnect(reason: DebugDisconnectReason) {
        if (state.value is DebugConnectionState.Ready) {
            mutableState.value = DebugConnectionState.Disconnected(reason)
        }
    }

    fun revokeAuthorization() {
        mutableState.value = DebugConnectionState.AuthorizationRevoked
    }

    private fun connect() {
        mutableState.value = DebugConnectionState.Connecting
        mutableState.value = DebugConnectionState.Ready(DebugConnectionId(UUID.randomUUID().toString()))
    }
}

class FakeVirtualDisplayDevice(
    private val debugging: WirelessDebugging,
    private val displayId: Int = 4,
    private val helperAvailable: Boolean = true,
) : VirtualDisplayDevice {
    private var currentLease: VirtualDisplayLease? = null

    override suspend fun create(connection: DebugConnectionId, spec: DisplaySpec): DisplayCreation {
        if (readyConnection() != connection) return DisplayCreation.Unavailable(DisplayFailure.DISCONNECTED)
        if (!helperAvailable) return DisplayCreation.Unavailable(DisplayFailure.HELPER_UNSUPPORTED)
        if (currentLease?.connection == connection) return DisplayCreation.Unavailable(DisplayFailure.DISPLAY_IN_USE)
        val lease = VirtualDisplayLease(displayId, UUID.randomUUID().toString(), connection)
        currentLease = lease
        return DisplayCreation.Created(lease)
    }

    override suspend fun launch(lease: VirtualDisplayLease, component: LaunchComponent): DisplayLaunch {
        if (lease != currentLease || readyConnection() != lease.connection) {
            return DisplayLaunch.Refused(DisplayFailure.DISCONNECTED)
        }
        if (AppBlocklist.blocked(component.packageName)) {
            return DisplayLaunch.Refused(DisplayFailure.BLOCKED_APP)
        }
        return DisplayLaunch.Visible
    }

    override suspend fun capturePreviewPng(lease: VirtualDisplayLease): ByteArray? = null

    override suspend fun close(lease: VirtualDisplayLease) {
        if (lease == currentLease) currentLease = null
    }

    private fun readyConnection(): DebugConnectionId? =
        (debugging.state.value as? DebugConnectionState.Ready)?.id
}
