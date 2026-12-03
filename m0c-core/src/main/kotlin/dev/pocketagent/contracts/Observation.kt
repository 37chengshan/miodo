package dev.pocketagent.contracts

const val MAIN_DISPLAY_ID = 0

/**
 * Pixel bounds of an [Element] in screen coordinates.
 *
 * Data-only: no platform types leak into the execution contract.
 */
data class Bounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    init {
        require(right >= left) { "right < left" }
        require(bottom >= top) { "bottom < top" }
    }

    companion object {
        /**
         * Null for a rectangle the platform turned inside out: a row scrolled past its list's edge still says
         * "visible" and answers with its bottom above its top. One such node threw away the whole screen it was on,
         * on every read ("I cannot read the screen", 5560, 11-24).
         */
        fun orNull(left: Int, top: Int, right: Int, bottom: Int): Bounds? =
            if (right < left || bottom < top) null else Bounds(left, top, right, bottom)
    }
}

/** Semantic role of an [Element]. Never an `AccessibilityNodeInfo`. */
enum class ElementRole {
    TEXT,
    EDIT_TEXT,
    BUTTON,
    IMAGE,
    LIST_ITEM,
    CHECKBOX,
    OTHER,
}

/**
 * One addressable element of an [Observation].
 *
 * [ref] is opaque to the contract: the observation backend generates it and the
 * input backend resolves it. [label] is the visible text; [value] is the current
 * editable content. [sensitive] is the backend's own classification (for example
 * a password field); it is advisory, the engine still applies [SensitivityRules].
 *
 * [sensitiveField] is not advisory: it marks a **credential field** — a password
 * input, or a one-time-code input the backend recognized. Two invariants come with
 * it, and both are enforced by the backend that produced the element:
 * [value] is null (the entered text never enters an observation, a journal line or
 * a model prompt), and the engine refuses to write into the field at all
 * (`sensitive_field`), with no approval that can override the refusal.
 */
data class Element(
    val ref: String,
    val role: ElementRole,
    val label: String? = null,
    val value: String? = null,
    val sensitive: Boolean = false,
    val pkg: String,
    val windowId: Int,
    val bounds: Bounds,
    val visible: Boolean = true,
    val actionable: Boolean = true,
    val sensitiveField: Boolean = false,
    val displayId: Int = MAIN_DISPLAY_ID,
    /** A stable conversation or message marker from a trusted chat integration, separate from the node ref. */
    val chatEvidence: String? = null,
    /**
     * Whether the platform says this node accepts a scroll (TOOLS-1124 c11 requirement 3).
     *
     * The model was scrolling `search_action_bar` — a bar — because nothing in the node list told it which rows were
     * lists. This is that fact, and it changes no rule: the device layer still picks a scrollable ancestor when the
     * named node cannot scroll, so a model that ignores this flag still works.
     *
     * Defaulted to false, so every existing producer and test is unchanged.
     */
    val scrollable: Boolean = false,
    /**
     * b20: the control's own state, so the model can see "Wi-Fi is on" instead of guessing.
     *
     * The measured failure: two runs of one task answered Clock once and Alarm once, because nothing in the node list
     * said which tab was selected. Mika reads the same four fields
     * (`ScreenReader.kt:125`: checkable/checked/selected/enabled/focused) but never renders them; PhoneGo hands the
     * model the raw `checked`/`selected`/`enabled` attributes. We do what both do at the source and what only PhoneGo
     * did for the model: carry the state and put it in the line.
     *
     * [checkable] with [checked] null is a platform partial state (a checklist row with some items on); a control that
     * is not checkable has no [checked]. All defaulted, so every existing producer is unchanged.
     */
    val checkable: Boolean = false,
    val checked: Boolean? = null,
    val selected: Boolean = false,
    /** False is a disabled control. True is the norm and carries no information, so it is not rendered. */
    val enabled: Boolean = true,
    val focused: Boolean = false,
    /**
     * The platform's short state sentence ("On", "Not selected"), same cleaning path as [label].
     *
     * Never for a [sensitiveField]: the sentence can name what the field holds. See `StateLine`.
     */
    val stateDescription: String? = null,
    /**
     * The control's own hint text (a field's placeholder, a button's tooltip line), when it has one.
     *
     * Mika keeps this as [dev.pocketagent.m0c.ElementCollect]'s `UiElement.hint`/`placeholder`
     * (`ScreenReader.kt:99`, `:104`) and it is exactly what the JD search box had and the model did not: the input
     * area was an unnamed clickable `ViewGroup` whose child text said "可口可乐330ml24瓶", and the hint is the other
     * half of "this is where a query goes".
     *
     * Not the label: [label] is what the control *is* after the hint/label rules resolve it, and a row whose only
     * words are a placeholder is labelled by that placeholder. This field keeps the fact that it *was* a hint.
     */
    val hint: String? = null,
    /**
     * Whether the control is a search input by its own semantics (Mika `ScreenReader.kt:104`: the platform's search
     * field class; `UiElement.searchField`).
     *
     * One fact, one use: the prompt names it so a model hunting for "the search box" is not left to guess between an
     * unnamed container and a magnifier button.
     */
    val searchField: Boolean = false,
    /**
     * Whether the platform reports range/progress semantics (`RangeInfo`, `ACTION_SET_PROGRESS`, `SeekBar`, `Slider`).
     *
     * Used by read-only task enforcement so first-tap/drag mutations on sliders (e.g. font-size scale) are blocked
     * before physical dispatch without guessing from localized labels alone.
     */
    val rangeControl: Boolean = false,
    val discreteRange: DiscreteRange? = null,
)

