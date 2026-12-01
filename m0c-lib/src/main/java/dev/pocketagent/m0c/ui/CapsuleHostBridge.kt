package dev.pocketagent.m0c.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** High-level execution phase rendered by the unified accessibility capsule host. */
enum class CapsulePhase {
    HIDDEN,
    RUNNING,
    PAUSED,
    WAITING_OWNER,
    TAKEOVER,
    COMPLETED,
    FAILED,
}

/** Side of the screen edge where the floating ball docks. */
enum class DockSide {
    START,
    END,
}

/** Follow-up message dispatch mode inside the capsule inline composer. */
enum class CapsuleFollowUpMode {
    STEER,
    QUEUE,
}

/** One step item displayed inside the expanded capsule card. */
data class CapsuleStep(
    val title: String,
    val detail: String = "",
    val done: Boolean = false,
    val current: Boolean = false,
)

/** One selectable option button offered to the user by the agent / obstacle flow. */
data class CapsuleOption(
    val id: String,
    val label: String,
    val primary: Boolean = false,
)

/**
 * Immutable UI state consumed by [OverlayHost] and pushed from `:appui` / `:agent` via [CapsuleHostBridge].
 */
data class CapsuleHostState(
    val phase: CapsulePhase = CapsulePhase.HIDDEN,
    val taskTitle: String = "",
    val currentAction: String = "",
    val elapsedLabel: String = "",
    val steps: List<CapsuleStep> = emptyList(),
    val options: List<CapsuleOption> = emptyList(),
    val canHandBack: Boolean = false,
    val handBackLabel: String = "",
    val statusMessage: String? = null,
    val paused: Boolean = false,
    val screenshotBytes: ByteArray? = null,
    val expanded: Boolean = false,
    val dockSide: DockSide = DockSide.END,
    val followUpMode: CapsuleFollowUpMode = CapsuleFollowUpMode.STEER,
    val fullscreenHidden: Boolean = false,
    val dimmed: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapsuleHostState) return false
        return phase == other.phase &&
            taskTitle == other.taskTitle &&
            currentAction == other.currentAction &&
            elapsedLabel == other.elapsedLabel &&
            steps == other.steps &&
            options == other.options &&
            canHandBack == other.canHandBack &&
            handBackLabel == other.handBackLabel &&
            statusMessage == other.statusMessage &&
            paused == other.paused &&
            screenshotBytes.contentEquals(other.screenshotBytes) &&
            expanded == other.expanded &&
            dockSide == other.dockSide &&
            followUpMode == other.followUpMode &&
            fullscreenHidden == other.fullscreenHidden &&
            dimmed == other.dimmed
    }

    override fun hashCode(): Int {
        var result = phase.hashCode()
        result = 31 * result + taskTitle.hashCode()
        result = 31 * result + currentAction.hashCode()
        result = 31 * result + elapsedLabel.hashCode()
        result = 31 * result + steps.hashCode()
        result = 31 * result + options.hashCode()
        result = 31 * result + canHandBack.hashCode()
        result = 31 * result + handBackLabel.hashCode()
        result = 31 * result + (statusMessage?.hashCode() ?: 0)
        result = 31 * result + paused.hashCode()
        result = 31 * result + (screenshotBytes?.contentHashCode() ?: 0)
        result = 31 * result + expanded.hashCode()
        result = 31 * result + dockSide.hashCode()
        result = 31 * result + followUpMode.hashCode()
        result = 31 * result + fullscreenHidden.hashCode()
        result = 31 * result + dimmed.hashCode()
        return result
    }
}

/** Callbacks invoked when the owner interacts with the unified accessibility capsule overlay. */
interface CapsuleCallbacks {
    fun onTogglePause() {}
    fun onStop() {}
    fun onHandBack() {}
    fun onSelectOption(optionId: String) {}
    fun onSendFollowUp(text: String, mode: CapsuleFollowUpMode) {}
    fun onCaptureScreenshot() {}
    fun onOpenApp() {}

    companion object {
        val NONE: CapsuleCallbacks = object : CapsuleCallbacks {}
    }
}

/**
 * Pure JVM state holder and callback dispatcher backing [OverlayHost] (F09).
 *
 * Designed so `:appui` (via [CapsuleHostBridge]) and unit tests can drive every capsule transition and
 * verify user actions (hand-back, option taps, steer/queue follow-up, double-tap screenshot, pause/stop)
 * without requiring Android WindowManager views.
 */
