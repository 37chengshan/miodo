package dev.pocketagent.appui.mascot

import androidx.annotation.StringRes
import dev.pocketagent.appui.R
import java.time.Instant
import java.time.ZoneId

/**
 * M13a: whether the cat may say something right now, and what it would say.
 *
 * The whole point of this file is that it is *pure*: no Compose, no clock, no preferences. The caller snapshots the
 * phone into [DelightOptions], asks [MascotDelightPolicy.choose], and then records the delight in
 * [DelightPrefs]. That is what makes every rule below replayable on the JVM with a fixed clock and a chosen zone.
 *
 * What it deliberately is not: an art director. The states are the eight the mascot already has
 * ([MascotState]); the sentences are resources; the animation is the UI's. This decides "whether" and "which".
 */
enum class DelightTrigger(
    val wire: String,
    /** The mascot state this moment uses; the UI may sequence more than one (see the report). */
    val state: MascotState,
    /** The line, or null when the visual is the whole joke (hearts, a tap). */
    val text: DelightText?,
    /**
     * The trigger's own interval. The global 30 s still applies on top: this is "how often at most", not
     * "how often instead".
     */
    val intervalMs: Long,
    /**
     * The window a one-shot trigger may happen in, or null for a plain interval. Install and night and day and
     * session are the four windows the table names; the window key is computed from [now] and the options.
     */
    val window: DelightWindow? = null,
    /**
     * True for the owner addressing the cat (a sentence, a tap, a hold). Direct interactions use their own interval;
     * the daily cap of two counts the *indirect* ones, which are reactions to ordinary app events.
     */
    val direct: Boolean = true,
) {
    Meow("meow", MascotState.Wave, DelightText.Meow, 30_000),
    CatQuestion("cat_question", MascotState.Peek, DelightText.Purr, 3_600_000),

    /** 「击掌」: Wave's last frame plus a small handprint, which the UI adds. */
    HighFive("high_five", MascotState.Wave, DelightText.HighFive, 60_000),

    /** Two taps on the idle avatar: the existing hearts, then a wave. No line — the hearts are the joke. */
    AvatarDoubleTap("avatar_double_tap", MascotState.Wave, null, 60_000),

    /** A press-and-hold on the idle avatar: the nap still, with one line. */
    AvatarHold("avatar_hold", MascotState.Sleep, DelightText.Nap, 300_000),

    /** The first explicit 晚安 after eggs were switched on: one per night, no background speech. */
    Goodnight("goodnight", MascotState.Sleep, DelightText.Goodnight, 0, DelightWindow.Night),

    /** The welcome flow completed: once per install. */
    SetupDone("setup_done", MascotState.Wave, DelightText.SetupDone, 0, DelightWindow.Install, direct = false),

    /** The first real save of the agent's name: once per install, and the normal rename receipt still shows. */
    NameSaved("name_saved", MascotState.Peek, DelightText.NameSaved, 0, DelightWindow.Install, direct = false),

    /** The first live frame in the small window: once per install; the UI sequences Pickup → Use. */
    FirstLiveFrame(
        "first_live_frame", MascotState.PhonePickup, DelightText.FirstLive, 0, DelightWindow.Install, direct = false,
    ),

    /** Trying an outfit on: the look stays still, nothing about the task changes; once per session. */
    OutfitTry("outfit_try", MascotState.Idle, DelightText.Outfit, 0, DelightWindow.Session, direct = false),

    /** Taking back a forgotten memory: once per calendar day. */
    MemoryUndo("memory_undo", MascotState.Peek, DelightText.MemoryBack, 0, DelightWindow.Day, direct = false),

    /** The owner finishing a paused task themselves: once per calendar day. */
    OwnerFinished("owner_finished", MascotState.Peek, DelightText.OwnerDone, 0, DelightWindow.Day, direct = false),
    ;
}

/** The four windows a one-shot trigger may happen in. */
enum class DelightWindow { Install, Night, Day, Session }

/** The line a delight may say, as a resource so both languages ship together. */
enum class DelightText(@StringRes val resource: Int) {
    Meow(R.string.delight_meow),
    Purr(R.string.delight_purr),
    HighFive(R.string.delight_high_five),
    Nap(R.string.delight_nap),
    Goodnight(R.string.delight_goodnight),
    SetupDone(R.string.delight_setup_done),
    NameSaved(R.string.delight_name_saved),
    FirstLive(R.string.delight_first_live),
    Outfit(R.string.delight_outfit),
    MemoryBack(R.string.delight_memory_back),
    OwnerDone(R.string.delight_owner_done),
    ;

    /** The line as [character] says it: only Momo is a cat, so the meow and the purr follow the chosen look. */
    @StringRes fun resourceFor(character: MascotCharacter): Int = when (this to character) {
        Meow to MascotCharacter.Berry -> R.string.delight_meow_usagi
        Meow to MascotCharacter.Maple -> R.string.delight_meow_kitsu
        Meow to MascotCharacter.Cocoa -> R.string.delight_meow_kuma
        Purr to MascotCharacter.Berry -> R.string.delight_purr_usagi
        Purr to MascotCharacter.Maple -> R.string.delight_purr_kitsu
        Purr to MascotCharacter.Cocoa -> R.string.delight_purr_kuma
        else -> resource
    }
}