/** Integral steps exposed by a platform slider. Continuous/percentage ranges do not establish ordinal levels. */
data class DiscreteRange(val min: Int, val max: Int, val current: Int) {
    val level: Long get() = current.toLong() - min + 1L
    val levels: Long get() = max.toLong() - min + 1L

    companion object {
        fun fromPlatform(min: Float, max: Float, current: Float): DiscreteRange? {
            if (max <= min || current !in min..max) return null
            if (listOf(min, max, current).any { !it.isFinite() || it.toInt().toDouble() != it.toDouble() }) return null
            return DiscreteRange(min.toInt(), max.toInt(), current.toInt())
        }
    }
}

/** Kind of window an [Observation] can see. */
enum class WindowType {
    /** A normal application window. */
    APPLICATION,

    /** The soft keyboard. */
    INPUT_METHOD,

    /** System UI such as the credential prompt or permission dialogs. */
    SYSTEM,

    /** An overlay owned by pocket-agent (the capsule). */
    ACCESSIBILITY_OVERLAY,
}

/** A window reported by the observation backend. */
data class Window(
    val pkg: String,
    val type: WindowType,
    /**
     * True when the window belongs to pocket-agent itself. Own windows are
     * usually filtered out of [Observation.elements]; `ownedByUs` keeps the fact
     * that they existed so the engine can reason about foreground transitions.
     */
    val ownedByUs: Boolean = false,
    /**
     * Fully qualified component name of the activity that owns this window, when the
     * backend can resolve it (for example `dev.pocketagent.appui/.inbox.InboxActivity`).
     * Null means "not resolvable" and is treated as unknown by the engine.
     */
    val activity: String? = null,
    /** Platform window id; matches [Element.windowId] for elements of this window. */
    val windowId: Int = 0,
    val displayId: Int = MAIN_DISPLAY_ID,
    /** Optional window bounds in display pixels when supplied by the observation backend. */
    val bounds: Bounds? = null,
)

/** Result of probing one device capability the task needs (accessibility, IME, ...). */
enum class CapabilityStatus {
    AVAILABLE,
    UNAVAILABLE,
    PROTECTED,
    TEMPORARILY_UNAVAILABLE,
    DISCONNECTED,
}

/** One capability probe result, carried inside [Observation]. */
data class Capability(
    val name: String,
    val status: CapabilityStatus,
    val detail: String? = null,
)

