/*
 * F6c / QUEUE01: what happens to a line the owner says while a task is running — the rules, in one testable place.
 *
 * The queue itself (`FollowUpQueue`) is Mika's and already correct: one claimed item per conversation, cancel only
 * before the claim, everything persisted before it is published. What this file adds is the *decision* the session
 * makes before it touches the queue, because three of those decisions were wrong or missing and each produced a bug
 * the device found:
 *
 *  1. **A line said while the run is frozen on a question is the answer to that question, not a new task.** The
 *     session already had this rule in `sendInternal` — and it is correct — but it lived inside a 60-line method that
 *     also had to be reached before the queue check. Making it a named predicate is what stops a later edit from
 *     reordering one line and quietly queueing an answer that then waits forever (H9 on the device: the owner answered
 *     the question and the reply went behind the run that was asking it).
 *  2. **A line typed after a run has ended is not "queued".** The strip is a promise about *work waiting*; a line whose
 *     run already finished belongs in the chat as its own message. The old code could show "1 queued" for a sentence
 *     the session was about to run, because the queue was written before the send decided.
 *  3. **A queued line can be changed before it starts.** Mika has cancel; the owner also needs "make it say this
 *     instead", and editing must respect the same boundary as cancel: once the item is claimed, its run is starting and
 *     an edit would change the words of something already under way.
 *
 * Nothing here writes to disk; it decides, and the session calls the queue. That split is what makes the rules
 * testable without a session, a model or a device.
 */
package dev.pocketagent.agent.queue

import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.WaitingForOwner

/**
 * What a new line from the owner does, given the state the session is in.
 *
 * A closed set rather than three booleans: the session reads it once with a `when`, so adding a case is a compile
 * error at the one call site instead of a default that silently queues.
 */
sealed interface SendIntake {
    /** Starts now: nothing is running and nothing is being asked. */
    data object Start : SendIntake

    /** The run is frozen on a question and this line **is** the answer to it. */
    data object Answer : SendIntake

    /** Behind the running task, as given. */
    data class Queue(val reason: QueueReason) : SendIntake

    /** The line is refused with this reason (nothing is queued). */
    data class Refuse(val reason: RefuseReason) : SendIntake

    /** What made a line queue, for the strip's one line and for a trace. */
    enum class QueueReason {
        /** A task is actually working. Nothing else queues: an ended task is not a task in flight. */
        Busy,
    }

    enum class RefuseReason {
        /** An empty line with no attachment: there is nothing to run. */
        Empty,

        /** The conversation is closed (the session was torn down); a queue write now would never be drained. */
        Closed,
    }
}

/**
 * The intake rule.
 *
 * Order is the whole content of this object, and each step is first for a reason:
 *  1. **empty** — nothing to run, and queueing it would show a blank row;
 *  2. **answer** — *before* working, because the run asking a question is by definition in flight, and the answer must
 *     reach that run rather than the queue behind it (H9);
 *  3. **working** — the ordinary case;
 *  4. **start**.
 *
 * There is deliberately no "pending ahead" arm: only an actually working run may queue a line. A sentence said after
 * the previous task ended starts a new task even if an older queue entry has not been drained yet; the older entry
 * keeps its place behind that new run. The device bug H9 was a new line showing 已排队… after `engine-ended`.
 *
 * [waiting] is the session's `waitingForOwner`, and only a wait whose actions include
 * [WaitingForOwner.Action.Answer] accepts typed input. A captcha or a payment has a Take-over button, not a reply box,
 * and a sentence typed at one of those is not an answer; it waits behind the run.
 */
object QueueIntake {

    fun decide(
        text: String,
        hasAttachments: Boolean,
        working: Boolean,
        closed: Boolean = false,
        waiting: WaitingForOwner? = null,
    ): SendIntake = when {
        closed -> SendIntake.Refuse(SendIntake.RefuseReason.Closed)
        text.isBlank() && !hasAttachments -> SendIntake.Refuse(SendIntake.RefuseReason.Empty)
        acceptsAnswer(waiting) -> SendIntake.Answer
        working -> SendIntake.Queue(SendIntake.QueueReason.Busy)
        else -> SendIntake.Start
    }

