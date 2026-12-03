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
        /** Optional target calendar date (`YYYY-MM-DD`) when a one-shot alarm names a specific day such as tomorrow. */
        val targetDate: String? = null,
    ) : SystemIntent

    /** Start a countdown. */
    data class SetTimer(val seconds: Int, val label: String? = null, val skipUi: Boolean = true) : SystemIntent

    /** Open the clock app's alarm list. No data and no approval: it is a read of the clock's own screen. */
    data object ShowAlarms : SystemIntent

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

    /**
     * Open one web link in the browser (TOOLS-1124 follow-up §5).
     *
     * **http and https only.** Not a style choice: `intent:` addresses any component on the phone, `file:` reads the
     * app's own storage into another app, `content:` pulls a provider's data across, and `javascript:` runs in whatever
     * loads it. The scheme list is the entire guarantee here, so it is a whitelist and not a blacklist.
     *
     * Needs the owner's word (see [SystemIntents.need]): what the browser then shows — a login page, a payment page —
     * is not this app's screen, and nothing will be able to observe what happens there.
     */
    data class OpenLink(val url: String) : SystemIntent

    /**
     * Hand a piece of text to one named app's share sheet (TOOLS-1124 follow-up §5).
     *
     * Deliberately not "share to whatever the chooser offers": the recipient is named, so the owner's card can say who
     * it is going to, and a chooser that quietly picks something else cannot be the answer. Nothing is sent by the
     * intent itself — the target app shows its own sheet, and sending is that app's act on the owner's screen.
     */
    data class ShareText(val packageName: String, val text: String) : SystemIntent

    /**
     * Replace the clipboard with [text] (TOOLS-1124 follow-up §5).
     *
     * There is no read counterpart, and that is a decision rather than an omission: a read would hand the model whatever
     * the owner last copied — a password, a one-time code, a message they never meant to share. Writing is the useful
     * half (a paste target no accessibility tree can type into), and it still needs the owner's word, because whatever
     * is on the clipboard can be pasted anywhere by anything without being seen again.
     */
    data class WriteClipboard(val text: String) : SystemIntent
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

    /** Date & time. A page, not a write: the owner or the loop changes the clock, never the intent. */
    DATE("date"),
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

/**
 * What one system intent's path came to, in the three shapes the caller has to act on.
 *
 * The vocabulary is deliberately small, because every value here is a decision somebody has to make: send it,
 * ask the owner, or say why not. The failure codes below are the "why not" — and they are codes rather than
 * sentences because the sentence lives in the app's strings, in both languages, next to every other copy.
 */
sealed interface SystemIntentResult {

    /**
     * Nothing is waiting between this intent and the system.
     *
     * Before the owner is asked this is "may be sent now"; the layer that launches reports the same value once the
     * system accepted it. It never covers a refusal: a path that ended badly says so with [Refused].
     */
    data object Started : SystemIntentResult

    /** Nothing is sent until the owner answers; [reason] is what the card is for. */
    data class NeedsOwner(val reason: OwnerReason) : SystemIntentResult

    /** It will not be sent, and [code] says why. */
    data class Refused(val code: Refusal) : SystemIntentResult
}

/**
 * The name a [SystemIntentResult] travels under in `ActionResult.reason` and the journal.
 *
 * One vocabulary for the log, the answer and a bug report: a caller reads the same word the device wrote down. A
 * [SystemIntentResult.Refused] uses its code's own name; "intent" is what success has always been called here.
 */
val SystemIntentResult.wire: String
    get() = when (this) {
        SystemIntentResult.Started -> "intent"
        is SystemIntentResult.NeedsOwner -> "needs_owner"
        is SystemIntentResult.Refused -> code.wire
    }

/** Why a card is up. One value today, and the type is the place a second one would go. */
enum class OwnerReason {
    /** The action leaves the phone: a calendar event somebody else will see. */
    OutwardIntent,
}

/**
 * Why an intent was not sent.
 *
 * Each one is a different next step for the owner: no clock app means "do it on the screen", a third-party
 * handler means "this phone's clock is not the system one", an invalid time means "the model asked for 25:00",
 * and a failed launch means "the app is there and would not open". [wire] is the stable name that travels in
 * `ActionResult.reason` and the journal, so a report can quote it instead of a sentence that changes.
 */
enum class Refusal(val wire: String) {
    /** Nothing on this phone can take the intent: no clock app, no calendar app. */
    NoHandler("no_handler"),

    /** Something can, but it is not the system's own app — and a third-party one would get the intent. */
    ThirdPartyHandler("third_party_handler"),

