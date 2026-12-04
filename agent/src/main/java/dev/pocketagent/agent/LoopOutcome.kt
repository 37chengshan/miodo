package dev.pocketagent.agent

import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult

/**
 * What the owner reads when the loop stops.
 *
 * Every way a run can end gets one sentence, built from a [TextKey] so both shipped languages have it and a
 * missing translation fails the copy test rather than shipping English to a Chinese phone. The loop's own
 * vocabulary (TURNS, STRANDED, UNCERTAIN) is never shown: it says what happened to *their* task.
 */
object LoopOutcome {

    /**
     * What a stopped run got through, read from the card the owner sees.
     *
     * The run's record holds screens, not actions, so it cannot say what was done; the card's verified steps can.
     * Nothing is said about the plan: it is a guess the loop's own actions replace, and listing its items as
     * "not done" told the owner a step they could see finished had not happened. Null when nothing is verified.
     */
    internal fun stopSummary(ui: AgentUiState): dev.pocketagent.engine.StopSummary.Summary? {
        val task = ui.rows.lastOrNull { it is Row.Task } as? Row.Task ?: return null
        // No verified step is not "nothing happened": an action may have gone out unconfirmed. Say nothing then; the
        // handback's own reason describes the state.
        val done = task.steps.count { it.state == StepState.Done }.takeIf { it > 0 } ?: return null
        return dev.pocketagent.engine.StopSummary.Summary(
            didCount = done,
            changedCount = 0,
            lastAction = null,
            notDone = emptyList(),
            unknownCount = 0,
        )
    }

    /** Publish the card and its feedback together: observers must not see an ended card without its verdict. */
    internal fun finish(
        ui: AgentUiState, result: LoopResult, now: Long, handbackReason: String?, keepVerifiedSteps: Boolean = false,
    ): AgentUiState {
        val taskState = when (result) {
            is LoopResult.Done -> TaskState.Done
            is LoopResult.Ask -> TaskState.YourTurn
            is LoopResult.HandedBack -> AgentLogic.refusalOutcome(result.reason == LoopHandback.DECLINED)
        }
        val mood = when (result) {
            is LoopResult.Done -> Mood.Done
            is LoopResult.Ask -> Mood.Waiting
            is LoopResult.HandedBack -> if (taskState == TaskState.Stopped) Mood.Ready else Mood.Tripped
        }
        val task = ui.rows.lastOrNull { it is Row.Task } as? Row.Task
        val ended = task?.let {
            val nextStep = when (taskState) {
                TaskState.Done -> if ((result as? LoopResult.Done)?.verificationPending == true ||
                    keepVerifiedSteps && it.planSteps.size > 1) StepState.Waiting else StepState.Done
                TaskState.Failed -> StepState.Failed
                else -> null
            }
            it.copy(state = taskState, endedAt = now, upcoming = emptyList(), activity = it.activity.finishActivity(now),
                steps = if (nextStep == null) it.steps else it.steps.map { step ->
                    if (step.state == StepState.Current) step.copy(state = nextStep) else step
                },
                reason = when (result) {
                    is LoopResult.Done -> if (result.receipt || result.verificationPending) result.answer else it.reason
                    is LoopResult.Ask -> result.question
                    is LoopResult.HandedBack -> handbackReason
                },
                suggestion = (result as? LoopResult.HandedBack)?.let { back -> actionKey(back.reason) },
            )
        }
        return ui.copy(
            rows = if (ended == null) ui.rows else ui.rows.map { if (it === task) ended else it },
            mood = mood, thinking = false, waiting = null,
            ownerCompletedTaskId = if (result is LoopResult.Done && result.ownerFinished) task?.id else ui.ownerCompletedTaskId,
        )
    }

    /** What may be shown as the assistant: the model's answer, and nothing the app wrote itself. */
    fun modelWords(result: LoopResult): String? = (result as? LoopResult.Done)
        ?.takeUnless {
            it.ownerFinished || it.receipt || it.verificationPending ||
                it.answer == dev.pocketagent.agent.display.CALENDAR_HANDED_OVER
        }
        ?.answer?.takeIf { it.isNotBlank() }

    /** The line for one run's result. Always non-empty: a silent ending is the one thing the owner cannot read. */
    fun line(result: LoopResult, pkg: String): TextKey = when (result) {
        is LoopResult.Done -> TextKey.LoopDone
        is LoopResult.Ask -> TextKey.LoopAsk
        is LoopResult.HandedBack -> TextKey.LoopHandedBack
    }

