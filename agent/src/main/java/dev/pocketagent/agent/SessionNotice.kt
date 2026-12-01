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

    /**
     * An owner command never reached the engine.
     *
     * Which command matters: a **stop** that never arrived means the task may still be running, an approval that
     * never arrived means the send did not go, and neither is "send it again" — see [SessionNoticeAction].
     */
    COMMAND_NOT_DELIVERED,

    /** A send with these exact words may already have gone: never repeated (M08b). */
    SEND_ALREADY_PENDING,

    /** An app was refused before anything was opened: not installed, no launcher, or on the blocklist. */
    LAUNCH_REFUSED,

    /**
     * The owner answered a question with "no", and the run stopped there.
     *
     * Distinct from [LAUNCH_REFUSED] because it is not a fault: nothing failed and nothing is wrong with the phone.
     * The same device path used to report it as the engine being unreachable (review 9 / b8-2).
     */
    DECLINED,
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

    /**
     * A settings answer the owner must read: a value they asked for, a page that opened, a change that was written.
     *
     * Distinct from [SETTINGS_FAILED] on purpose (review of ebd83e2): a successful "the preview target is 90 fps"
     * is not a failure, and defaulting the kind to one made every success read as an error in any UI that styles by
     * kind. The sentence is still the whole content; this is only what kind of thing it was.
     */
    SETTINGS_DONE,

    /** The sentence could not be turned into a settings request — the model's words were not understood. */
    SETTINGS_UNCLEAR,

    /** A settings proposal was refused or needs the owner to do something on the phone. */
    SETTINGS_FAILED,
    SETTINGS_NEEDS_OWNER,
    SETTINGS_OVERLAY_PERMISSION,
    SETTINGS_POLICY_LOCKED,

    /** A plan was rejected by a runtime rule (a refusal sentence, not a task). */
    PLAN_REFUSED,

    /**
     * A reminder that came due, and the text it was for.
     *
     * Not an assistant row (b10 item 3): a reminder's sentence is the owner's own plan text or something the app
     * composed, never a model output — `Row.Assistant` is reserved for what the model actually wrote.
     */
    REMINDER,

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

    /** B4: a durable send recovered from a returning screen — confirmed, not sent, or still unknown. */
    SEND_RECOVERED,

    /** C4: one attachment the run could not read; the sentence names the file and the adapter's stable code. */
    ATTACHMENT_PROBLEM,

    /**
     * The outcome of an action is unknown: the owner must look at the app.
     *
     * This is the one notice that must never be lost — "it may or may not have been sent" is the difference between
     * a duplicate message and an apology.
     */
    RESULT_UNKNOWN,

    /** The app could not be muted (H2). Once per app, never per task. */
    MUTE_NOT_WORKED,

    /** A tool that needs the owner's hand (the device lock, a captcha) while a run is waiting. */
    WAITING_FOR_OWNER,
}

/** What the owner can do about a notice; null means "just read it". */
enum class SessionNoticeAction {
    /**
     * Ask the engine again for the *same* command (an owner command that never arrived).
     *
     * Deliberately not "resend the message": a stop/approval/deny is not a chat line, and re-sending one
     * automatically is how an approval would be confirmed twice.
     */
    RETRY_COMMAND,

    /** Open this phone's app so they can check what happened. */
    OPEN_APP,

    /** Walk the sends that may have gone without proof (the check-unconfirmed-sends flow); never a resend. */
    REVIEW_SENDS,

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
 * [text] is already the owner's sentence (rendered from the existing `TextKey`s, so this change adds no copy).
 *
 * **[dedupeKey] is what makes a notice one-per-condition rather than one-per-event**, and it is the object, not the
 * kind: two queued scheduled tasks are two facts and each deserves its line, while the same app's mute failure is one.
 * The MUTE_NOT_WORKED condition is [once] keyed by app: its first failure per app is news, and another app's is its
 * own fact. Everything else may appear again after the condition clears or the owner dismisses it.
 */
data class SessionNotice(
    val id: Long,
    val kind: SessionNoticeKind,
    val text: String,
    val once: Boolean = false,
    val action: SessionNoticeAction? = null,
    /**
     * Identity of the *condition* this notices, when it is not simply its [kind].
     *
     * A queued trigger uses its own window/key, so the second queued plan still says so; null means "the kind is
     * the condition".
     */
    val dedupeKey: String? = null,
)
