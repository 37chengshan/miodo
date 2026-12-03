package dev.pocketagent.agent

import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.contracts.Observation

/**
 * Whether a send task's run ever settled a send.
 *
 * The only "sent" a send task may report is the ledger's, written by the settlement after the tap. A model that
 * answers done without tapping send — or after a tap the guard did not see as a send, or after an approval denial,
 * timeout, or unobservable effect — has proved nothing went out, so that Done is downgraded rather than reported as
 * a delivery (11-22, OCR on the cross-app send stage; R5 closes the single-entry Mika `AgentPlan(to="", body="")`
 * bypass as well).
 */
class SendSettled {
    @Volatile
    var settled: Boolean = false
        private set

    @Volatile
    var attempted: Boolean = false
        private set

    @Volatile
    private var failedSettlement: LoopResult.HandedBack? = null

    @Volatile
    private var lastAttemptFailure: LoopResult.HandedBack? = null

    fun wrap(settle: (String, Observation, Observation?) -> LoopResult): (String, Observation, Observation?) -> LoopResult =
        { key, before, after ->
            attempted = true
            settle(key, before, after).also {
                if (it is LoopResult.HandedBack) {
                    failedSettlement = it
                } else if (it is LoopResult.Done) {
                    // A genuine post-approval settled delivery clears any earlier pre-dispatch refusal/expiry,
                    // while `failedSettlement` stays sticky if a previous dispatched send ended UNKNOWN.
                    lastAttemptFailure = null
                }
                settled = true
            }
        }

    /**
     * Records a send-classified action attempt that did not reach a verified post-send settlement
     * (for example `effect_unobservable`, `auth_cancel`, `approval_expired`, or `send_not_approved`).
     */
    fun noteUnsettledAttempt(reason: String?) {
        attempted = true
        val code = reason?.trim()?.takeIf { it.isNotEmpty() } ?: UNCONFIRMED
        lastAttemptFailure = when (code) {
            "auth_cancel" -> LoopResult.HandedBack(LoopHandback.DECLINED, code)
            "approval_expired" -> LoopResult.HandedBack(LoopHandback.OWNER_TIMEOUT, code)
            "unknown_outcome", "send_unknown", "effect_unverified" -> LoopResult.HandedBack(LoopHandback.UNCERTAIN, code)
            else -> LoopResult.HandedBack(LoopHandback.ENGINE, code)
        }
    }

    /**
     * The run's result, with a model's unsettled "done" downgraded.
     *
     * The owner's own "I finished it myself" is not the model's claim and is kept (11-22, OCR): the session already
     * words it without claiming a verified delivery. [onDowngrade] lets the run's record follow the downgrade, since
     * the loop recorded the model's done before this verdict existed.
     */
    fun verdict(result: LoopResult, sendsMessage: Boolean, onDowngrade: (String) -> Unit = {}): LoopResult {
        if (result !is LoopResult.Done || result.ownerFinished) return result
        val claimsSentWithoutReceipt = !settled && SendIntentDetector.claimsMessageSent(result.answer)
        if (sendsMessage || settled || attempted || claimsSentWithoutReceipt) {
            val failure = failedSettlement
                ?: (if (!settled) lastAttemptFailure ?: unconfirmed() else null)
            if (failure != null) onDowngrade(failure.detail ?: UNCONFIRMED)
            return failure ?: result
        }
        return result
    }

    private fun unconfirmed() = LoopResult.HandedBack(LoopHandback.UNCERTAIN, UNCONFIRMED)

    companion object {
        const val UNCONFIRMED = "send_unconfirmed"
    }
}

/**
 * Pure outbound-send intent detector for single-entry Mika runs where [AgentPlan.to] is empty because the pre-planner
 * LLM call was bypassed, plus a self-claim detector for unverified "message sent" replies.
 */
object SendIntentDetector {
    private val DO_NOT_SEND = Regex(
        """(不要发(送)?|别发(送)?|先不发(送)?|先别发(送)?|不点发送|不要点发送|别点发送|只输入|仅输入|只填|草稿|do\s+not\s+send|don['’]?t\s+send|without\s+sending|draft\s+only)""",
        RegexOption.IGNORE_CASE,
    )

