package dev.pocketagent.m0c.display

import dev.pocketagent.contracts.MAIN_DISPLAY_ID

data class DisplaySpec(val width: Int, val height: Int, val densityDpi: Int) {
    init {
        require(width > 0 && height > 0 && densityDpi > 0)
    }
}

data class VirtualDisplayLease(
    val displayId: Int,
    val leaseId: String,
    val connection: DebugConnectionId,
) {
    init {
        require(displayId > MAIN_DISPLAY_ID && leaseId.isNotBlank())
    }
}

data class LaunchComponent(val packageName: String, val className: String)

/** Only the trusted launcher may resolve the package's isolated Android root task. */
data class DisplayAppTask(val rootTaskId: Int, val packageName: String)

enum class TaskMoveDirection { ToForeground, ToVirtual }

sealed interface DisplayTaskMove {
    data class Moved(val displayId: Int) : DisplayTaskMove
    data object Refused : DisplayTaskMove
    data object Uncertain : DisplayTaskMove
}

enum class DisplayFailure {
    DISCONNECTED,
    HELPER_UNSUPPORTED,
    DISPLAY_IN_USE,
    LAUNCH_DENIED,
    BLOCKED_APP,
}

sealed interface DisplayCreation {
    data class Created(val lease: VirtualDisplayLease) : DisplayCreation
    data class Unavailable(val reason: DisplayFailure) : DisplayCreation
}

sealed interface DisplayLaunch {
    /** A readable window for the requested package was verified on this lease's display. */
    data class Visible(val movableTask: DisplayAppTask? = null) : DisplayLaunch
    /** The attempt is known to have had no effect. */
    data class Refused(val reason: DisplayFailure) : DisplayLaunch
    /** The app may have started on either display. Route changes require owner reconciliation. */
    data object Uncertain : DisplayLaunch
}

/** S2. Implementations validate lease ownership; the action loop only receives the S3 engine. */
interface VirtualDisplayDevice {
    suspend fun create(connection: DebugConnectionId, spec: DisplaySpec): DisplayCreation

    /** Accepts a component resolved by the trusted launcher, after own-UI and package checks. */
    suspend fun launch(lease: VirtualDisplayLease, component: LaunchComponent): DisplayLaunch

    /** S2 only. Requires paused dispatch and an owner-authorized move of the exact root task. */
    suspend fun moveTask(
        lease: VirtualDisplayLease,
        task: DisplayAppTask,
        direction: TaskMoveDirection,
    ): DisplayTaskMove

    /** Vetted PNG for this lease. Ambiguous provenance or protected UI yields null. */
    suspend fun capturePreviewPng(lease: VirtualDisplayLease): ByteArray?

    /** Idempotent. A stale lease cannot close a replacement display. */
    suspend fun close(lease: VirtualDisplayLease)
}