/**
 * Immutable snapshot of what the agent could observe at one instant.
 *
 * [generation] is monotonic per task and is what [ActionRequest.observationGeneration]
 * refers to. [windows] are listed bottom-to-top, so the last non-owned
 * [WindowType.APPLICATION] window is the foreground app. Own-UI windows (capsule,
 * approval activity) and the system credential UI are intentionally absent from
 * [elements]; targets pointing at them are rejected by the dispatch gate as
 * `own_ui`.
 */
data class Observation(
    val taskId: String,
    val epoch: Long,
    val capturedAt: Long,
    val generation: Long,
    /** Device-content version; bumped on every received invalidation. */
    val contentVersion: Long = 0L,
    /** Observation-backend incarnation; generations are compared only within one. */
    val incarnation: String = "default",
    val windows: List<Window>,
    val elements: List<Element>,
    /**
     * Why this observation has no usable tree, when the backend can name it.
     *
     * A window whose `root` the accessibility service was never handed is not "no screen": the window is there,
     * WeChat's page is drawn, and the read has a cause the owner can act on. The platform-provided reason travels
     * here so the loop can end with that cause instead of spending its blind allowance and reporting NO_VIEW.
     */
    val treeProblem: String? = null,
    val capabilities: List<Capability> = emptyList(),
    /** Current IME action key, when the backend can observe it. */
    val imeKey: Element? = null,
    /**
     * True when the window the agent would act on belongs to an app on [dev.pocketagent.engine.AppBlocklist]
     * (banks, wallets, password managers). [elements] is then empty — the engine does not read a blocked app's
     * screen at all — and any action aimed at that package is refused as `blocked_app`.
     */
    val blockedApp: Boolean = false,
    /** The single display from which the backend captured this snapshot. */
    val displayId: Int = MAIN_DISPLAY_ID,
    /**
     * The frame this observation was drawn from, when one was kept.
     *
     * Null is the normal case: the loop reads trees, not pictures, and a frame costs a capture. It is populated
     * by the text fallback (a page with no tree) and by anything that already had to capture the display, because
     * capturing twice for one observation would be the waste this field exists to avoid.
     *
     * The frame is **not** part of the stamp: two observations of an unchanged screen may carry different bytes
     * (a blinking caret), and the step's movement check must not fail because of that.
     */
    val frame: FrameSample? = null,
    /**
     * Which read produced this observation: `tree`, `ocr`, or null for a caller that does not say.
     *
     * The channel is a fact the gate and the send proof need: an OCR element has no platform node behind it, so
     * a tap must be a coordinate tap and a title/draft proof has to read pixels rather than accessibility attributes.
     */
    val channel: String? = null,
    /**
     * The message box found in an OCR read, when the tree has no editable node.
     *
     * OCR sees the draft's words and its bounds, not whether the pixels belong to an editor. The adapter that read
     * the picture names the single bottom-area line that is the input, so [ObservationFacts.inputElement] can
     * return it without teaching every caller to guess from geometry.
     */
    val ocrInput: Element? = null,
) {
    fun stamp(): ObservationStamp =
        ObservationStamp(taskId, epoch, displayId, incarnation, generation, contentVersion)

    fun isOnDisplay(expectedDisplayId: Int): Boolean =
        expectedDisplayId >= MAIN_DISPLAY_ID && displayId == expectedDisplayId &&
            windows.all { it.displayId == expectedDisplayId } &&
            elements.all { it.displayId == expectedDisplayId } &&
            (imeKey == null || imeKey.displayId == expectedDisplayId)
}

/** Identity of the immutable snapshot used to bind one model proposal. */
/**
 * A captured frame, and whether it may leave the phone.
 *
 * Screenshots may now be shown to a vision model, with exceptions the owner set (2026-11-19): payment, password
 * and system-auth pages, a black FLAG_SECURE capture, an app on the blocklist, and a screen holding a sensitive
 * field. The *judgement* belongs next to the capture, once: a caller that re-derives it will drift from this rule,
 * and the cost of drifting is sending a payment screen to a model.
 */