    private val READ_ONLY_MESSAGE_QUERY = Regex(
        """(发了什么|发过什么|谁发(来|的)|有没有.{0,8}(新|未读)?(消息|微信|短信|信息)|看(看|下|一下).{0,12}(消息|微信|短信|聊天记录)|查看.{0,12}(消息|微信|短信|聊天记录)|读(一下)?.{0,10}(消息|微信|短信))""",
        RegexOption.IGNORE_CASE,
    )

    private val EXPLICIT_REPLY_CLAUSE = Regex(
        """(并(回复|回他|回她|发消息)|然后(回复|发消息)|回(他|她|对方|一句)|回复.{0,8}(说|：|:))""",
        RegexOption.IGNORE_CASE,
    )

    private val OUTBOUND_SEND_ZH = listOf(
        Regex("""(给|向|跟|对|替我给|帮我给)[^\n，。！？,.!?]{1,16}(发(一?条|个)?(消息|微信|短信|信息|私信)?|回(一?条|个|一句)?(消息|微信|短信|信息)?|说[：:\s]|留言)"""),
        Regex("""(发|发送)(一?条|个)?(消息|微信|短信|信息|私信)"""),
        Regex("""(回复|转告)[^\n，。！？,.!?]{0,12}(说|：|:|一句)"""),
    )

    private val OUTBOUND_SEND_EN = listOf(
        Regex("""\bsend\s+(a\s+|an\s+)?(message|sms|text|wechat|chat|dm)\b""", RegexOption.IGNORE_CASE),
        Regex("""\btext\s+[A-Za-z0-9_'" -]{1,24}\s+(saying|that)\b""", RegexOption.IGNORE_CASE),
        Regex("""\breply\s+to\s+[A-Za-z0-9_'" -]{1,24}\s+(saying|that|with)\b""", RegexOption.IGNORE_CASE),
    )

    private val NEGATED_SENT_CLAIM = Regex(
        """(未(能)?发送|没(有)?发送|没(有)?发出|无法发送|发送失败|尚未发送|等待.{0,6}确认|请.{0,6}确认|not\s+sent|wasn['’]?t\s+sent|hasn['’]?t\s+been\s+sent|failed\s+to\s+send|unable\s+to\s+send|not\s+delivered)""",
        RegexOption.IGNORE_CASE,
    )

    private val POSITIVE_SENT_CLAIM = listOf(
        Regex("""(消息|微信|短信|信息).{0,6}已(经)?(成功)?(发送|发出|送达)"""),
        Regex("""已(经)?.{0,10}(发给|发送给|回复给)"""),
        Regex("""已(经)?替[您你].{0,10}(发(送|出)|回复)"""),
        Regex("""已(经)?向.{1,10}发送.{0,6}(消息|微信|短信|信息)"""),
        Regex("""\b(message|sms|text)\s+(has\s+been\s+|was\s+|is\s+)?sent\b""", RegexOption.IGNORE_CASE),
        Regex("""\bsent\s+(the\s+|your\s+)?(message|sms|text)\s+to\b""", RegexOption.IGNORE_CASE),
    )

    fun expectsMessageSend(goal: String, planSendsMessage: Boolean = false): Boolean {
        if (planSendsMessage) return true
        val trimmed = goal.trim()
        if (trimmed.isEmpty()) return false
        if (DO_NOT_SEND.containsMatchIn(trimmed)) return false
        if (READ_ONLY_MESSAGE_QUERY.containsMatchIn(trimmed) && !EXPLICIT_REPLY_CLAUSE.containsMatchIn(trimmed)) {
            return false
        }
        return OUTBOUND_SEND_ZH.any { it.containsMatchIn(trimmed) } ||
            OUTBOUND_SEND_EN.any { it.containsMatchIn(trimmed) }
    }

    fun claimsMessageSent(answer: String): Boolean {
        val trimmed = answer.trim()
        if (trimmed.isEmpty()) return false
        if (NEGATED_SENT_CLAIM.containsMatchIn(trimmed)) return false
        return POSITIVE_SENT_CLAIM.any { it.containsMatchIn(trimmed) }
    }
}
