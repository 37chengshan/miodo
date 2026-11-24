package dev.pocketagent.agent

/**
 * ENGINE-1124 §1: the screen contract the UI and the session agree on.
 *
 * Three modes had three different ways of saying "no hidden screen": Auto quietly opened the app on the owner's
 * display (and the sentence it also wrote often never appeared), VirtualOnly refused with a chat line, and
 * Foreground never asked. The result was a task that either interrupted a person reading their messages or failed
 * with copy nobody could act on.
 *
 * This file is the replacement: one enum of *why*, one status, one notice, and [AgentSession.answerDegrade] for the
 * one case where the app genuinely needs an answer. See `loop/specs/MODE-CONTRACT-1124.md`.
 */

/** Why the hidden screen could not be used. Named causes, so the card can say something specific. */
enum class DegradeCause {
    /** No pairing: no credentials, no adbd port, or the peer never proved itself. */
    NOT_PAIRED,

    /** Paired before, but the shell channel is not answering now. */
    DISCONNECTED,

    /** The channel answered and the display still did not come up (push, start, helper refusal). */
    CREATE_FAILED,

    /** The hidden screen went away mid-task and the run continues on the owner's screen. */
    ESCAPED_TO_MAIN,

    /** The target app was closed by the system while the run was driving it. */
    APP_CLOSED_BY_SYSTEM,

    /** A screen exists but there is nothing to show from it (a live window with no picture). */
    NO_PICTURE,

    /**
     * The owner is using this app on their own screen right now, so the task did not take it from them.
     *
     * Not a failure: nothing is broken and nothing needs fixing. It is a *reason a launch did not happen*: the card
     * should name the owner's own use of the app and offer waiting, rather than the generic could-not-open sentence.
     * Added by session A per the §2 review; the copy and the card are the coordinator's.
     */
    IN_USE_ON_MAIN,
}

/** Can a task's hidden screen be made right now? */
enum class ScreenReadiness {
    Ready,
    NotPaired,
    Disconnected,
    Failed,
}

/** Where the current task is actually drawing. */
enum class ScreenActual {
    Virtual,
    Main,
    None,
}

/**
 * One value the UI can draw a mode badge from.
 *
 * [mode] is the mode the current task was frozen in (or the owner's preference when nothing runs), [readiness] is
 * what the device layer can do about hidden screens, and [actual] is where this task is drawing — `None` when
 * nothing is running.
 */
data class ScreenStatus(
    val mode: RunMode = RunMode.Auto,
    val readiness: ScreenReadiness = ScreenReadiness.Ready,
    val actual: ScreenActual = ScreenActual.None,
)

/**
 * Raised when a task could not (or is about to stop being able to) use the hidden screen.
 *
 * [asksMain] is the whole difference between a **question** and a **verdict**:
 *  - `true`: Auto could not make a hidden screen and wants the owner's permission to run on their own display.
 *    Nothing moves until [AgentSession.answerDegrade]; a no ends the task with the reason.
 *  - `false`: the decision is made — VirtualOnly refused to take the owner's screen, or a running task already
 *    fell back — and this is the explanation the card shows.
 *
 * It is never written into the message stream: a sentence in the conversation was read as the app talking, and
 * `VirtualFellBack` was exactly the copy that arrived after the screen had already changed.
 */
data class DegradeNotice(
    val runId: String,
    val cause: DegradeCause,
    val appLabel: String,
    val asksMain: Boolean,
)