    /** The app that can take it lives in another profile, whose screens this task cannot see. */
    WorkProfile("work_profile"),

    /** The owner's word was required and is not there: nothing is sent. */
    NotApproved("not_approved"),

    /** The numbers do not make a time, a countdown or an event: nothing is built and nothing is sent. */
    InvalidExtras("invalid_extras"),
    AlarmDate("alarm_date"),
    AlarmDateWithDays("alarm_date_with_days"),
    AlarmTimeInPast("alarm_time_in_past"),
    AlarmDateRequiresUi("alarm_date_requires_ui"),

    /** The system accepted the intent and the launch itself failed. Repeating it will not help. */
    LaunchFailed("launch_failed"),

    /** This kind of intent has no sendable form on this path (no shell form, no channel for another display). */
    NotSupported("not_supported"),
}

/**
 * The app that would receive one intent, as the phone resolved it.
 *
 * [system] is the whole point of requirement: an alarm is set by the platform's clock, not by whatever app
 * answered a mutable intent filter first. [currentProfile] keeps a work-profile copy out of the task's screen.
 */
data class IntentHandler(
    val packageName: String,
    val className: String? = null,
    /** A preinstalled app (the system image's clock, calendar or settings), or an update of one. */
    val system: Boolean,
    /** Whether it lives in the profile this task can see. A work-profile copy's windows are not ours. */
    val currentProfile: Boolean = true,
)

/** What the phone answered about who would receive an intent: one app, nobody, or "this host cannot look". */
sealed interface IntentHandlerAnswer {
    data class Found(val handler: IntentHandler) : IntentHandlerAnswer

    data object Nobody : IntentHandlerAnswer

    /**
     * This host cannot resolve intents — a JVM test, a preview, a host without a PackageManager.
     *
     * Deliberately distinct from [Nobody]: "cannot answer" must not refuse a task on a host that simply cannot
     * look, while "nobody accepts it" must. The device layer makes the same check again at commit time, where a
     * real PackageManager always exists, so an engine-only host is not the last word.
     */
    data object Unknown : IntentHandlerAnswer
}

/** How a host answers "which app would receive this intent". Production wires this to the PackageManager. */
fun interface IntentHandlerResolver {
    fun resolve(intent: SystemIntent): IntentHandlerAnswer

    companion object {
        /** The answer of a host that cannot look: never a refusal, and never a promise. */
        val UNKNOWN = IntentHandlerResolver { IntentHandlerAnswer.Unknown }
    }
}

object SystemIntents {

    /**
     * The approval stance for one intent.
     *
     * This is the whole policy, in one function, so the gate and the planner cannot disagree about it.
     */
    fun need(intent: SystemIntent): ApprovalNeed = when (intent) {
        is SystemIntent.SetAlarm, is SystemIntent.SetTimer, is SystemIntent.OpenSettings,
        SystemIntent.ShowAlarms,
        -> ApprovalNeed.NONE
        // Anything that leaves this app's own screen, or changes what the whole phone will paste: the owner's word
        // first, every time. There is deliberately no configuration under which these become hands-off.
        is SystemIntent.AddEvent,
        is SystemIntent.OpenLink,
        is SystemIntent.ShareText,
        is SystemIntent.WriteClipboard,
        -> ApprovalNeed.OWNER_CARD
    }

    /** The longest countdown we will set: a day, which is the ceiling the platform's own clock app offers. */
    const val MAX_TIMER_SECONDS = 24 * 60 * 60

    /**
     * The verdict before anything is built, prepared or launched.
     *
     * The order inside is the order of the requirement: what the numbers say, then who would receive it, then
     * whether the owner has to answer first. Everything that can be decided without touching a screen is decided
     * here, which is what keeps "we asked the owner, then found out the phone has no clock app" from happening.
     *
     * [IntentHandlerAnswer.Unknown] cannot refuse: a host that cannot resolve intents is not a phone without a
     * clock app, and the device layer repeats the check where a real answer exists.
     */
    fun check(intent: SystemIntent, handler: IntentHandlerAnswer = IntentHandlerAnswer.Unknown): SystemIntentResult {
        invalid(intent)?.let { return SystemIntentResult.Refused(it) }
        handlerRefusal(handler)?.let { return SystemIntentResult.Refused(it) }
        return when (need(intent)) {
            // Nothing to ask: the alarm, the countdown and the settings page are the caller's to send.
            ApprovalNeed.NONE -> SystemIntentResult.Started
            ApprovalNeed.OWNER_CARD -> SystemIntentResult.NeedsOwner(OwnerReason.OutwardIntent)
            // Nothing here may leave the phone unasked; if such an action appears, it is not offered.
            ApprovalNeed.NEVER -> SystemIntentResult.Refused(Refusal.NotSupported)
        }
    }