    /** The argument the line needs: the answer, the question, or nothing when the reason is its own sentence. */
    fun arg(result: LoopResult, pkg: String): String = when (result) {
        is LoopResult.Done -> result.answer
        is LoopResult.Ask -> result.question
        // A handback's reason is a whole sentence of its own; see [reasonKey]. The exception is the app in front,
        // which is a fact the sentence names.
        is LoopResult.HandedBack -> when (result.reason) {
            LoopHandback.OTHER_APP_IN_FRONT, LoopHandback.STUCK_MECHANICAL -> result.detail.orEmpty()
            else -> ""
        }
    }

    /**
     * The handback's own sentence.
     *
     * One key per reason, so a missing translation fails [NoHardCodedCopyTest] instead of shipping English to a
     * Chinese phone. The words describe the consequence, never the mechanic: "the screen stopped changing" tells
     * the owner the phone is stuck, while "STRANDED" tells them nothing they can act on.
     */
    fun reasonKey(handback: LoopHandback): TextKey = when (handback) {
        LoopHandback.TURNS -> TextKey.ReasonTurns
        LoopHandback.TIME -> TextKey.ReasonTime
        LoopHandback.STRANDED -> TextKey.ReasonStranded
        LoopHandback.STALLED -> TextKey.ReasonStalled
        LoopHandback.ENGINE -> TextKey.ReasonEngine
        LoopHandback.INTERNAL -> TextKey.ReasonInternal
        LoopHandback.UNCERTAIN -> TextKey.ReasonUncertain
        LoopHandback.NO_VIEW -> TextKey.ReasonNoView
        // b16: the display is gone, which is a dropped connection — not a screen that went unreadable.
        LoopHandback.DISPLAY_LOST -> TextKey.ReasonDisplayLost
        // H8/H18: the app's process is gone, and the card names it; the sentence is not "unreadable".
        LoopHandback.APP_CLOSED -> TextKey.ReasonAppClosed
        LoopHandback.APP_LAUNCH_FAILED -> TextKey.ReasonAppLaunchFailed
        LoopHandback.EMPTY_TREE -> TextKey.ReasonEmptyTree
        // WeChat's own accessibility mode is off; the sentence names the setting instead of blaming the phone.
        LoopHandback.WECHAT_TREE -> TextKey.ReasonWeChatTree
        // A question the owner skipped or never answered is not a phone refusal; each has its own sentence.
        LoopHandback.OWNER_SKIPPED -> TextKey.ReasonOwnerSkipped
        LoopHandback.OWNER_TIMEOUT -> TextKey.ReasonOwnerTimeout
        // Readable, and not ours. Its own key: the 5560 card claimed it could not read a readable screen.
        LoopHandback.OTHER_APP_IN_FRONT -> TextKey.ReasonOtherApp
        // The retry bound ran out on mechanical refusals: the screen would not move, and nobody was asked.
        LoopHandback.STUCK_MECHANICAL -> TextKey.ReasonStuckMechanical
        LoopHandback.DECLINED -> TextKey.ReasonDeclined
        LoopHandback.NO_LOCK -> TextKey.ReasonNoLock
        // The phone was left locked: nothing was refused and nothing failed, so the sentence is "unlock it and
        // ask again" rather than any of the engine's own reasons.
        LoopHandback.LOCKED -> TextKey.ReasonLocked
        // One key per cause: a rejected key, an empty account, a rate limit, the provider's own error and a
        // network that cannot reach it are five different next steps, and the card must not blur them.
        LoopHandback.MODEL_KEY -> TextKey.ReasonModelKey
        LoopHandback.MODEL_CREDIT -> TextKey.ReasonModelCredit
        LoopHandback.MODEL_RATE -> TextKey.ReasonModelRate
        LoopHandback.MODEL_SERVER -> TextKey.ReasonModelServer
        LoopHandback.MODEL_UNREACHABLE -> TextKey.ReasonModelUnreachable
        LoopHandback.MODEL_REPLY -> TextKey.ReasonModelReply
        // c15: the model kept talking instead of calling a tool. Not the screen's problem, and the sentence says so.
        LoopHandback.MODEL_NO_ACTION -> TextKey.ReasonModelNoAction
        LoopHandback.PROTECTED_SCREEN -> TextKey.ReasonProtectedScreen
        // VD-1124 §3: the app left the agent's display for the owner's and could not be pulled back.
        LoopHandback.ESCAPED_TO_MAIN -> TextKey.ReasonEscapedToMain
        // F5C item 7: a model failure, a spent step budget and a loop that gave up are three different endings.
        // None of them is the gate refusing a step, and the card must not say it is.
        LoopHandback.MODEL_FAILED -> TextKey.ReasonModelFailed
        LoopHandback.STEP_BUDGET -> TextKey.ReasonStepBudget
        LoopHandback.LOOP_GAVE_UP -> TextKey.ReasonLoopGaveUp
    }

