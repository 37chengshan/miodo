package dev.pocketagent.agent.display

/*
 * TOOLS-1124 c11: a step the phone refused mechanically is not a person's problem.
 *
 * Measured on 5560 (real planner, `wait-owner rule=scroll_failed reason=none`): the model scrolled
 * `com.android.settings:id/search_action_bar`, which cannot scroll, the device backend answered `NOT_DISPATCHED
 * scroll_failed`, the engine reported `HANDOFF`, and the loop called `awaitOwner` — so a task that needed one
 * different gesture put a card on screen asking the owner to fix the machine's mistake. That card was the real
 * "this step needs you" on that phone.
 *
 * The rule here is one sentence: **a refusal that provably had no effect is retried by the loop, not handed to the
 * owner.** Everything that could have done something, and everything nobody has classified, still waits for a person.
 */

/**
 * What a mechanical refusal turned out to be.
 *
 * Deliberately three values and not a boolean: the loop's response differs (re-read and nudge; hand back; wait for a
 * person), and collapsing them is how "unknown" would silently become "safe".
 */
sealed interface MechanicalRefusal {
    /**
     * The phone refused, nothing happened, and a different gesture or target would work.
     *
     * [reason] is the backend's own wire name and travels into the model's nudge; [hint] is what the model should do
     * differently, in the model's language (it is an instruction to the model, not copy for the owner).
     */
    data class Retryable(val reason: String, val hint: String) : MechanicalRefusal

    /**
     * A known mechanical failure with no different gesture to try in this run — the screen it was acting on is gone.
     *
     * Handing back rather than waiting: nothing a person does on this phone can restore a display binding that was
     * torn down, and the owner's "handled it" would re-read the same missing screen.
     */
    data class Fatal(val reason: String) : MechanicalRefusal
}

object MechanicalRules {