/** Where an event came from. Only [Foreground] may ever produce a delight — see [DelightSource]. */
enum class DelightSource {
    /** The owner, in front of the app: typed a sentence, tapped, held, completed something. */
    Foreground,

    /** A read of the screen — never a reason to be cute. */
    Screen,

    /** Something in a conversation that is not the owner's own sentence (a notification, an inbound message). */
    Message,

    /** A system notification was received or posted. */
    Notification,

    /** A scheduled task ran. */
    Schedule,

    /** The model said something. */
    Model,

    /** Our own speech came back through the recogniser. */
    TtsEcho,

    /** An approval card — sensitive by definition. */
    Approval,

    /** Something went wrong. */
    Failure,
}

/** One trigger: what happened, and where it came from. */
data class DelightEvent(
    val trigger: DelightTrigger,
    val source: DelightSource = DelightSource.Foreground,
)

/**
 * Everything the decision depends on, snapshotted.
 *
 * [enabled] is the owner's switch; the rest are properties of the phone this instant. The four `*At` fields are what
 * a previous delight left behind (see [DelightPrefs]); nothing here is mutated by [MascotDelightPolicy.choose].
 */
data class DelightOptions(
    val enabled: Boolean,
    val foreground: Boolean = true,
    val taskRunning: Boolean = false,
    val waitingForOwner: Boolean = false,
    val inCall: Boolean = false,
    /** System "remove animations" or the app's own switch: the delight still happens, as a still frame. */
    val reduceMotion: Boolean = false,
    val lowBattery: Boolean = false,
    val zone: ZoneId = ZoneId.systemDefault(),
    /** This install's identity: the "first time ever" window is per install. */
    val installId: String = "",
    /** This session's identity: the "once per session" window is per session. */
    val sessionId: String = "",
    /** Deadline of the global 30 s cooldown. */
    val globalNextAt: Long = 0L,
    /** Deadline per trigger, from that trigger's own interval. */
    val nextAt: Map<DelightTrigger, Long> = emptyMap(),
    /** Delights already shown on [shownDay] (the two-a-day cap counts the indirect ones). */
    val shownToday: Int = 0,
    val shownDay: String = "",
    /** The window key each windowed trigger was already used in. */
    val usedIn: Map<DelightTrigger, String> = emptyMap(),
)

/** What the cat would do: the state, the line (or none), the one-shot it used, and whether it is a still frame. */
data class Delight(
    val mascotState: MascotState,
    val text: DelightText? = null,
    val oneShotId: String? = null,
    val still: Boolean = false,
)

object MascotDelightPolicy {

    /** The global cooldown for every delight, direct or not: the table's first column, and the room's rule. */
    const val GLOBAL_COOLDOWN_MS = 30_000L

    /** How many *indirect* delights one calendar day may show. The direct ones are the owner talking to the cat. */
    const val DAILY_CAP = 2

    /** The night a 晚安 belongs to: an evening from 18:00, ending at 06:00 the next morning. */
    const val NIGHT_CUTOFF_HOURS = 6L

    /**
     * The verdict, or null when the cat stays quiet.
     *
     * Order: the switch and the phone's state first (nothing a schedule can do about them), then the source, then
     * the rate limits, then the windows. Every "no" is a plain null on purpose: the UI has one thing to check.
     */
    fun choose(event: DelightEvent, options: DelightOptions, now: Long): Delight? {
        if (!options.enabled) return null
        if (!options.foreground) return null
        if (options.taskRunning || options.waitingForOwner || options.inCall) return null
        if (options.lowBattery) return null
        // A delight is the owner's moment with the cat, never an inference about what is on their phone.
        if (event.source != DelightSource.Foreground) return null

        val trigger = event.trigger
        if (now < options.globalNextAt) return null
        if (now < (options.nextAt[trigger] ?: 0L)) return null

        if (!trigger.direct) {
            val day = dayKey(now, options.zone)
            val shown = if (options.shownDay == day) options.shownToday else 0
            if (shown >= DAILY_CAP) return null
        }

        val window = trigger.window
        val oneShot = window?.let { kind ->
            val key = windowKey(kind, now, options)
            if (options.usedIn[trigger] == key) return null
            "${trigger.wire}:$key"
        }

        return Delight(
            mascotState = trigger.state,
            text = trigger.text,
            oneShotId = oneShot,
            still = options.reduceMotion,
        )
    }

    /** The night's own key, from the night's cutoff: 01:00 on the 21st belongs to the night of the 20th. */
    fun nightKey(now: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(now - NIGHT_CUTOFF_HOURS * 3_600_000L).atZone(zone).toLocalDate().toString()

    /** A local calendar day. */
    fun dayKey(now: Long, zone: ZoneId): String = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()

    /** The key of the window a trigger is allowed in, for the "one per …" rules. */
    fun windowKey(window: DelightWindow, now: Long, options: DelightOptions): String = when (window) {
        DelightWindow.Install -> options.installId
        DelightWindow.Night -> nightKey(now, options.zone)
        DelightWindow.Day -> dayKey(now, options.zone)
        DelightWindow.Session -> options.sessionId
    }
}