class CapsuleHostModel(
    initial: CapsuleHostState = CapsuleHostState(),
) {
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<CapsuleHostState> = _state.asStateFlow()

    @Volatile
    var callbacks: CapsuleCallbacks = CapsuleCallbacks.NONE

    fun publish(next: CapsuleHostState) {
        _state.update { current ->
            next.copy(
                dockSide = current.dockSide,
                expanded = next.expanded || current.expanded && next.phase != CapsulePhase.HIDDEN,
            )
        }
    }

    fun update(transform: (CapsuleHostState) -> CapsuleHostState) {
        _state.update(transform)
    }

    fun hide() {
        _state.update {
            it.copy(
                phase = CapsulePhase.HIDDEN,
                expanded = false,
                options = emptyList(),
                canHandBack = false,
                statusMessage = null,
            )
        }
    }

    fun setExpanded(expanded: Boolean) {
        _state.update { it.copy(expanded = expanded, dimmed = if (expanded) false else it.dimmed) }
    }

    fun toggleExpanded() {
        _state.update { it.copy(expanded = !it.expanded, dimmed = false) }
    }

    fun setDockSide(side: DockSide) {
        _state.update { it.copy(dockSide = side) }
    }

    fun setFollowUpMode(mode: CapsuleFollowUpMode) {
        _state.update { it.copy(followUpMode = mode) }
    }

    fun setFullscreenHidden(hidden: Boolean) {
        _state.update { it.copy(fullscreenHidden = hidden) }
    }

    fun setDimmed(dimmed: Boolean) {
        _state.update { it.copy(dimmed = dimmed) }
    }

    fun setScreenshot(pngBytes: ByteArray?) {
        _state.update { it.copy(screenshotBytes = pngBytes) }
    }

    fun dispatchHandBack(): Boolean {
        val cur = _state.value
        val allowed = cur.canHandBack ||
            cur.phase == CapsulePhase.TAKEOVER ||
            cur.phase == CapsulePhase.WAITING_OWNER
        if (!allowed) return false
        callbacks.onHandBack()
        return true
    }

    fun dispatchOption(optionId: String): Boolean {
        val cur = _state.value
        if (cur.options.none { it.id == optionId }) return false
        callbacks.onSelectOption(optionId)
        return true
    }

    fun dispatchFollowUp(
        rawText: String,
        mode: CapsuleFollowUpMode = _state.value.followUpMode,
    ): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return false
        callbacks.onSendFollowUp(trimmed, mode)
        return true
    }

    fun dispatchCaptureScreenshot() {
        callbacks.onCaptureScreenshot()
    }

    fun dispatchTogglePause() {
        callbacks.onTogglePause()
    }

    fun dispatchStop() {
        callbacks.onStop()
    }

    fun dispatchOpenApp() {
        callbacks.onOpenApp()
    }
}

/**
 * Public bridge exposed by `M0cService` for `:appui` to drive the single permission-free
 * `TYPE_ACCESSIBILITY_OVERLAY` capsule without requesting `SYSTEM_ALERT_WINDOW`.
 */
interface CapsuleHostBridge {
    val state: StateFlow<CapsuleHostState>
    fun bindCallbacks(callbacks: CapsuleCallbacks)
    fun publish(state: CapsuleHostState)
    fun update(transform: (CapsuleHostState) -> CapsuleHostState)
    fun updateScreenshot(pngBytes: ByteArray?)
    fun setFullscreenHidden(hidden: Boolean)
    fun setExpanded(expanded: Boolean)
    fun hide()
}

/** Default bridge implementation syncing [CapsuleHostModel] with the host rendering trigger. */
class DefaultCapsuleHostBridge(
    val model: CapsuleHostModel = CapsuleHostModel(),
    private val onStateChanged: (CapsuleHostState) -> Unit = {},
) : CapsuleHostBridge {
    override val state: StateFlow<CapsuleHostState> get() = model.state

    override fun bindCallbacks(callbacks: CapsuleCallbacks) {
        model.callbacks = callbacks
    }

    override fun publish(state: CapsuleHostState) {
        model.publish(state)
        onStateChanged(model.state.value)
    }

    override fun update(transform: (CapsuleHostState) -> CapsuleHostState) {
        model.update(transform)
        onStateChanged(model.state.value)
    }

    override fun updateScreenshot(pngBytes: ByteArray?) {
        model.setScreenshot(pngBytes)
        onStateChanged(model.state.value)
    }

    override fun setFullscreenHidden(hidden: Boolean) {
        model.setFullscreenHidden(hidden)
        onStateChanged(model.state.value)
    }

    override fun setExpanded(expanded: Boolean) {
        model.setExpanded(expanded)
        onStateChanged(model.state.value)
    }

    override fun hide() {
        model.hide()
        onStateChanged(model.state.value)
    }
}

/** Pure JVM edge-snapping and coordinate clamping helpers for the floating capsule window. */
object OverlayDockMath {
    fun resolveSnapDock(centerX: Int, screenWidth: Int): DockSide {
        if (screenWidth <= 0) return DockSide.END
        return if (centerX < screenWidth / 2) DockSide.START else DockSide.END
    }

    fun clampY(y: Int, viewHeight: Int, screenHeight: Int): Int {
        val maxY = (screenHeight - viewHeight).coerceAtLeast(0)
        return y.coerceIn(0, maxY)
    }

    fun clampX(x: Int, viewWidth: Int, screenWidth: Int): Int {
        val maxX = (screenWidth - viewWidth).coerceAtLeast(0)
        return x.coerceIn(0, maxX)
    }

    fun snapTargetX(dockSide: DockSide, screenWidth: Int, viewWidth: Int, marginPx: Int = 0): Int =
        when (dockSide) {
            DockSide.START -> marginPx.coerceAtLeast(0)
            DockSide.END -> (screenWidth - viewWidth - marginPx).coerceAtLeast(0)
        }
}
