package dev.pocketagent.agent

import dev.pocketagent.m0c.display.TaskDisplayRefusal

/**
 * F13 (VIVO-FINDINGS-1123PM): why the hidden screen could not be used, said as a cause the owner can act on.
 *
 * The device finding was a *wrong sentence*: WLAN was off, the transport said `DISCONNECTED`, and the card said the
 * phone was never paired. The two are different next steps (pair it / turn wireless debugging back on), so the cause
 * is derived from the live connection state rather than from the refusal alone — `NO_TRANSPORT` means "no shell",
 * which is either a pairing that never happened or a link that dropped, and only the connection state knows which.
 *
 * A pure rule on purpose: the session reads the state and asks this, so every value can be tested without a device.
 */
object DegradeCauses {

    /**
     * The cause for a refusal, given the live [readiness].
     *
     * - `DISPLAY_FAILED` — a shell existed and the display still did not come up. Never a pairing problem.
     * - `NO_TRANSPORT` + [ScreenReadiness.NotPaired] — never paired (or revoked): the owner's next step is pairing.
     * - `NO_TRANSPORT` + anything else — a paired channel that is not answering now: connecting, in flight, or
     *   failed. Telling that owner to pair again is the bug this exists to prevent.
     */
    fun forRefusal(refusal: TaskDisplayRefusal, readiness: ScreenReadiness): DegradeCause = when (refusal) {
        TaskDisplayRefusal.DISPLAY_FAILED -> DegradeCause.CREATE_FAILED
        TaskDisplayRefusal.NO_TRANSPORT ->
            if (readiness == ScreenReadiness.NotPaired) DegradeCause.NOT_PAIRED else DegradeCause.DISCONNECTED
    }
}
