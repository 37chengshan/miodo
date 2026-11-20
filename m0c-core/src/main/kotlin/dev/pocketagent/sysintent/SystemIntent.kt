/*
 * The intent choices and the silent-action verification follow Mika's `cap/phone/SystemActionTools.kt` and
 * `uistate/SystemAction.kt` (Apache-2.0), re-typed for this app's action model. No code copied: Mika's is a tool
 * framework with its own argument parsing, and this app already has one.
 */
package dev.pocketagent.sysintent

/**
 * The system actions this agent may take without driving an interface.
 *
 * Why these exist at all: setting an alarm by tapping through a clock app is a dozen steps that break whenever the
 * app updates its layout, while the platform has had an intent for it since 2009. The intent is not a shortcut —
 * it is the interface the clock app itself uses.
 *
 * Every one of them is still an action: it goes through the same gate, and the ones that leave the phone (a calendar
 * event someone else will see) need the owner's word first.
 */
sealed interface SystemIntent {

    /**
     * Set an alarm.
     *
     * [skipUi] asks the clock app to set it and show nothing. That is requested, never assumed: an app that does not
     * honour it opens its screen instead, which the result reports so the caller knows a screen appeared.
     */
    data class SetAlarm(
        val hour: Int,
        val minute: Int,
        val label: String? = null,
        /** Repeating days, [java.util.Calendar] style: 1 = Sunday … 7 = Saturday. Empty = once. */
        val days: List<Int> = emptyList(),
        val vibrate: Boolean = false,
        val skipUi: Boolean = true,
    ) : SystemIntent

    /** Start a countdown. */
    data class SetTimer(val seconds: Int, val label: String? = null, val skipUi: Boolean = true) : SystemIntent

    /**
     * Put an event in the calendar **through the system's own editor**.
     *
     * Deliberately the `ACTION_INSERT` form, which opens the calendar's composer pre-filled: the owner sees what is
     * about to be added and presses save. That is the whole reason this one does not need the approval capsule as
     * well — the confirmation is the point where the event would become real, and it is visible and undoable. Writing
     * the provider directly would need an approval, and is not offered.
     */
    data class AddEvent(
        val title: String,
        /** Start, as epoch milliseconds. */
        val beginMs: Long,
        /** End, or null for the calendar app to choose (usually one hour). */
        val endMs: Long? = null,
        val allDay: Boolean = false,
        val location: String? = null,
        val description: String? = null,
    ) : SystemIntent

    /**
     * Open a settings page.
     *
     * Only from [SettingsPage]: an action that could open any URI is an action that could open any app's deepest
     * screen, including pages the owner never sees the name of.
     */
    data class OpenSettings(val page: SettingsPage) : SystemIntent
}

/**
 * The settings pages the agent may open.
 *
 * A closed set, and each entry is a page a person could reach by hand in a couple of taps. Nothing here changes a
 * setting by itself: the intent opens the page and the owner (or the loop, through the gate) acts there.
 */
enum class SettingsPage(val wire: String) {
    WIFI("wifi"),
    BLUETOOTH("bluetooth"),
    LOCATION("location"),
    NOTIFICATIONS("notifications"),
    /** This app's own page, which is where its permissions and background limits live. */
    APP_DETAILS("app_details"),
    BATTERY("battery"),
    DISPLAY("display"),
    SOUND("sound"),
    ;

