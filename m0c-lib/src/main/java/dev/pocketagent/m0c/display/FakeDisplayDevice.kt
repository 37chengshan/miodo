package dev.pocketagent.m0c.display

import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.engine.AppBlocklist
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** In-memory fixture for sequential host tests and previews. It never uses OS pairing or input. */
class FakeWirelessDebugging : WirelessDebugging {
    private val mutableState = MutableStateFlow<DebugConnectionState>(DebugConnectionState.Unpaired)
    override val state = mutableState.asStateFlow()

    private val mutableEnding = MutableStateFlow<PairingNotice?>(null)
    override val lastEnding = mutableEnding.asStateFlow()

    override suspend fun pair(port: Int, code: CharArray) {
        require(port in 1..65535 && code.size == 6 && code.all { it in '0'..'9' })
        if (state.value != DebugConnectionState.Unpaired && state.value != DebugConnectionState.AuthorizationRevoked) return
        mutableState.value = DebugConnectionState.Pairing
        connect()
    }

    /** Test hook: what a beginPairing() call did, so a test need not drive a service. */
    var beganPairing: Int = 0
        private set
    /** Test hook: the code a cancelled attempt would have dropped. */
    var cancelled: Int = 0
        private set

    override fun beginPairing() {
        beganPairing++
        // Same rule as the real link: a new attempt has nothing to explain yet.
        mutableEnding.value = null
        if (state.value == DebugConnectionState.Unpaired || state.value is DebugConnectionState.AuthorizationRevoked) {
            mutableState.value = DebugConnectionState.Pairing
        }
    }

    override fun cancelPairing() {
        cancelled++
        if (state.value == DebugConnectionState.Pairing) {
            mutableState.value = DebugConnectionState.Unpaired
            mutableEnding.value = PairingNotice.Cancelled
        }
    }

    /**
     * Test hook: drive the ending a run would produce (expired, failed), without a service or a clock.
     *
     * A fake that could only ever say "cancelled" would let a page test pass while the page had no way to show the
     * case it exists for — the window running out.
     */
    fun end(notice: PairingNotice) {
        mutableEnding.value = notice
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

    /** Screenshot hook: put the page in any state directly (fake mode only). */
    fun show(state: DebugConnectionState) {
        mutableState.value = state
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
    private var currentTask: DisplayAppTask? = null
    private var currentTaskDisplayId: Int? = null
    private var nextRootTaskId = 100

    override suspend fun create(connection: DebugConnectionId, spec: DisplaySpec): DisplayCreation {
        if (readyConnection() != connection) return DisplayCreation.Unavailable(DisplayFailure.DISCONNECTED)
        if (!helperAvailable) return DisplayCreation.Unavailable(DisplayFailure.HELPER_UNSUPPORTED)
        if (currentLease?.connection == connection) return DisplayCreation.Unavailable(DisplayFailure.DISPLAY_IN_USE)
        val lease = VirtualDisplayLease(displayId, UUID.randomUUID().toString(), connection)
        currentLease = lease
        currentTask = null
        currentTaskDisplayId = null
        return DisplayCreation.Created(lease)
    }

    override suspend fun launch(lease: VirtualDisplayLease, component: LaunchComponent): DisplayLaunch {
        if (lease != currentLease || readyConnection() != lease.connection) {
            return DisplayLaunch.Refused(DisplayFailure.DISCONNECTED)
        }
        if (AppBlocklist.blocked(component.packageName)) {
            return DisplayLaunch.Refused(DisplayFailure.BLOCKED_APP)
        }
        val task = DisplayAppTask(nextRootTaskId++, component.packageName)
        currentTask = task
        currentTaskDisplayId = lease.displayId
        return DisplayLaunch.Visible(task)
    }

    override suspend fun moveTask(
        lease: VirtualDisplayLease,
        task: DisplayAppTask,
        direction: TaskMoveDirection,
    ): DisplayTaskMove {
        if (lease != currentLease || readyConnection() != lease.connection || task != currentTask) {
            return DisplayTaskMove.Refused
        }
        val source = if (direction == TaskMoveDirection.ToForeground) lease.displayId else MAIN_DISPLAY_ID
        val destination = if (direction == TaskMoveDirection.ToForeground) MAIN_DISPLAY_ID else lease.displayId
        if (currentTaskDisplayId != source) return DisplayTaskMove.Refused
        currentTaskDisplayId = destination
        return DisplayTaskMove.Moved(destination)
    }

    override suspend fun capturePreviewPng(lease: VirtualDisplayLease): ByteArray? = null

    override suspend fun close(lease: VirtualDisplayLease) {
        if (lease != currentLease) return
        currentLease = null
        currentTask = null
        currentTaskDisplayId = null
    }

    private fun readyConnection(): DebugConnectionId? =
        (debugging.state.value as? DebugConnectionState.Ready)?.id
}
