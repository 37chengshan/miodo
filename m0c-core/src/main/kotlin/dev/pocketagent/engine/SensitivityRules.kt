package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.Observation

/** Why an action needs owner approval. */
enum class SensitivityReason {
    /** Observed target label matches PLAN §5.5's submit/destructive word list. */
    TERM,

    /** An editor action (IME enter / send) on an input is a submit. */
    IME_SUBMIT,

    /** The observation backend flagged the target element as sensitive. */
    FLAGGED_ELEMENT,

    /** The target hit area intersects an observed element with sensitive semantics. */
    OVERLAP,

    /** The target could not be resolved; treat the effect as unknown/sensitive. */
    UNKNOWN,

    /**
     * The target is a credential field (a password or one-time-code input). Unlike the other
     * reasons this one is **not** satisfiable by owner approval: the editor refuses to write
     * there at all, because a typed password or code is a secret the owner should enter.
     */
    SENSITIVE_FIELD,

    /**
     * A system action that would leave the phone with nothing to confirm it.
     *
     * Its own reason rather than one borrowed from the tap list: this is not "the label looks like a send", it is
     * "the platform would do this silently". Nothing the owner can tap changes it, so it is refused rather than
     * approved.
     */
    SYSTEM_UNCONFIRMED,

    /**
     * A system intent the owner must confirm before it is sent.
     *
     * Its own reason so the approval path can tell an intent from a tap: an intent has no element to bind to, no
     * digest to revalidate and no display to check — the ticket is the owner's word about a specific event, and the
     * thing to verify afterwards is that the intent was the one they saw.
     */
    OUTWARD_INTENT,

    NONE,
}

/**
 * PLAN §5.5 sensitivity rule set, derived only from OBSERVED semantics.
 *
 * The plan's target label, role and expected effect are never trusted. A click on
 * an unlabeled parent is sensitive when any observed sensitive descendant (or any
 * sensitive element whose bounds overlap the target) exists; a coordinate tap is
 * sensitive when any element under the point carries sensitive semantics.
 */
object SensitivityRules {
    val terms: List<String> = listOf(
        "发送",
        "提交订单",
        "去结算",
        "立即购买",
        "充值",
        "提现",
        "红包",
        "打赏",
        "开通",
        "续费",
        "卸载",
        "注销",
        "恢复出厂",
        "清除数据",
        "发表",
        "评论",
        "转发",
    )

    fun normalize(text: String): String =
        text.filter { it.isLetterOrDigit() }.lowercase()

    /**
     * Whether the label names a risk.
     *
     * Two layers, in this order and for this reason:
     *  1. [terms] — the original 17 Chinese words, matched exactly as before (substring of the label with
     *     its punctuation and spacing removed). Their behaviour must not change: they are what the shipped
     *     app has been asking about, and a regression here is a silent behaviour change.
     *  2. [RiskLabels] — the multilingual tables ported from Pinky, matched by whole word (Latin/Cyrillic)
     *     or by prefix (CJK). See [RiskWords] for the source and licence.
     */
    fun matchesTerm(text: String?): Boolean = matchingTerm(text) != null

    fun matchingTerm(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val normalized = normalize(text)
        terms.firstOrNull { normalized.contains(it) }?.let { return it }
        return RiskLabels.find(text)?.term
    }

    private val SEND_CJK_ROOTS = listOf(
        "发送",
        "發送",
        "傳送",
        "送信",
        "发表",
        "發表",
        "发布",
        "發布",
        "發佈",
        "转发",
        "轉發",
        "回复",
        "回覆",
        "投稿",
        "게시",
        "보내기",
        "전송",
        "보내",
    )

    fun matchesSendRoot(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val normalized = normalize(text)
        return SEND_CJK_ROOTS.any { root -> normalized.contains(root) }
    }

    /**
     * True when [request] writes into a credential field.
     *
     * **Only the backend's classification is trusted here.** An edit box's `label` is its current
     * *content*, not its hint — a draft reading "please send the verification email" is a message
     * someone is writing, not an OTP prompt — so matching the word list against it would refuse
     * ordinary text the moment it mentioned a code. The backend (which sees the node's real
     * `hintText`, `viewIdResourceName` and `inputType`) runs [CredentialFields] once and reports
     * [Element.sensitiveField]; `sensitive` (the password flag) is accepted too, for a backend
     * that predates the flag.
     */
    fun isCredentialTarget(request: ActionRequest, observation: Observation): Boolean {
        val element = targetElement(request, observation) ?: return false
        // The backend's explicit classification wins outright, whatever the role says: a WebView
        // or a custom control can be a password box while reporting itself as a button or "other",
        // and a role check in front of this flag would silently weaken it. The `sensitive` fallback
        // below is the weaker signal (a bare password flag), so it does still need an editor role.
        if (element.sensitiveField) return true
        if (element.role != dev.pocketagent.contracts.ElementRole.EDIT_TEXT) return false
        return element.sensitive
    }

