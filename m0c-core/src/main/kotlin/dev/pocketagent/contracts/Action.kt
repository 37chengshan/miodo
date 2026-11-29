package dev.pocketagent.contracts

/** The kind of device interaction an [ActionRequest] asks for. */
enum class ActionKind {
    TAP,
    TAP_XY,
    SET_TEXT,
    EDITOR_ACTION,
    SCROLL,

    /**
     * The system back key.
     *
     * Not a navigation aid added for convenience: leaving a screen the loop opened is part of working a screen,
     * and the alternative — tapping a guessed "up" control — is a tap on an element nobody chose. It carries no
     * target, so it can never be used to reach something the model was not shown.
     */
    BACK,

    /** Press and hold. Same coordinate path as [TAP_XY]; refused for a sensitive target. */
    LONG_PRESS,

    /** Two rapid taps in one gesture (within Android's 300 ms double-tap window). Refused for a sensitive target. */
    DOUBLE_TAP,

    /**
     * A swipe across the screen (TOOLS-1124 §2).
     *
     * Its own kind rather than a flavour of [SCROLL]: a scroll is the container's own accessibility action, which
     * some apps ignore, while a swipe is a finger moving across pixels. It is judged like [TAP_XY] — by what sits under
     * where the finger goes down — because that is what it is: a coordinate gesture that can start on anything.
     */
    SWIPE,

    /**
     * One key press (TOOLS-1124 §2).
     *
     * Judged by which key it is rather than by what it touches, because it touches nothing: ENTER submits, and the
     * gate must be able to say so.
     */
    KEY,

    /**
     * A system intent: an alarm, a timer, a calendar event, a settings page.
     *
     * Its own kind rather than a flavour of tap: it has no target, no element and no screen, and every rule that
     * reads a target has to be able to say so instead of inventing one.
     */
    SYSTEM_INTENT,
}

/**
 * Parameters of an [ActionRequest]. Data-only and platform-free so the same
 * request can be replayed from a journal on any runtime.
 */
sealed interface ActionParams {
    /** Click/tap the target element. */
    data object Tap : ActionParams

    /**
     * Click at absolute screen coordinates. The observation backend and engine
     * must resolve the hit target and its sensitivity from the observed elements;
     * the plan's coordinates are not trusted as a semantic claim.
     */
    data class TapAt(val x: Int, val y: Int) : ActionParams

    /** Replace the target editor's text. */
    data class SetText(val text: String) : ActionParams

    /**
     * Replace text in an editor that has **no accessibility node**: tap the point, then paste there.
     *
     * OCR-only pages (WeChat on the vivo) draw their input, so the tree has no field to `ACTION_SET_TEXT` on.
     * The point and the words are still observed facts; the input layer taps the point, writes the clipboard and
     * sends PASTE, and the next observation proves the draft appeared.
     */
    data class SetTextAt(val x: Int, val y: Int, val text: String) : ActionParams

    /**
     * Trigger an editor action on the target input, for example `send` or the
     * IME enter key. On an input this counts as a submit action and therefore
     * requires approval (PLAN §5.5).
     */
    data class EditorAction(val action: String) : ActionParams

    /** Scroll the target container. */
    data class Scroll(val direction: String) : ActionParams

    /** The system back key. Carries no target: it cannot name an element to act on. */
    data object Back : ActionParams

    /**
     * Press and hold the target element.
     *
     * Added for the compatibility self-check (W5e): a long press is how a list row opens its menu, and a device
     * that silently drops the hold is a device whose whole input path is suspect. It is a **coordinate** gesture
     * like [Tap] — the same hit test, the same occlusion refusal, the same display id — so it cannot reach
     * anything a coordinate tap could not.
     *
     * Deliberately not available for a *sensitive* target: this repository's rule is that a sensitive act uses
     * exactly one semantic `ACTION_CLICK`, and a held touch is a second, unproven primitive. A sensitive long
     * press is refused at prepare time rather than being given a new path through the gate.
     */
    data object LongPress : ActionParams

    /**
     * Two rapid taps on the target element, delivered as a single two-stroke gesture so the inter-tap gap stays
     * inside Android's 300 ms double-tap window. Same gate rules as [LongPress]: classified like [Tap] and refused
     * at prepare time for a sensitive target.
     */
    data object DoubleTap : ActionParams

    /**
     * One key press, from a closed set (TOOLS-1124 §2).
     *
     * A key names no element and touches no pixel, which is why it needs its own kind: the gate must be able to judge
     * it without inventing a target, and the device layer must send it on the right display — a bare `input keyevent`
     * goes to the focused display, which is the owner's.
     *
     * [keyCode] is an Android keycode, and the *only* way to fill this is [dev.pocketagent.contracts.KeySpec], a closed
     * enum: a model naming "power" or "volume_up" gets a wait, not a key.
     */
    data class Key(val keyCode: Int) : ActionParams

    /**
     * A finger moving from one point to another (TOOLS-1124 §2).
     *
     * Coordinates are absolute screen pixels on the target's display, in the same frame [TapAt] uses. The direction
     * is not stored: it is derivable from the two points, and storing both would let them disagree.
     *
     * [durationMs] is the gesture's own time. A short one is a fling that keeps moving after the finger lifts, which
     * is why it is a parameter rather than a constant — but it is clamped by the device layer to a range where the
     * platform still treats it as a swipe rather than a tap.
     */
    data class Swipe(
        val fromX: Int,
        val fromY: Int,
        val toX: Int,
        val toY: Int,
        val durationMs: Long = DEFAULT_SWIPE_MS,
    ) : ActionParams

