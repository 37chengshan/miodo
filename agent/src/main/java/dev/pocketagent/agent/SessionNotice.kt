package dev.pocketagent.agent

/**
 * ENGINE-1124 hard rule (tt 2026-11-23): **an assistant row is only ever text the model wrote.**
 *
 * The trigger was Stop: stopping a run posted `LoopStopped` as an assistant message, so the app appeared to talk.
 * Everything the app says about itself — stop, failure, degrade, mute, waiting, queueing, an approval outcome, a
 * schedule that did not save — is a *notice*: structured, dismissible, and never part of the conversation the model
 * is replayed. See `loop/specs/ASSISTANT-TEXT-AUDIT-1124.md` for the per-line audit that produced this.
 */

/** What a [SessionNotice] is about. Stable names, so the UI can style or group them without matching sentence text. */
enum class SessionNoticeKind {
    /** A line the owner sent while a run was busy, now queued (H7/H9). */
    TRIGGER_QUEUED,

    /** A command (stop/allow/deny) never reached the engine: the outcome is unknown. */
    COMMAND_NOT_DELIVERED,

    /** A send with these exact words may already have gone: never repeated (M08b). */
    SEND_ALREADY_PENDING,

    /** An app was refused before anything was opened: not installed, no launcher, or on the blocklist. */
    LAUNCH_REFUSED,
    BLOCKED_APP,
    UNSUPPORTED_PKG,

    /** The cross-app card's plan cannot run: one of its apps is unavailable. */
    CROSS_APP_UNAVAILABLE,

    /** The planner could not be asked, or answered unusably. One kind per failure class (see `PlannerFailureKind`). */
    PLANNER_UNCONFIGURED,
    PLANNER_PARSE,
    PLANNER_NETWORK,
    PLANNER_AUTH,
    PLANNER_NO_CREDIT,
    PLANNER_RATE_LIMITED,

    /** A settings proposal was refused or needs the owner to do something on the phone. */
    SETTINGS_FAILED,
    SETTINGS_NEEDS_OWNER,
    SETTINGS_OVERLAY_PERMISSION,
    SETTINGS_POLICY_LOCKED,

    /** A plan was rejected by a runtime rule (a refusal sentence, not a task). */
    PLAN_REFUSED,

    /** A reminder/schedule was saved, or was not. */
    SCHEDULE_SAVED,
    SCHEDULE_NOT_SAVED,

    /** The engine rejected the plan for a reason of its own. */
    REJECTED,

    /** A memory command's receipt (stored, forgotten, refused, undo expired). */
    MEMORY_RESULT,

    /** A run ended without doing what it was asked: the task row carries the reason, this is the explanation. */
    TERMINAL_FAILED,

    /** An approval was given but the send was not dispatched: nothing was typed. */
    SEND_NOT_SENT,

    /**
     * The outcome of an action is unknown: the owner must look at the app.
     *
     * This is the one notice that must never be lost — "it may or may not have been sent" is the difference between
     * a duplicate message and an apology.
     */
    RESULT_UNKNOWN,

    /** The app could not be muted (H2). Once for the whole app, never per task. */
    MUTE_NOT_WORKED,

    /** A tool that needs the owner's hand (the device lock, a captcha) while a run is waiting. */
    WAITING_FOR_OWNER,
}

/** What the owner can do about a notice; null means "just read it". */
enum class SessionNoticeAction {
    /** Try the same command again (it never reached the engine). */
    RETRY_SEND,

    /** Open this phone's app so they can check what happened. */
    OPEN_APP,

    /** Open the pairing / wireless-debugging page. */
    OPEN_PAIRING,

    /** Open the model settings (a key, an address, credit). */
    OPEN_MODEL_SETTINGS,

    /** Open the settings page the notice is about. */
    OPEN_SETTINGS,
}

/**
 * One thing the app says about itself.
 *
 * [text] is already the owner's sentence (rendered from the existing `TextKey`s, so this change adds no copy), and
 * [once] is the app-wide rule for notices that describe a condition rather than an event: the mute failure, the
 * device lock. A UI keyed on [kind] can group them; a UI that only shows text can ignore all of this.
 */
data class SessionNotice(
    val id: Long,
    val kind: SessionNoticeKind,
    val text: String,
    val once: Boolean = false,
    val action: SessionNoticeAction? = null,
)