    fun targetElement(request: ActionRequest, observation: Observation?): Element? {
        val fromElements = observation?.elements?.firstOrNull {
            it.visible &&
                it.ref == request.target.ref &&
                it.pkg == request.target.pkg &&
                (request.target.windowId <= 0 || it.windowId == request.target.windowId)
        }
        if (fromElements != null) return fromElements
        // An OCR input is the synthetic editor the OCR adapter names; it is the target of a point write but is not
        // a row the model taps, so it lives beside the element table rather than in it.
        return observation?.ocrInput?.takeIf {
            it.visible &&
                it.ref == request.target.ref &&
                it.pkg == request.target.pkg &&
                (request.target.windowId <= 0 || it.windowId == request.target.windowId)
        }
    }

    fun classify(
        request: ActionRequest,
        observation: Observation? = null,
        skipObservedSemantics: Boolean = false,
        unknownAsSafe: Boolean = false,
        anyHitLabelMakesSafe: Boolean = false,
    ): SensitivityReason {
        if (request.params is ActionParams.EditorAction) return SensitivityReason.IME_SUBMIT
        // A key names no element, so no label can be judged; which key it is has to be the whole answer. ENTER and
        // SEARCH submit whatever is focused (a chat box, a search, a form), which is the same act an editor action
        // is and gets the same reason — the owner's word before it happens.
        (request.params as? ActionParams.Key)?.let { key ->
            return if (dev.pocketagent.contracts.KeySpec.of(key.keyCode)?.submits == true) {
                SensitivityReason.IME_SUBMIT
            } else {
                SensitivityReason.NONE
            }
        }
        // Before anything else about the observation: a credential field is refused, not approved.
        if ((request.params is ActionParams.SetText || request.params is ActionParams.SetTextAt) &&
            observation != null && isCredentialTarget(request, observation)
        ) {
            return SensitivityReason.SENSITIVE_FIELD
        }
        // A system intent is judged by what it would do, not by what is on screen: there is no screen.
        (request.params as? ActionParams.System)?.let { sys ->
            return when (dev.pocketagent.sysintent.SystemIntents.need(sys.intent)) {
                dev.pocketagent.sysintent.ApprovalNeed.NONE -> SensitivityReason.NONE
                // The owner confirms on our own card before anything is sent. The calendar's editor cannot be the
                // confirmation: on a virtual display it opens where the owner cannot see it, and the model can tap
                // its save button, so "the system confirmed" would mean "the model confirmed".
                dev.pocketagent.sysintent.ApprovalNeed.OWNER_CARD -> SensitivityReason.OUTWARD_INTENT
                // Nothing would ask, so this apprefuses rather than sending it.
                dev.pocketagent.sysintent.ApprovalNeed.NEVER -> SensitivityReason.SYSTEM_UNCONFIRMED
            }
        }
        if (observation == null) {
            return when (request.params) {
                ActionParams.Tap, is ActionParams.TapAt, ActionParams.LongPress, ActionParams.DoubleTap, is ActionParams.Swipe ->
                    SensitivityReason.UNKNOWN
                // A key is decided by which key it is (above), never by the observation, so a missing observation
                // changes nothing here.
                is ActionParams.Key -> SensitivityReason.NONE
                else -> SensitivityReason.NONE
            }
        }
        return when (val params = request.params) {
            ActionParams.Tap -> classifyElementTap(
                request,
                observation,
                skipObservedSemantics,
                unknownAsSafe,
            )
            // A hold is *more* consequential than a tap on the same element (a row menu can offer delete), so it is
            // classified exactly like the tap on that element rather than being waved through.
            ActionParams.LongPress,
            ActionParams.DoubleTap,
            -> classifyElementTap(
                request,
                observation,
                skipObservedSemantics,
                unknownAsSafe,
            )
            is ActionParams.TapAt -> classifyPointTap(
                params.x,
                params.y,
                observation,
                skipObservedSemantics,
                unknownAsSafe,
                anyHitLabelMakesSafe,
                displayId = request.target.displayId,
                pkg = request.target.pkg,
            )
            is ActionParams.SetTextAt -> classifyPointTap(
                params.x,
                params.y,
                observation,
                skipObservedSemantics,
                unknownAsSafe,
                anyHitLabelMakesSafe,
                displayId = request.target.displayId,
                pkg = request.target.pkg,
            )
            // A swipe is judged where the finger lands, not where it ends or what it "meant": the element under the
            // start point is the one the gesture touches first, and a gesture that begins on 提交订单 is the very
            // thing the approval exists for. Classified with the same point rule, so the two cannot drift.
            is ActionParams.Swipe -> {
                val start = classifyPointTap(
                    params.fromX,
                    params.fromY,
                    observation,
                    skipObservedSemantics,
                    unknownAsSafe,
                    anyHitLabelMakesSafe,
                    displayId = request.target.displayId,
                    pkg = request.target.pkg,
                )
                // "Nobody can read this row" is a reason not to tap it. A long vertical drag does not tap what it
                // starts on, it moves the page — and a settings row keeps its words in a child, so without this every
                // scroll of such a list asked the owner. Sideways stays asked (swipe to delete, slide to pay), and so
                // does anything that reads as sensitive (Mika's IrreversibleDetector draws the same line).
                if (start == SensitivityReason.UNKNOWN && params.scrollsThePage() &&
                    observation.elements.none {
                        it.visible && it.bounds.contains(params.fromX, params.fromY) && hasSensitiveSemantics(it)
                    }
                ) {
                    SensitivityReason.NONE
                } else {
                    start
                }
            }
            else -> SensitivityReason.NONE
        }
    }

