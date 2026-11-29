package dev.pocketagent.agent

/**
 * G3a: the last few turns of **this** conversation, as the planner is allowed to see them.
 *
 * The vivo run (2026-11-23) showed the cost of sending only the current sentence: the owner followed a task with
 * a sentence that referred back to it, and every follow-up got a question the same conversation had already
 * answered. The planner was never told what was said before.
 *
 * What may be replayed is deliberately narrow — the owner's own sentences and the assistant's *final* reply to
 * each. Nothing else in a row list belongs in a prompt: [Row.Task] carries the plan's steps and app, [Row.Thought]
 * is the model's private reasoning, and the approval card, the live screen and OCR text never appear in rows at
 * all. A task's step details or an approval payload therefore cannot leak through this type: it has no field for
 * them.
 *
 * Two more rules, both of which are about not making the prompt worse:
 *  - **the last reply of a turn wins.** A run posts several assistant lines (the plan announcement, a mute notice,
 *    the result). The one that answers the owner is the last before the next user sentence; taking the first (the
 *    announcement) would teach the model that a task is an announcement.
 *  - **notices are skipped by id.** A line that is the app talking about itself ("couldn't mute X") is not a
 *    reply the owner asked for and is not part of what the next sentence refers to. The session records those rows
 *    as it posts them; a caller with no notices passes an empty set.
 */
object ConversationHistory {

    /** One replayed turn. [owner] true for the owner's sentence, false for the assistant's final reply. */
    data class Turn(val owner: Boolean, val text: String)

    /** Turns the planner is given: four exchanges, which covers "and now the thing I just said" without a wall. */
    const val MAX_TURNS = 8

    /** Per-line cap. A pasted paragraph is background; a prompt that repeats it every turn is a cost. */
    const val MAX_CHARS = 600

    /**
     * The last [maxTurns] turns of [rows], oldest first, ready to be rendered as data.
     *
     * [skipRowIds] is the session's own record of notices it posted; a row in it is never replayed even when it is
     * the last assistant line of a turn. A run with no such rows passes the empty set.
     *
     * A trailing owner sentence with no reply (the one being planned) is dropped: the caller sends that as the
     * current message, and replaying it as a completed exchange would tell the model the question was answered.
     */
    fun recent(rows: List<Row>, skipRowIds: Set<Long> = emptySet(), maxTurns: Int = MAX_TURNS): List<Turn> {
        if (maxTurns <= 0) return emptyList()
        val turns = ArrayList<Turn>()
        var owner: String? = null
        var reply: String? = null
        for (row in rows) {
            when (row) {
                is Row.User -> {
                    appendExchange(turns, owner, reply)
                    owner = row.text
                    reply = null
                }
                is Row.Assistant -> if (row.id !in skipRowIds) reply = row.text
                // The plan card's steps, the live progress and the thinking row are not conversation.
                is Row.Task, is Row.Thought -> Unit
            }
        }
        // The last exchange is only complete once the next sentence arrives — but there may be none, and the most
        // recent exchange is the one that matters most. Flushing here appends it when it has a reply; the open
        // sentence being planned has none and is dropped by [appendExchange] itself.
        appendExchange(turns, owner, reply)
        return turns.takeLast(maxTurns)
    }

    /** Appends one completed exchange; both halves are required (see [recent]). */
    private fun appendExchange(out: MutableList<Turn>, owner: String?, reply: String?) {
        if (owner.isNullOrBlank() || reply.isNullOrBlank()) return
        out += Turn(owner = true, text = owner.trim().take(MAX_CHARS))
        out += Turn(owner = false, text = reply.trim().take(MAX_CHARS))
    }

    /**
     * The data block the planner receives, or null when there is nothing to replay.
     *
     * The words live in [ModelPrompts] with the rest of the model's instructions: this file owns *what* may be
     * replayed, and that is the part with a safety argument behind it, not the phrasing.
     */
    fun block(turns: List<Turn>, language: String): String? {
        if (turns.isEmpty()) return null
        return ModelPrompts.historyBlock(turns.map { it.owner to it.text }, language)
    }
}

/** Resolved intent shared by the display loop and its checkpoints, even after a one-word reply. */
internal fun displayTaskGoal(
    plan: AgentPlan,
    ownerText: String,
    recent: List<ConversationHistory.Turn>,
    language: String,
): String = buildString {
    appendLine(plan.title)
    val app = plan.app.ifBlank { plan.pkg }
    if (app.isNotBlank()) appendLine("App: $app")
    plan.steps.forEach { appendLine("- $it") }
    val previousQuestion = recent.lastOrNull()?.takeIf { !it.owner && ('?' in it.text || '？' in it.text) }
    if (previousQuestion != null) {
        ConversationHistory.block(recent.takeLast(2), language)?.let { appendLine(it) }
    }
    append("Owner: ")
    append(ownerText)
}

/**
 * C1/C7: the same replayed turns, as Mika's own exchange type.
 *
 * [ConversationHistory.recent] already decided *what* may be replayed (the owner's sentences and each task's final
 * reply, never a step, a thought or an approval payload). Mika's loop takes one `Turn` per exchange, so this only
 * pairs the two halves the old planner already sends; no new rule about whose words may travel.
 */
internal fun mikaTurnsOf(
    recent: List<ConversationHistory.Turn>,
): List<com.wangzan101.mika.core.agent.Turn> {
    val out = ArrayList<com.wangzan101.mika.core.agent.Turn>(recent.size / 2)
    var owner: String? = null
    for (turn in recent) {
        if (turn.owner) {
            owner = turn.text
        } else {
            val said = owner ?: continue
            out += com.wangzan101.mika.core.agent.Turn(
                userText = said,
                outcome = turn.text,
                // `recent` only appends a reply to an owner sentence, and a finished task's last reply is what it is.
                status = "succeeded",
            )
            owner = null
        }
    }
    return out
}