    /**
     * The task card's short label for a handback, or null to keep the card's own "didn't finish" line.
     *
     * Only model failures get one: the card's line is one line, and a clause-shaped sentence ("the model
     * service rejected the key. Check it under…") was cut mid-word and repeated the chat line under it.
     */
    fun cardKey(handback: LoopHandback): TextKey? = when (handback) {
        LoopHandback.MODEL_KEY -> TextKey.CardModelKeyShort
        LoopHandback.MODEL_CREDIT -> TextKey.CardModelCreditShort
        LoopHandback.MODEL_RATE -> TextKey.CardModelRateShort
        LoopHandback.MODEL_SERVER -> TextKey.CardModelServerShort
        LoopHandback.MODEL_UNREACHABLE -> TextKey.CardModelUnreachableShort
        LoopHandback.MODEL_REPLY -> TextKey.CardModelReplyShort
        // c15: a model that only talked is a model-service fact, so the card gets its own short line too.
        LoopHandback.MODEL_NO_ACTION -> TextKey.CardModelNoActionShort
        else -> null
    }

    /**
     * The settings page a handback can offer, if any.
     *
     * A wrong key and an empty account are both fixed on the model page, and saying "check your key" without
     * a way to get there is the same dead end as the old sentence. Everything else has no page of ours: a
     * rate limit and a provider outage are waiting, and a network problem is the phone's connection.
     */
    fun actionKey(handback: LoopHandback): ModelSuggestion? = when (handback) {
        LoopHandback.MODEL_KEY, LoopHandback.MODEL_CREDIT -> ModelSuggestion.ModelAndKey
        // A model that will not call tools is worth replacing, which is the same destination for the same reason.
        LoopHandback.MODEL_NO_ACTION -> ModelSuggestion.ModelAndKey
        else -> null
    }

    /** The reason for a handback, reading `pkg` only where the sentence names the app. */
    fun reasonArgs(handback: LoopHandback, app: String): List<String> =
        if (handback == LoopHandback.NO_VIEW || handback == LoopHandback.ESCAPED_TO_MAIN ||
            handback == LoopHandback.APP_CLOSED || handback == LoopHandback.APP_LAUNCH_FAILED ||
            handback == LoopHandback.EMPTY_TREE || handback == LoopHandback.WECHAT_TREE
        ) listOf(app)
        else emptyList()

    private val INTERNAL_REASON_CODE = Regex("^[a-z][a-z0-9_.:-]{0,63}$")

    /**
     * When the loop ended via `end_not_done` (or normalized missing-app failure), [LoopResult.HandedBack.detail]
     * holds the model's human-readable explanation (e.g. Chinese reason). Guard/cancel halts instead pass an
     * internal lowercase code (`cancelled`, `stalled`, `sms_draft_not_saved`). Preserve the model's words for UI
     * display (`TaskRunProjection.reason` and `Row.Task.reason`) rather than replacing them with `ReasonLoopGaveUp`.
     */
    fun modelGaveUpReason(back: LoopResult.HandedBack): String? {
        if (back.reason != LoopHandback.LOOP_GAVE_UP) return null
        val text = back.detail?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (INTERNAL_REASON_CODE.matches(text)) return null
        return text
    }

