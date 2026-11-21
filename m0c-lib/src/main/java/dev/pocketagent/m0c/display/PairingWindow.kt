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
 *  - **our own limit on the person.** Pairing codes expire (the dialog refreshes its code every two minutes),
 *    and a wait that outlives the code produces a wrong-code failure the owner cannot understand. So the state
 *    machine gives up first, deliberately earlier than the platform would, and says why.
 *
 * Being a plain value object rather than a timer inside the Service is what makes it testable on a JVM: the
 * clock and the notification are both injected, and the decision is a function of elapsed time.
 */
object PairingWindow {

    /**
     * How long the owner has to finish a pairing, from the moment they asked for it.
     *
     * Chosen against two numbers, not by taste:
     *  - **the platform's ~3 minutes for `shortService`.** Under it with a margin, so the service is stopped by
     *    us (through the state machine) before the system calls time — 90 s leaves half of the platform window
     *    for the handshake itself, which is the part that must not be cut off;
     *  - **the code's two-minute life.** The dialog regenerates the code every two minutes; a wait longer than
     *    the code produces "wrong code" for a code that was right when it was read.
     *
     * 90 s is also the search timeout the service already uses, so "waiting for a port" and "waiting for the
     * owner" end at the same moment instead of one outliving the other.
     */
    const val WAIT_MS = 90_000L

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
}
