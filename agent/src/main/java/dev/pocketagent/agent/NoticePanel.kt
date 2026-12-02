package dev.pocketagent.agent

/**
 * The notice panel's two rules, as pure functions so they can be wrong in a test rather than on a phone.
 *
 * Both were bugs found in review (see `NoticePanelTest`):
 *  - dedupe used to default its identity to the **kind** when a caller passed no key, so a second task's
 *    `TERMINAL_FAILED` / `RESULT_UNKNOWN` was swallowed because the first was still on the panel;
 *  - the size cap used `takeLast`, which could evict an unread `RESULT_UNKNOWN` — the one notice that must survive,
 *    because "it may or may not have been sent" is not a line anyone can afford to lose.
 */
object NoticePanel {

    /** How many notices the panel shows; over this, an older *readable* one goes. */
    const val MAX = 8

    /**
     * [list] with [notice] added: replaced in place when the same [SessionNotice.dedupeKey] is already there, and
     * evicting the oldest notice that is **not** a [SessionNoticeKind.RESULT_UNKNOWN] when the panel is full.
     *
     * A notice with no key is always added — two failures are two failures.
     */
    fun add(list: List<SessionNotice>, notice: SessionNotice, max: Int = MAX): List<SessionNotice> {
        val key = notice.dedupeKey
        if (key != null && list.any { it.dedupeKey == key }) return list
        val next = list + notice
        if (next.size <= max) return next
        // Oldest first among the ones it is safe to drop; if everything is a result-unknown, keep them all (the cap
        // is a UI budget, not a licence to lose the one fact that matters).
        val dropAt = next.indexOfFirst { it.kind != SessionNoticeKind.RESULT_UNKNOWN }
        return if (dropAt < 0) next else next.filterIndexed { index, _ -> index != dropAt }
    }

    /**
     * U16 (12-01): a plan that came back means the model works now, so every earlier "the key is invalid" / "no
     * network" / "unreadable reply" strip is stale. On the vivo two of them stayed up through a run that planned fine.
     */
    fun afterPlanOk(list: List<SessionNotice>): List<SessionNotice> = list.filterNot { it.kind in PLANNER_FAILURES }

    /** U17: what is left once a run ends — a note that its app may make sound is about a run that is over. */
    fun afterRunEnded(list: List<SessionNotice>): List<SessionNotice> = list.filterNot { it.kind == SessionNoticeKind.MUTE_NOT_WORKED }

    private val PLANNER_FAILURES = setOf(
        SessionNoticeKind.PLANNER_UNCONFIGURED, SessionNoticeKind.PLANNER_PARSE, SessionNoticeKind.PLANNER_NETWORK,
        SessionNoticeKind.PLANNER_AUTH, SessionNoticeKind.PLANNER_NO_CREDIT, SessionNoticeKind.PLANNER_RATE_LIMITED,
    )

    /** A new conversation keeps only the unread result-unknowns; see [dev.pocketagent.agent.AgentSession.dismissNotice]. */
    fun keptAcrossConversations(list: List<SessionNotice>): List<SessionNotice> =
        list.filter { it.kind == SessionNoticeKind.RESULT_UNKNOWN }
}