    /**
     * What is wrong with the numbers, or null when nothing is.
     *
     * Strict on purpose: the previous code coerced (a 25th hour became 23, a zero-second timer became one), which
     * quietly actuated something nobody asked for. A model that asks for 25:00 gets an `invalid_extras` the run can
     * report, and the phone is left alone.
     */
    fun invalid(intent: SystemIntent): Refusal? = when (intent) {
        is SystemIntent.SetAlarm -> when {
            intent.hour !in 0..23 -> Refusal.InvalidExtras
            intent.minute !in 0..59 -> Refusal.InvalidExtras
            // One repeat list, one entry per day, and no eighth day: a day list is either a week or a typo.
            intent.days.any { it !in 1..7 } -> Refusal.InvalidExtras
            intent.days.size > 7 || intent.days.distinct().size != intent.days.size -> Refusal.InvalidExtras
            intent.targetDate != null && intent.days.isNotEmpty() -> Refusal.AlarmDateWithDays
            intent.targetDate != null && runCatching { java.time.LocalDate.parse(intent.targetDate) }.isFailure ->
                Refusal.AlarmDate
            else -> null
        }
        is SystemIntent.SetTimer -> when {
            intent.seconds < 1 -> Refusal.InvalidExtras
            intent.seconds > MAX_TIMER_SECONDS -> Refusal.InvalidExtras
            else -> null
        }
        is SystemIntent.AddEvent -> when {
            intent.title.isBlank() -> Refusal.InvalidExtras
            intent.beginMs <= 0L -> Refusal.InvalidExtras
            // An end that is not after the start is not an event, and the platform would ignore it rather than
            // say so; here it is refused with the code that means "the numbers are wrong".
            intent.endMs != null && intent.endMs <= intent.beginMs -> Refusal.InvalidExtras
            else -> null
        }
        // A page is a closed enum, so there is nothing for the model to get wrong once it is one.
        is SystemIntent.OpenSettings -> null
        SystemIntent.ShowAlarms -> null
        is SystemIntent.OpenLink -> if (linkScheme(intent.url) == null) Refusal.InvalidExtras else null
        is SystemIntent.ShareText -> when {
            intent.text.isBlank() -> Refusal.InvalidExtras
            !PACKAGE_ID.matches(intent.packageName) -> Refusal.InvalidExtras
            else -> null
        }
        is SystemIntent.WriteClipboard -> if (intent.text.isBlank()) Refusal.InvalidExtras else null
    }

    /** ACTION_SET_ALARM accepts a local time, so an explicit date must be its actual next occurrence at commit. */
    fun alarmDateRefusal(intent: SystemIntent.SetAlarm, now: java.time.ZonedDateTime): Refusal? {
        invalid(intent)?.let { return it }
        val date = intent.targetDate?.let(java.time.LocalDate::parse) ?: return null
        val time = java.time.LocalTime.of(intent.hour, intent.minute)
        val target = date.atTime(time)
        if (now.zone.rules.getValidOffsets(target).size != 1) return Refusal.AlarmDateRequiresUi
        if (!target.atZone(now.zone).isAfter(now)) return Refusal.AlarmTimeInPast
        val today = now.toLocalDate()
        val nextDate = if (today.atTime(time).atZone(now.zone).isAfter(now)) today else today.plusDays(1)
        return if (date == nextDate) null else Refusal.AlarmDateRequiresUi
    }

    /**
     * The scheme of [url] when it is one this app will open, or null.
     *
     * Parsed rather than prefix-matched: "httpsomething" starts with "http", and a check that only compared the
     * beginning of the string would let a scheme through that no browser has ever registered.
     */
    fun linkScheme(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase()
        if (scheme !in LINK_SCHEMES) return null
        // A scheme with no rest is not a link, and "https://" alone would open a blank page the model then reads as
        // the wrong app.
        return scheme.takeIf { trimmed.length > scheme.length + 1 }
    }

    /** The only schemes [SystemIntent.OpenLink] will carry. See the type's own comment for why it is a whitelist. */
    val LINK_SCHEMES: Set<String> = setOf("http", "https")

    /**
     * A package id as the platform accepts it. A share target is a package, never a component string: a class name
     * here would let the intent name a screen inside an app the owner never agreed to.
     */
    private val PACKAGE_ID = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")

