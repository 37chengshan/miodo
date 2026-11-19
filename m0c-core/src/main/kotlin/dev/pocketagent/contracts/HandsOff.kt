package dev.pocketagent.contracts

/**
 * 完全放手 / hands-off (tt 2026-11-19): the engine may approve a sensitive action itself.
 *
 * **Only the person is skipped.** Every check still runs — target digest, the two display-binding rechecks, the
 * one-shot token, stop, and the revalidation immediately before enqueue. That is what keeps "sent exactly once"
 * true when nobody is asked; an auto-approval is a missing *prompt*, not a missing *gate*.
 *
 * The names live here, next to [Approval], because both ends must agree on them: m0c-lib produces the event and
 * the journal line, the agent session consumes the event.
 */
object HandsOff {

    /** Broadcast from m0c-lib to the agent when a sensitive action was approved without the owner. */
    const val EVENT = "agent-approval-auto"

    /** The [dev.pocketagent.contracts.Stage] written instead of `approval_requested` + `authorized`. */
    const val JOURNAL_STAGE = "approval_auto"

    /** Task-card line, both languages. `%1$s` is the recipient (empty for a step that sends nothing). */
    const val CHINESE = "已自动批准：发给 %1\$s"
    const val ENGLISH = "Approved automatically: to %1\$s"

    /**
     * What `approval_auto` records: the same four things the capsule would have shown, so the journal explains
     * an action nobody was asked about.
     */
    fun journalFields(approvalId: String, recipient: String, body: String, targetPkg: String): Map<String, Any?> =
        mapOf(
            "approvalId" to approvalId,
            "recipient" to recipient,
            "body" to body,
            "targetPkg" to targetPkg,
        )
}

/**
 * The hands-off sentence for one approval.
 *
 * The text itself is a string resource (so it follows the app's language); these are the patterns the tests pin
 * and the fallback used where no `Context` exists (the engine's own event payload).
 */
object HandsOffTexts {
    const val EVENT = HandsOff.EVENT
    const val JOURNAL_STAGE = HandsOff.JOURNAL_STAGE

    fun chinesePattern(): String = HandsOff.CHINESE
    fun englishPattern(): String = HandsOff.ENGLISH

    fun autoApproved(recipient: String, chinese: Boolean): String =
        if (chinese) HandsOff.CHINESE.replace("%1\$s", recipient) else HandsOff.ENGLISH.replace("%1\$s", recipient)

    fun journalFields(approvalId: String, recipient: String, body: String, targetPkg: String): Map<String, Any?> =
        HandsOff.journalFields(approvalId, recipient, body, targetPkg)
}