    companion object {
        fun fromWire(wire: String?): SettingsPage? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * Whether an intent needs the owner's word before it is sent.
 *
 * Three answers rather than two, because "the system will ask anyway" is genuinely a different situation from
 * "nothing will ask".
 */
enum class ApprovalNeed {
    /** Nothing leaves the phone and the owner can undo it in the app that shows it: an alarm, a timer, a settings page. */
    NONE,

    /**
     * The owner must confirm before the intent is sent — on this app's own card, in both display modes.
     *
     * A calendar event is outward-facing, so somebody has to say yes. **The calendar's own composer cannot be that
     * somebody**: on a virtual display it opens on a screen the owner never sees, and the model can then tap its
     * save button (which is not an outward-facing word, so nothing else stops it). "The system confirms" would
     * quietly mean "the model confirms on the owner's behalf", which is the exact thing the approval card exists to
     * prevent.
     *
     * So the confirmation happens *before* the intent is sent, where the owner can see it and nothing can act for
     * them — and, as it happens, that also gives them the title, the time and the place on the card.
     */
    OWNER_CARD,

    /** The action would leave the phone with nobody to ask: not offered, and refused if it arrives. */
    NEVER,
}

object SystemIntents {

    /**
     * The approval stance for one intent.
     *
     * This is the whole policy, in one function, so the gate and the planner cannot disagree about it.
     */
    fun need(intent: SystemIntent): ApprovalNeed = when (intent) {
        is SystemIntent.SetAlarm, is SystemIntent.SetTimer, is SystemIntent.OpenSettings -> ApprovalNeed.NONE
        is SystemIntent.AddEvent -> ApprovalNeed.OWNER_CARD
    }

    /**
     * The two facts the approval card shows for an intent.
     *
     * The card has two rows, and they are the right two: what is being created and when/where. Returning them here
     * rather than at the call site is what lets the card show a calendar event without the UI learning what an
     * intent is.
     */
    fun cardFacts(intent: SystemIntent): Pair<String, String>? = when (intent) {
        is SystemIntent.AddEvent -> intent.title to listOfNotNull(
            formatTime(intent.beginMs, intent.endMs, intent.allDay),
            intent.location?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        else -> null
    }

    /** A short local time for the card: the owner recognises a time, not an epoch. */
    private fun formatTime(beginMs: Long, endMs: Long?, allDay: Boolean): String {
        val zone = java.util.TimeZone.getDefault().toZoneId()
        val begin = java.time.Instant.ofEpochMilli(beginMs).atZone(zone)
        val pattern = if (allDay) "yyyy-MM-dd" else "yyyy-MM-dd HH:mm"
        val fmt = java.time.format.DateTimeFormatter.ofPattern(pattern)
        val start = begin.format(fmt)
        if (allDay || endMs == null) return start
        val end = java.time.Instant.ofEpochMilli(endMs).atZone(zone)
        // Same day: show the times only, which is how a person says it.
        return if (begin.toLocalDate() == end.toLocalDate()) {
            "$start–${end.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))}"
        } else {
            "$start–${end.format(fmt)}"
        }
    }

    /**
     * Whether the action can be proven afterwards.
     *
     * An alarm and a timer can: the system reports the next one, so before-and-after is a fact about the phone rather
     * than a claim by the app that answered. A calendar editor and a settings page cannot from here — the first
     * depends on what the owner does in it, and the second is a screen, which the loop can see for itself.
     */
    fun verifiable(intent: SystemIntent): Boolean =
        intent is SystemIntent.SetAlarm || intent is SystemIntent.SetTimer

    /**
     * Checks a set alarm against what the system reports afterwards — Mika's "silent action" proof.
     *
     * Null when it cannot be decided (nothing was readable before or after), because "no evidence" and "it did not
     * work" are different answers and only one of them should make the owner look again.
     */
    fun alarmLanded(nextAlarmBefore: Long?, nextAlarmAfter: Long?, requestedAtMs: Long): Boolean? {
        if (nextAlarmBefore == null || nextAlarmAfter == null) return null
        // A changed next-alarm is proof: the phone's own report moved.
        if (nextAlarmAfter != nextAlarmBefore) return true
        // Unchanged is the ambiguous case, and it is genuinely ambiguous in both directions:
        //
        //  - an earlier alarm was already pending, so the new one legitimately is not "next" — the set worked;
        //  - the pending one was in the past (a stale value the clock app has not cleared), so nothing was set.
        //
        // These look identical from here, and guessing either way is worse than saying "cannot tell": one makes the
        // owner re-set an alarm that exists, the other tells them it worked when it did not.
        return null
    }

    /**
     * Whether this intent **ends the task's control over what it opened**.
     *
     * True for the calendar: the editor it opens is a screen the owner (or the system) finishes, and leaving the
     * model able to act there is the hole this whole change closes — `保存` is not an outward-facing word, so nothing
     * else would stop it from tapping the button that makes the event real on the owner's behalf.
     *
     * The alternative was to allow exactly one tap on a save-word after the intent, and that is worse on both counts:
     * it needs a per-task allowance threaded through the gate (state that can be got wrong), and it still lets the
     * model choose *which* control it means. Ending the action is one rule with no state: after this intent the loop
     * reports what happened and stops.
     */
    fun handsOverAfterSending(intent: SystemIntent): Boolean = intent is SystemIntent.AddEvent

    /**
     * Which display an intent's UI must appear on.
     *
     * Most intents have no UI at all, and the settings pages exist **for the model to work in** — those belong on the
     * task's display, where the loop can see and act on them, and where they disappear with the display when the task
     * ends.
     *
     * The calendar is the exception, and the reason is the whole point of FIX1: its editor is a screen **the owner**
     * finishes, not the model. An editor opened on the task's display vanishes the moment the task ends — the owner
     * never sees it, saves nothing, and the event they approved never exists, while this app reports "handed to the
     * calendar". So the calendar's editor goes to the owner's own display: an explicit handover of something they
     * just confirmed.
     *
     * This does not weaken the "a virtual display never takes the owner's screen" rule: that rule is about the
     * model's own actions. Opening the owner's calendar editor is the one thing here that is the owner's act, made
     * with their approval and visible to them.
     */
    fun targetDisplay(intent: SystemIntent, taskDisplayId: Int): Int = when (intent) {
        // The owner finishes this one, so it must outlive the task's display.
        is SystemIntent.AddEvent -> dev.pocketagent.contracts.MAIN_DISPLAY_ID
        // An alarm and a timer have no editor to finish (and ask for no UI at all when the clock app honours it).
        is SystemIntent.SetAlarm, is SystemIntent.SetTimer -> taskDisplayId
        // A settings page is the model's workspace, not a message to the owner.
        is SystemIntent.OpenSettings -> taskDisplayId
    }

    /** The timer case: a timer that started shows up as a running timer, which the system reports. */
    fun timerLanded(timerRegisteredAfter: Boolean?): Boolean? = timerRegisteredAfter

    /**
     * Why an intent did not happen, in the terms the owner needs.
     *
     * [NOT_SUPPORTED] is a real and common outcome — a phone with no clock app, or one whose clock app does not
     * declare the intent — and it needs its own words, because the fix is "do it on the screen" rather than "try
     * again".
     */
    enum class Failure {
        /** Nothing on this phone accepts the intent. */
        NOT_SUPPORTED,

        /** Something accepts it but the launch failed. */
        LAUNCH_FAILED,

        /** The intent was sent and the phone's state did not change. */
        NO_EFFECT,

        /** The owner's screen was in use, so the action was not sent (it would have opened a screen in their face). */
        APP_IN_USE,
    }
}