    /**
     * V-28: who should receive an intent when several apps can.
     *
     * OriginOS can show a chooser, or pick a vivo duplicate of the clock/contacts/settings app, when an intent names
     * no package. The owner's intent here is "the system's own app", so this rule prefers a [IntentHandler.system]
     * handler in the current profile; the phone's own default is the tie-break, then the first remaining handler.
     * A non-system default loses to a system handler on purpose — that is the whole reason this exists.
     *
     * The chosen package is then pinned by the caller (`Intent.setPackage` for `startActivity`, `-n`/`-p` for the
     * shell form), so a chooser cannot appear at all.
     */
    fun chooseHandler(handlers: List<IntentHandler>, defaultPackage: String? = null): IntentHandler? {
        val visible = handlers.filter { it.currentProfile }
        val system = visible.filter { it.system }
        return system.firstOrNull { it.packageName == defaultPackage }
            ?: system.firstOrNull()
            ?: visible.firstOrNull { it.packageName == defaultPackage }
            ?: visible.firstOrNull()
            // Every handler is in another profile: still choose one so `handlerRefusal` can name `work_profile`
            // instead of "nobody", which would be a lie about why nothing opened.
            ?: handlers.firstOrNull { it.system }
            ?: handlers.firstOrNull()
    }

    /** Refused(NoHandler | ThirdPartyHandler | WorkProfile) or null; [IntentHandlerAnswer.Unknown] cannot refuse. */
    fun handlerRefusal(answer: IntentHandlerAnswer): Refusal? = when (answer) {
        is IntentHandlerAnswer.Found -> when {
            // A work-profile copy's screens are not the ones this task can see; sending there would act where
            // nothing can be observed.
            !answer.handler.currentProfile -> Refusal.WorkProfile
            // The whole requirement: the alarm is the platform clock's to set. A third-party handler is refused
            // rather than trusted with an intent we built.
            !answer.handler.system -> Refusal.ThirdPartyHandler
            else -> null
        }
        IntentHandlerAnswer.Nobody -> Refusal.NoHandler
        IntentHandlerAnswer.Unknown -> null
    }

    /**
     * The refusal for a page asked for by wire name, or null when it is one of ours.
     *
     * An unknown page is [Refusal.NotSupported] rather than "open something similar": the whitelist is the whole
     * guarantee, and a settings intent that can name an arbitrary screen is the hole it exists to close.
     */
    fun settingsRefusal(wire: String?): Refusal? =
        if (SettingsPage.fromWire(wire) == null) Refusal.NotSupported else null

    /**
     * The two facts the approval card shows for an intent.
     *
     * The card has two rows, and they are the right two: what is being created and when/where. Returning them here
     * rather than at the call site is what lets the card show a calendar event without the UI learning what an
     * intent is.
     */
    fun cardFacts(intent: SystemIntent): Pair<String, String>? = when (intent) {
        // The card names the recipient and shows the exact words: the owner is confirming what will be shared, not
        // "a share".
        is SystemIntent.ShareText -> intent.packageName to intent.text
        // No recipient row: a clipboard write has no one on the other end. The text is the whole fact.
        is SystemIntent.WriteClipboard -> "" to intent.text
        is SystemIntent.OpenLink -> intent.url to ""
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
    fun handsOverAfterSending(intent: SystemIntent): Boolean = when (intent) {
        // The calendar editor is a screen the owner finishes, so the task's part ends there. A link, a share and a
        // clipboard write are all sent and then done: the app the task was working in is still in front, and the
        // task carries on from that screen.
        is SystemIntent.AddEvent -> true
        is SystemIntent.OpenLink, is SystemIntent.ShareText, is SystemIntent.WriteClipboard,
        is SystemIntent.SetAlarm, is SystemIntent.SetTimer, is SystemIntent.OpenSettings,
        SystemIntent.ShowAlarms,
        -> false
    }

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
        // What the owner approved is what they see: a link they said yes to opens where they can read it, not on a
        // hidden screen they cannot see. The same holds for a share sheet and for a clipboard write they asked for.
        is SystemIntent.OpenLink, is SystemIntent.ShareText, is SystemIntent.WriteClipboard ->
            dev.pocketagent.contracts.MAIN_DISPLAY_ID
        // An alarm and a timer have no editor to finish (and ask for no UI at all when the clock app honours it).
        is SystemIntent.SetAlarm, is SystemIntent.SetTimer, SystemIntent.ShowAlarms -> taskDisplayId
        // A settings page is the model's workspace, not a message to the owner.
        is SystemIntent.OpenSettings -> taskDisplayId
    }

    /** The timer case: a timer that started shows up as a running timer, which the system reports. */
    fun timerLanded(timerRegisteredAfter: Boolean?): Boolean? = timerRegisteredAfter
}
