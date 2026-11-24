package dev.pocketagent.m0c.display

/**
 * VD-PROD-B-FIX3 / PAIR-FGS: how long a pairing may wait, and what happens when the wait is over.
 *
 * The device run that produced this file: the owner pressed "开始配对" at 23:44:44, went to find Developer
 * options and Wireless debugging (the first pairing always costs a minute or two), and at 23:47:44 the system
 * called time on the foreground service — at which point the process was not in the foreground and the phone
 * raised *"A foreground service of FOREGROUND_SERVICE_TYPE_SHORT_SERVICE did not stop within a timeout"*, an
 * ANR against our app.
 *
 * Two separate limits were being conflated, and this file keeps them apart on purpose:
 *
 *  - **the platform's limit on the service type.** `shortService` may run about three minutes and the number is
 *    not ours to choose (Android's own documentation: "Can only run for a short period of time (about 3
 *    minutes)"). Nothing we do inside the service extends it, so the only defence is to *not be waiting* on it;
 *  - **our own limit on the person.** No platform clock applies any more, so the only thing left to bound is how
 *    long we keep listening. That number is about the person, not the system: the first pairing means finding
 *    Developer options, turning Wireless debugging on (with its confirmation dialog), opening "Pair device with
 *    pairing code", reading six digits and typing them into a notification. Five minutes covers that at a
 *    beginner's pace. When it runs out the state machine says so and returns to a retryable state.
 *
 * Being a plain value object rather than a timer inside the Service is what makes it testable on a JVM: the
 * clock and the notification are both injected, and the decision is a function of elapsed time.
 */
object PairingWindow {

    /**
     * How long the owner has to finish a pairing, from the moment they asked for it.
     *
     * **Five minutes, and the only input is the person.** After the move to `connectedDevice` the platform puts no
     * time limit on this service, so the question is no longer "how long does the system allow" but "how long does
     * a person need". The first pairing is a chain of steps nobody has done before: open Developer options, turn
     * Wireless debugging on and confirm the system's dialog, tap "Pair device with pairing code", read six digits,
     * pull the shade down and type them. A minute and a half covers the last step only; it times out while the
     * owner is still reading the dialog, and then the code they finally type has nobody listening.
     *
     * There is no shorter deadline to respect: nothing in AOSP regenerates the code or invalidates it on a timer
     * while the pairing dialog is open (checked against Settings' `WirelessDebuggingFragment` /
     * `AdbWirelessDialogController`, `AdbDebuggingManager`'s `MSG_PAIR_PAIRING_CODE`, and adb's
     * `pairing_server.cpp` / `pairing_connection.cpp` — none carries a deadline). An earlier version of this
     * comment claimed "the code changes every two minutes"; that was wrong and has been removed.
     */
    const val WAIT_MS = 300_000L

    /** Why a wait ended without a pairing. */
    enum class Ending {
        /** Nothing ended it: the owner typed a code and the attempt is running. */
        StillWaiting,

        /** The owner cancelled. */
        Cancelled,

        /** Our own window ran out: say so and go back to Unpaired, which is a state they can retry from. */
        Expired,
    }

    /**
     * What to do about a wait that started at [startedAtMs], now that it is [nowMs].
     *
     * [alreadyEnded] is the state machine's own answer for "this attempt is no longer in flight" — a cancel, a
     * finished pairing, a failure. It wins over the clock: a wait that has already been resolved must not be
     * re-announced as expired because the callback arrived a moment late.
     */
    fun ending(alreadyEnded: Ending, startedAtMs: Long, nowMs: Long, waitMs: Long = WAIT_MS): Ending =
        if (alreadyEnded != Ending.StillWaiting) alreadyEnded
        else if (nowMs - startedAtMs >= waitMs) Ending.Expired
        else Ending.StillWaiting

    /**
     * The instant the state machine must give up, for a wait that started at [startedAtMs].
     *
     * Exposed so the service can schedule its own stop at the same moment the state machine expires: two
     * independent deadlines are how the notification and the state end up disagreeing.
     */
    fun deadlineFrom(startedAtMs: Long, waitMs: Long = WAIT_MS): Long = startedAtMs + waitMs

    /**
     * How long the prompt must still stay after a code was sent from it.
     *
     * The system keeps a notice that is removed within half a second of its reply, so the reply can be seen: the code
     * box then stands in the shade beside "that code is not right" (5560, 11-24; the same thing spun on vivo).
     */
    fun promptRemovalDelay(repliedAtMs: Long, nowMs: Long): Long =
        if (repliedAtMs <= 0) 0 else (repliedAtMs + REPLY_KEPT_MS - nowMs).coerceIn(0, REPLY_KEPT_MS)

    private const val REPLY_KEPT_MS = 900L
}