    /**
     * The refusals that are the machine's, not the owner's.
     *
     * A **whitelist**, on purpose (TOOLS-1124 c11 requirement 1): a reason nobody has listed here is a person's, and
     * a rule added to the engine later gets the safe treatment until somebody classifies it. A blacklist would make
     * every new refusal silently automatic.
     *
     * Two things keep a reason out of this table, and the second one was learned the hard way (c12 S3):
     *  1. **It may have had an effect.** `UNKNOWN` and `DISPATCHED` are filtered before this map is consulted (see
     *     [classify]), so an unconfirmed send can never become an automatic retry.
     *  2. **It is a safety decision.** Anything produced by a sensitivity, ownership or consent judgement is a
     *     person's answer, never a machine's: retrying it would re-ask the model to find a way around a check that
     *     just refused it. `became_sensitive_at_commit` and `stale_epoch` were both in the first version of this
     *     table and both were removed for that reason — the first *is* a sensitivity verdict, and the second is an
     *     ownership verdict about an approval that belonged to another epoch.
     */
    private val RETRYABLE: Map<String, String> = mapOf(
        // The container the model named cannot scroll. The loop's answer is "try another target", and the scroll fix
        // (c11 requirement 3) means the device layer now picks an ancestor first — so reaching here means the whole
        // window had nothing scrollable.
        "scroll_failed" to "that element cannot scroll; the window has nothing scrollable in the direction asked",
        "nothing_to_scroll" to "the window has nothing left to scroll",
        // The text never reached the field: the write is refused, so re-reading and typing again is not a duplicate.
        "text_not_landed" to "the text did not land in the field; read the screen and type it again",
        // The element the model named is gone or was never resolvable: nothing was touched.
        "node_missing" to "that element is no longer on the screen; read it again and pick the one you mean",
        "target_missing" to "that element is no longer on the screen; read it again and pick the one you mean",
        // The gate's own check, before anything is dispatched: the screen moved on while the model was thinking (a
        // search page still opening). It asked the owner about a control nobody needed (5560, 11-24).
        "target_unobservable" to "that element is no longer on the screen; read it again and pick the one you mean",
        // The app's own next page came up while the model was thinking. Anything else on top stays a person's answer.
        "window_replaced" to "the app moved to another page; read the screen again before acting",
        "bounds_unavailable" to "that element has no usable bounds; read the screen again",
        "target_missing_at_rebind" to "the screen changed before the action; read it again",
        "semantic_target_missing_at_rebind" to "the screen changed before the action; read it again",
        "node_target_missing_at_rebind" to "the screen changed before the action; read it again",
        // A submit key with no field (c12 5a, bounded in c13b R2): the step stopped before the gate, so nothing was
        // dispatched. The instruction is the one the step's own result carries, repeated here so the budget's reason
        // names something the table knows.
        "key_needs_field" to "tap the text field first, then press the key",
        // The screen moved between the model's read and its action. Not a duplicate: nothing was dispatched.
        "stale_plan" to "the screen moved while you were deciding; read it again before acting",
        // The observation the step was planned against is no longer *current*: a re-read landed in between, or the
        // backend moved on. These are about the screen moving under the model, which a re-read fixes.
        //
        // Deliberately NOT here (c13b R4): `observation_wrong_task`, `observation_wrong_epoch` and
        // `observation_wrong_display`. Those are not "the screen moved" — they say the observation belongs to a
        // different task, epoch or display, which is an ownership/safety verdict like `stale_epoch`. Retrying one of
        // them asks the model to act on a screen this run does not own.
        "observation_stale" to "the screen was re-read; act on what is in front of you now",
        "observation_stale_generation" to "the screen was re-read; act on what is in front of you now",
        "observation_incarnation_changed" to "the screen was re-read; act on what is in front of you now",
        "observation_superseded" to "the screen was re-read; act on what is in front of you now",
        "observation_from_future" to "the screen was re-read; act on what is in front of you now",
        // Something else came to the front between the read and the action. The allowed-package rule is unchanged:
        // the loop re-reads, and if the new front is not a package this run may act on, the view refuses it and the
        // run ends as OTHER_APP_IN_FRONT — never as an action taken there.
        "foreground_mismatch" to "another app came to the front; read the screen again before acting",
        // Our own UI is in front (the engine's real wire name is `observation_contains_own_ui`; the first version of
        // this table had an invented `observation_own_ui`, a dead key). Safe to retry because the *action* is refused
        // before anything is dispatched — this says the observation contains our window, and the next read is taken
        // after it has gone. It is not an ownership verdict: the screen belongs to the task, it merely also shows our
        // overlay, and acting on the task's own app underneath is what the gate admits.
        "observation_contains_own_ui" to "our own screen is in front; wait for it to close and read again",
    )

    /**
     * The mechanical refusals that end the run instead of being retried.
     *
     * The display lease is gone or was rebuilt: the screen this task was on does not exist any more, so no re-read
     * can help and no person on the phone can bring it back under this run.
     */
    private val FATAL: Set<String> = setOf(
        "display_binding_changed",
    )

    /**
     * Classifies one refusal, or null when a person is genuinely needed.
     *
     * [dispatched] is the loop's own record of whether anything reached the phone for this step; [status] is the
     * engine's `ActionStatus`. Both are checked **before** the table: a refusal that may have had an effect is never
     * mechanical, whatever its reason says, because retrying a send that already happened is the one mistake this
     * whole module exists to prevent.
     */
    fun classify(
        reason: String?,
        status: dev.pocketagent.contracts.ActionStatus?,
        dispatched: Boolean,
    ): MechanicalRefusal? {
        // Fail-closed first. An unconfirmed or confirmed dispatch is not a refusal at all — the engine would report
        // UNKNOWN/COMPLETED — but this guard is what keeps that true after a future refactor.
        if (dispatched) return null
        if (status == dev.pocketagent.contracts.ActionStatus.UNKNOWN ||
            status == dev.pocketagent.contracts.ActionStatus.DISPATCHED
        ) {
            return null
        }
        val key = reason?.trim()?.lowercase() ?: return null
        RETRYABLE[key]?.let { return MechanicalRefusal.Retryable(key, it) }
        if (key in FATAL) return MechanicalRefusal.Fatal(key)
        // Unlisted: the owner's. A new engine reason gets the safe treatment until somebody classifies it.
        return null
    }

    /** Every reason this file treats as mechanical, for a test that wants to assert the whole table. */
    fun mechanicalReasons(): Set<String> = RETRYABLE.keys + FATAL
}