    /**
     * Whether a run is **actually working**, rather than an ended task whose terminal flags have not all cleared.
     *
     * H9 on the vivo: the old engine's `agent-flow` left `thinking = true` after the task row had already ended, so
     * `AgentUiState.busy` stayed true and the next message was queued. The row's own [Row.Task.endedAt] is the
     * authoritative ending; a live planner or loop job is the authoritative "there is work now". A task that has
     * ended with a handoff card up is still an ended task: the owner's next sentence starts a new one, not a
     * queued line behind a card whose run is over.
     */
    fun runWorking(state: AgentUiState, plannerActive: Boolean, loopActive: Boolean): Boolean {
        val task = state.rows.lastOrNull { it is Row.Task } as? Row.Task
        // The row's ending wins over a loop that is still unwinding. A planner job is different: it may be the
        // *next* send planning after this ended row, and that is real work.
        if (task?.endedAt != null && !plannerActive) return false
        return state.busy || plannerActive || loopActive
    }

    /**
     * Whether the wait in flight takes a typed sentence as its answer.
     *
     * Not merely "a wait exists": a captcha and a payment are waits the owner clears on the card, and handing their
     * card a sentence would mark a step done that never happened.
     */
    fun acceptsAnswer(waiting: WaitingForOwner?): Boolean =
        waiting != null && WaitingForOwner.Action.Answer in waiting.actions
}

/**
 * Why an edit or a cancel was refused, or that it worked.
 *
 * [Started] is its own value rather than a bare false: "too late, it is running" is a different sentence from "there is
 * no such line", and the second one happening after the first would send the owner looking for a bug in the queue.
 */
sealed interface QueueEdit {
    data class Edited(val item: QueuedFollowUp) : QueueEdit
    data class Cancelled(val item: QueuedFollowUp) : QueueEdit

    /** It was already claimed: its run is starting, and its words are no longer just a queue entry. */
    data class Started(val item: QueuedFollowUp) : QueueEdit

    /** No such id (in this conversation, or already run/cancelled). */
    data object Gone : QueueEdit
}

/**
 * The queue's mutation rules, over an existing [FollowUpQueue].
 *
 * A thin layer on purpose: the storage and the claim belong to the queue, and what is added here is the *boundary*
 * (claimed means started) plus the edit that the queue did not have. Both are expressed as functions of the queue's
 * own state so a test drives the real queue rather than a model of it.
 */
object QueueEdits {

    /**
     * Replaces the text of a line that has not started.
     *
     * A scheduled line can be edited too — the owner may want the plan's wording rephrased — but its [QueuedFollowUp.
     * windowKey] and [QueuedFollowUp.checkGoal] travel unchanged, because those are the plan's identity and not the
     * owner's words.
     */
    fun edit(queue: FollowUpQueue, id: String, text: String): QueueEdit {
        val item = queue.changes.value.firstOrNull { it.id == id } ?: return QueueEdit.Gone
        if (item.claimed) return QueueEdit.Started(item)
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return QueueEdit.Gone
        val updated = item.copy(text = trimmed)
        // `add` is idempotent by id and clears `claimed`, which is exactly a replacement of an unclaimed line.
        if (!queue.add(updated)) return QueueEdit.Gone
        return QueueEdit.Edited(updated)
    }

    /** Cancels a line that has not started. */
    fun cancel(queue: FollowUpQueue, id: String): QueueEdit {
        val item = queue.changes.value.firstOrNull { it.id == id } ?: return QueueEdit.Gone
        if (item.claimed) return QueueEdit.Started(item)
        val removed = queue.cancel(id) ?: return QueueEdit.Gone
        return QueueEdit.Cancelled(removed)
    }
}

/**
 * When the drain may start, and what it must not start.
 *
 * The session already drains from every way a run can end. The two conditions that were implicit and are now named:
 *
 *  - **a wait is not "free".** `state.busy` is false while a run is frozen on a question (the card is up, nothing is
 *    executing), so a drain during a wait would start the queued line *instead of* hearing the answer, and the run that
 *    asked would never resume;
 *  - **a scheduled line's window may already have been resolved** by another path (a retry, a manual run). Starting it
 *    would report an outcome to a window that is closed, which the plan page reads as a second run.
 */
object QueueDrainGate {

    /**
     * Whether the drain may run now.
     *
     * [waiting] is the session's wait, [busy] its task state: a drain needs neither. Deliberately not `!busy` alone —
     * that is the bug this function exists to prevent.
     */
    fun mayDrain(busy: Boolean, waiting: WaitingForOwner?, closed: Boolean = false): Boolean =
        !closed && !busy && waiting == null

    /**
     * Whether one queued item may start now.
     *
     * [windowResolved] answers for a scheduled line whether its trigger window has already been settled; an ordinary
     * line (no window) is always startable.
     */
    fun mayStart(item: QueuedFollowUp, windowResolved: (String) -> Boolean): Boolean {
        val key = item.windowKey ?: return true
        return !windowResolved(key)
    }
}