data class FrameSample(
    /** The PNG bytes of the display the observation came from. */
    val png: ByteArray,
    /** The display's size in pixels, so a vision model can be told what "centre of this line" means. */
    val width: Int,
    val height: Int,
    /**
     * Whether these bytes may be attached to a model call.
     *
     * False for every exception above. A caller must not send a frame whose verdict is false, and must not
     * re-decide: [reason] says *why* it was refused, which is what the owner is told when a page cannot be read.
     */
    val shareable: Boolean,
    /** Why the frame may not be shared; null when it may. */
    val reason: FrameRefusal? = null,
) {
    data class FrameRefusal(val wire: String)

    // A frame is big and identity is about *which* frame this is; comparing contents would be a memcmp per step.
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

data class ObservationStamp(
    val taskId: String,
    val epoch: Long,
    val displayId: Int,
    val incarnation: String,
    val generation: Long,
    val contentVersion: Long,
)

/**
 * APP-BLOCKLIST: the observation as the engine is allowed to see it.
 *
 * The filter is **per element**, not per foreground window. An observation can carry elements from more than one
 * window — split screen, an open notification shade, or a small overlay on top — and in all three the last window
 * is not necessarily the app the elements came from. Dropping by "who is in front" would therefore let a blocked
 * app's rows through whenever something else was drawn above it.
 *
 * The IME key is dropped when it belongs to a blocked package, and [blockedApp] is set as soon as anything was
 * removed, so the engine still knows a blocked app is on screen even if every one of its elements was filtered.
 */
fun Observation.withoutBlockedApp(): Observation {
    val kept = elements.filterNot { dev.pocketagent.engine.AppBlocklist.blocked(it.pkg) }
    val droppedElements = kept.size != elements.size
    val droppedKey = imeKey != null && dev.pocketagent.engine.AppBlocklist.blocked(imeKey.pkg)
    val blockedOnScreen = windows.any { dev.pocketagent.engine.AppBlocklist.blocked(it.pkg) }
    if (!droppedElements && !droppedKey && !blockedOnScreen) return this
    return copy(
        elements = kept,
        imeKey = if (droppedKey) null else imeKey,
        blockedApp = droppedElements || droppedKey || blockedOnScreen,
    )
}

/**
 * VD-MB-S3 round 2: why a virtual-display observation cannot be used, or null when it can.
 *
 * A backend bound to [displayId] is only usable while it is **coherent**: every window and element on that display,
 * at least one window to look at, and the same display as the backend itself. Each of those is a way a virtual
 * display fails — it vanished, its helper exited, the read straddled two screens — and each has to end in "not
 * observable" rather than in an empty-looking screen the engine would happily tap into.
 */
fun Observation.displayProblem(displayId: Int): String? = when {
    this.displayId != displayId -> "wrong_display"
    windows.isEmpty() -> "no_windows"
    windows.any { it.displayId != displayId } -> "window_on_other_display"
    elements.any { it.displayId != displayId } -> "element_on_other_display"
    (imeKey != null && imeKey.displayId != displayId) -> "ime_on_other_display"
    else -> null
}

/**
 * VD-MB-S3 round 2: the element an action targets, searched **within the target's own display**.
 *
 * `ref` and `windowId` are only unique inside one display, so matching by package and ref alone can return an
 * element that happens to share the name on another screen — the shape of the double-display counter-example. This
 * is the one rule used by the observation-side lookups *and* by the SetText read-back, so they cannot drift.
 */
fun Observation.observedElement(target: ActionTarget): Element? =
    elements.firstOrNull {
        it.displayId == target.displayId &&
            it.pkg == target.pkg &&
            it.ref == target.ref &&
            (target.windowId <= 0 || it.windowId == target.windowId)
    } ?: ocrInput?.takeIf {
        it.displayId == target.displayId &&
            it.pkg == target.pkg &&
            it.ref == target.ref &&
            (target.windowId <= 0 || it.windowId == target.windowId)
    }