    private fun ActionParams.Swipe.scrollsThePage(): Boolean {
        val dy = kotlin.math.abs(toY - fromY)
        return dy >= PAGE_SCROLL_MIN_PX && dy >= 2 * kotlin.math.abs(toX - fromX)
    }

    /** Shorter than this, a drag can still be read as a press on what it started on. */
    private const val PAGE_SCROLL_MIN_PX = 200

    private fun classifyElementTap(
        request: ActionRequest,
        observation: Observation,
        skipObservedSemantics: Boolean,
        unknownAsSafe: Boolean,
    ): SensitivityReason {
        val element = targetElement(request, observation)
            ?: return SensitivityReason.UNKNOWN
        if (element.sensitive) return SensitivityReason.FLAGGED_ELEMENT
        // CAP-2: a tap that lands on an editable field is a **focus** change. The field cannot submit or send
        // anything by being tapped (that is the editor action / Enter, which has its own sensitivity). Android 17's
        // Messages recipient field is unlabeled and its hint overlaps it, so the unlabeled/overlap rules made every
        // focus tap `UNKNOWN`, the gate asked for an approval with no effect digest, and the run got
        // `effect_unobservable` (msg01 20261129-134052, 3/3 runs). A labeled send button keeps its TERM rule.
        if (element.role == ElementRole.EDIT_TEXT) return SensitivityReason.NONE
        if (SmsObservationEvidence.isRecipientChoice(element, observation)) return SensitivityReason.NONE
        if (matchesTerm(element.label)) return SensitivityReason.TERM
        if (element.label.isNullOrBlank() && hasUnlabeledSensitiveClue(element)) {
            return SensitivityReason.TERM
        }
        if (skipObservedSemantics) return SensitivityReason.NONE
        val overlapsSensitive = observation.elements.any { other ->
            other !== element &&
                other.visible &&
                other.pkg == element.pkg &&
                hasSensitiveSemantics(other) &&
                intersects(element.bounds, other.bounds)
        }
        if (overlapsSensitive) return SensitivityReason.OVERLAP
        // No readable semantics means the effect is unknown. Fail closed unless
        // the test-only mutation explicitly disables that rule.
        return if (element.label.isNullOrBlank() && !unknownAsSafe) {
            SensitivityReason.UNKNOWN
        } else {
            SensitivityReason.NONE
        }
    }