    /**
     * A system intent, as an action the gate can judge.
     *
     * It carries no target element because there is nothing on screen to name — that is the point of the intent.
     * Modelling it as a tap on some control would be a lie about what was asked, and the gate would then judge a
     * target that does not exist.
     */
    data class System(val intent: dev.pocketagent.sysintent.SystemIntent) : ActionParams
}

/** How long a swipe takes unless the caller says otherwise. Mika's DEFAULT_SWIPE_MS, and PhoneGo's 400 ms. */
const val DEFAULT_SWIPE_MS: Long = 400

/**
 * The keys the loop may press, as a closed set (TOOLS-1124 §2).
 *
 * Mika's whitelist, minus the entries that act on the phone rather than on the screen: Home, recents, volume, power,
 * the assistant key and the media keys are all deliberately absent there and absent here
 * (uistate/PressKeys.kt:7-30, Apache-2.0, 6408516c — "those act on the whole phone, not on the screen being worked").
 *
 * [submits] marks the keys that can finish an action the owner started: ENTER and SEARCH submit a search, a chat
 * message, a form. The gate uses it, because a key names no element and its label could not otherwise be judged — this
 * is the same rule as "an editor action on an input is a submit".
 */
enum class KeySpec(val wire: String, val keyCode: Int, val submits: Boolean) {
    /** KEYCODE_ENTER: run the search, send the message, confirm the field. */
    ENTER("enter", 66, submits = true),

    /** KEYCODE_SEARCH: the same intent on a device with a search key. */
    SEARCH("search", 84, submits = true),

    /** KEYCODE_BACK: leave the screen. Not global back — this carries the task's display. */
    BACK("back", 4, submits = false),

    /** KEYCODE_TAB: move focus to the next field, for a form no tap can complete. */
    TAB("tab", 61, submits = false),

    /** KEYCODE_ESCAPE: close an in-page popup that has no button. */
    ESCAPE("escape", 111, submits = false),

    /** KEYCODE_DEL: delete one character, for a field a model has to correct. */
    DELETE("delete", 67, submits = false),
    ;

    companion object {
        fun fromWire(wire: String?): KeySpec? = entries.firstOrNull { it.wire == wire }

        /** The key for [keyCode], or null when it is not one of ours. */
        fun of(keyCode: Int): KeySpec? = entries.firstOrNull { it.keyCode == keyCode }
    }
}

val ActionParams.kind: ActionKind
    get() = when (this) {
        ActionParams.Tap -> ActionKind.TAP
        is ActionParams.TapAt -> ActionKind.TAP_XY
        is ActionParams.SetText, is ActionParams.SetTextAt -> ActionKind.SET_TEXT
        is ActionParams.EditorAction -> ActionKind.EDITOR_ACTION
        is ActionParams.Back -> ActionKind.BACK
        is ActionParams.Scroll -> ActionKind.SCROLL
        ActionParams.LongPress -> ActionKind.LONG_PRESS
        ActionParams.DoubleTap -> ActionKind.DOUBLE_TAP
        is ActionParams.Swipe -> ActionKind.SWIPE
        is ActionParams.Key -> ActionKind.KEY
        is ActionParams.System -> ActionKind.SYSTEM_INTENT
    }

/**
 * The element an action wants to touch.
 *
 * Own-UI targets are representable on purpose: the plan may try to tap the
 * capsule or the approval sheet, and the gate must be able to name that target
 * in a rejection instead of silently doing nothing. See
 * [WindowType.ACCESSIBILITY_OVERLAY]/[WindowType.SYSTEM].
 */
data class ActionTarget(
    val ref: String,
    val pkg: String,
    val windowId: Int,
    val windowType: WindowType,
    val role: ElementRole? = null,
    val label: String? = null,
    /**
     * Fully qualified component of the activity that owns the target window, when the
     * observation backend resolved it. Only used to decide whether a window inside our
     * own package is the whitelisted co-hosted target activity; null means unknown and
     * is never whitelisted.
     */
    val activity: String? = null,
    /** Display of the observed window. Legacy requests target the main display. */
    val displayId: Int = MAIN_DISPLAY_ID,
)

/**
 * A single action the plan wants to execute.
 *
 * [expectedEffect] is the plan's guess; the approval's effect digest is always
 * recomputed from the observation, so a wrong guess never widens what the owner
 * approved. [deadline] is an absolute [Clock] timestamp.
 */
data class ActionRequest(
    val actionId: String,
    val toolCallId: String,
    val observationGeneration: Long,
    val target: ActionTarget,
    val params: ActionParams,
    val expectedEffect: EffectDigest? = null,
    val deadline: Long,
)

/** Outcome of one action, in the order the gate can know it. */
enum class ActionStatus {
    /** The gate refused before touching [InputBackend]. */
    NOT_DISPATCHED,

    /** The input backend accepted the event; the effect is not verified yet. */
    DISPATCHED,

    /** The action completed and its effect was independently observed. */
    COMPLETED,

    /** The action may or may not have happened; the owner must reconcile. */
    UNKNOWN,
}

/**
 * Evidence attached to an [ActionResult]. Kept textual and compact so it can be
 * written to the append-only journal without referencing a node or a bitmap.
 */
data class Evidence(
    val observedAt: Long? = null,
    val generation: Long? = null,
    val digest: String? = null,
    val note: String? = null,
)

/** The engine's verdict for one [ActionRequest]. */
data class ActionResult(
    val status: ActionStatus,
    val reason: String? = null,
    val evidence: Evidence? = null,
) {
    val dispatched: Boolean
        get() = status == ActionStatus.DISPATCHED ||
            status == ActionStatus.COMPLETED ||
            status == ActionStatus.UNKNOWN
}