    /**
     * The line a verified step shows the owner. The loop's own line (`tap:<label>`, `type:<label>`, `scroll:…`,
     * `back`) is for the model's history; the card says it in words.
     */
    fun stepText(line: String, texts: Texts): String {
        val label = shortLabel(line.substringAfter(':', ""))
        return when (line.substringBefore(':')) {
            "tap" -> if (isUnnamed(label)) texts.text(TextKey.StepTappedSpot) else texts.text(TextKey.StepTapped, label)
            "type" -> if (isUnnamed(label)) texts.text(TextKey.StepTypedText) else texts.text(TextKey.StepTyped, label)
            "long_press" ->
                if (isUnnamed(label)) texts.text(TextKey.StepHeldSpot) else texts.text(TextKey.StepHeld, label)
            // The model described what it wanted and the picture found it.
            "locate" -> texts.text(TextKey.StepTapped, label)
            "scroll", "swipe" -> texts.text(TextKey.StepScrolled)
            "key" -> texts.text(if (label == "back") TextKey.StepWentBack else TextKey.StepPressedKey)
            "back" -> texts.text(TextKey.StepWentBack)
            // The rest used to reach the card raw ("system:OpenSettings", 5560 2026-11-21).
            "system" -> when (line.substringAfter(':')) {
                "SetAlarm" -> texts.text(TextKey.StepSetAlarm)
                "SetTimer" -> texts.text(TextKey.StepSetTimer)
                "AddEvent" -> texts.text(TextKey.StepAddEvent)
                else -> texts.text(TextKey.StepOpenSettings)
            }
            "tapText" -> texts.text(TextKey.StepTappedText)
            "open_app" -> texts.text(TextKey.StepOpenedApp, label)
            "scroll_to" -> texts.text(TextKey.StepScrolledTo, label)
            "wait_until" -> if (line.endsWith(" (gone)")) {
                texts.text(TextKey.StepWaitedGone, shortLabel(line.substringAfter(':').removeSuffix(" (gone)")))
            } else {
                texts.text(TextKey.StepWaitedFor, label)
            }
            else -> line
        }
    }

    /** A node with no words of its own is named after its role ("other"), which means nothing to the owner. */
    private fun isUnnamed(label: String): Boolean = label.isBlank() || label == "node" || label == "field" ||
        dev.pocketagent.contracts.ElementRole.entries.any { it.name.lowercase() == label }

    /**
     * A row's label as the card shows it. Accessibility merges a row's title and summary into one label
     * ("Network & internet Mobile, Wi-Fi, hotspot"); the title is what the owner recognises. Counted in code
     * points so Chinese and emoji are never split, and cut at the last space inside the limit when there is one.
     */
    /**
     * A planned step as the card can show it.
     *
     * A model asked for a step writes a sentence: "Launch the Settings app (com.android.settings) from the
     * launcher or an intent", or a Chinese line with a condition in it. On the task card that folds over two
     * lines and carries a package id the owner does not need. The prompt asks for a short phrase; this is the
     * parser's backstop for when it does not get one, using the same limit [shortLabel] uses for row labels.
     */
    internal fun shortStep(step: String): String {
        // A package id in a step is noise: the card already says which app this is.
        val withoutPkg = PKG_IN_STEP.replace(step, " ")
        // A conditional in a step is the model talking to itself; the loop decides those on the screen.
        val withoutParens = PARENTHESISED.replace(withoutPkg, " ").replace(Regex("""\s{2,}"""), " ").trim()
        return shortLabel(withoutParens.ifEmpty { step }.trim().trimEnd('，', ',', '。', '.'))
    }

    private val PKG_IN_STEP = Regex("""\b([a-z][a-z0-9_]*\.){2,}[A-Za-z][A-Za-z0-9_]*\b""")
    private val PARENTHESISED = Regex("""[（(][^)）]{0,120}[)）]""")

    internal fun shortLabel(label: String, max: Int = STEP_LABEL_MAX): String {
        if (label.codePointCount(0, label.length) <= max) return label
        val end = label.offsetByCodePoints(0, max)
        val head = label.substring(0, end)
        // A space right after the limit means the limit already ends on a whole word.
        val cut = if (label[end] == ' ') end else head.lastIndexOf(' ').takeIf { it > 0 } ?: end
        return head.substring(0, cut).trimEnd() + "…"
    }

    private const val STEP_LABEL_MAX = 18

    /** The refusal in the owner's terms; see [LaunchTarget.Refusal]. */
    /** M11: the sentence for a handback whose detail is a refused system intent, or null for any other detail. */
    fun intentRefusalKey(detail: String?): TextKey? = IntentCopy.refusalOf(detail)?.let(IntentCopy::key)

    fun refusalKey(reason: LaunchTarget.Refusal): TextKey = when (reason) {
        LaunchTarget.Refusal.NOT_INSTALLED -> TextKey.RefusalNotInstalled
        LaunchTarget.Refusal.NO_LAUNCHER -> TextKey.RefusalNoLauncher
        LaunchTarget.Refusal.BLOCKED -> TextKey.RefusalBlocked
    }
}