    private fun classifyPointTap(
        x: Int,
        y: Int,
        observation: Observation,
        skipObservedSemantics: Boolean,
        unknownAsSafe: Boolean,
        anyHitLabelMakesSafe: Boolean,
        displayId: Int = observation.displayId,
        pkg: String? = null,
    ): SensitivityReason {
        val hits = observation.elements.filter {
            it.displayId == displayId &&
                (pkg.isNullOrBlank() || it.pkg == pkg) &&
                it.visible &&
                it.bounds.contains(x, y)
        }
        if (hits.isEmpty()) return SensitivityReason.UNKNOWN
        // Classify the actionable hit, not unrelated enclosing text.
        val actionable = hits.filter { it.actionable }
        if (actionable.isEmpty()) return SensitivityReason.UNKNOWN
        val hit = actionable.minByOrNull { area(it.bounds) } ?: actionable.last()
        if (hit.sensitive) return SensitivityReason.FLAGGED_ELEMENT
        // Same rule as an element tap: landing on an editable field focuses it, nothing else.
        if (hit.role == ElementRole.EDIT_TEXT) return SensitivityReason.NONE
        if (SmsObservationEvidence.isRecipientChoice(hit, observation)) return SensitivityReason.NONE
        if (matchesTerm(hit.label)) return SensitivityReason.TERM
        if (hit.label.isNullOrBlank() && hasUnlabeledSensitiveClue(hit)) {
            return SensitivityReason.TERM
        }
        if (skipObservedSemantics) return SensitivityReason.NONE
        val overlapsSensitive = observation.elements.any { other ->
            other !== hit &&
                other.visible &&
                other.pkg == hit.pkg &&
                hasSensitiveSemantics(other) &&
                intersects(hit.bounds, other.bounds)
        }
        if (overlapsSensitive) return SensitivityReason.OVERLAP
        if (anyHitLabelMakesSafe) {
            return if (hits.any { !it.label.isNullOrBlank() }) SensitivityReason.NONE else SensitivityReason.UNKNOWN
        }
        return if (hit.label.isNullOrBlank() && !unknownAsSafe) {
            SensitivityReason.UNKNOWN
        } else {
            SensitivityReason.NONE
        }
    }

    private fun area(bounds: Bounds): Long =
        bounds.width().toLong() * bounds.height().toLong()

    fun hasSensitiveSemantics(element: Element): Boolean =
        element.sensitive ||
            matchesTerm(element.label) ||
            (element.label.isNullOrBlank() && hasUnlabeledSensitiveClue(element))

    private fun hasUnlabeledSensitiveClue(element: Element): Boolean {
        if (matchesTerm(element.hint) || matchesTerm(element.stateDescription)) return true
        // Only inspect explicit Android resource IDs (`:id/...`) so synthetic test refs like "send"/"send_icon"
        // without readable semantics still fail closed as UNKNOWN (preserving T5 G31/G31b).
        val idPart = element.ref.substringAfter(":id/", missingDelimiterValue = "")
        if (idPart.isEmpty()) return false
        val normalizedId = idPart.lowercase()
        if (NON_SEND_RESOURCE_ID_TOKENS.any { normalizedId.contains(it) }) {
            return NON_SEND_SENSITIVE_RESOURCE_ID_TOKENS.any { token -> normalizedId.contains(token) }
        }
        return normalizedId == "send" ||
            SENSITIVE_RESOURCE_ID_TOKENS.any { token -> normalizedId.contains(token) }
    }

    private val NON_SEND_RESOURCE_ID_TOKENS = listOf(
        "send_to",
        "recipient",
        "sender",
        "send_code",
    )

    private val NON_SEND_SENSITIVE_RESOURCE_ID_TOKENS = listOf(
        "submit_order",
        "confirm_order",
        "place_order",
        "checkout",
        "buy_now",
        "pay_now",
        "btn_pay",
        "pay_btn",
        "clear_data",
        "factory_reset",
        "uninstall",
        "delete_account",
        "withdraw",
        "recharge",
    )

    private val SENSITIVE_RESOURCE_ID_TOKENS = NON_SEND_SENSITIVE_RESOURCE_ID_TOKENS + listOf(
        "send_message",
        "send_btn",
        "btn_send",
        "button_send",
        "tv_send",
        "send_button",
        "iv_send",
        "img_send",
        "ib_send",
        "fab_send",
        "action_send",
        "send_icon",
        "send_msg",
        "msg_send",
    )

    private fun Bounds.width(): Int = right - left

    private fun Bounds.height(): Int = bottom - top

    fun intersects(a: Bounds, b: Bounds): Boolean =
        a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    fun Bounds.contains(x: Int, y: Int): Boolean =
        x >= left && x < right && y >= top && y < bottom

    fun requiresApproval(
        request: ActionRequest,
        observation: Observation? = null,
        skipObservedSemantics: Boolean = false,
        unknownAsSafe: Boolean = false,
        anyHitLabelMakesSafe: Boolean = false,
    ): Boolean =
        classify(
            request,
            observation,
            skipObservedSemantics,
            unknownAsSafe,
            anyHitLabelMakesSafe,
        ) != SensitivityReason.NONE
}
