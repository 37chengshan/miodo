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
        // A handback's reason is a whole sentence of its own; see [reasonKey].
        is LoopResult.HandedBack -> ""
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
        LoopHandback.ENGINE -> TextKey.ReasonEngine
        LoopHandback.UNCERTAIN -> TextKey.ReasonUncertain
        LoopHandback.NO_VIEW -> TextKey.ReasonNoView
        LoopHandback.DECLINED -> TextKey.ReasonDeclined
        LoopHandback.NO_LOCK -> TextKey.ReasonNoLock
    }

    /** The reason for a handback, reading `pkg` only where the sentence names the app. */
    fun reasonArgs(handback: LoopHandback, app: String): List<String> =
        if (handback == LoopHandback.NO_VIEW) listOf(app) else emptyList()

    /**
     * The line a verified step shows the owner. The loop's own line (`tap:<label>`, `type:<label>`, `scroll:…`,
     * `back`) is for the model's history; the card says it in words.
     */
    fun stepText(line: String, texts: Texts): String {
        val label = line.substringAfter(':', "")
        return when (line.substringBefore(':')) {
            "tap" -> texts.text(TextKey.StepTapped, label)
            "type" -> texts.text(TextKey.StepTyped, label)
            "scroll" -> texts.text(TextKey.StepScrolled)
            "back" -> texts.text(TextKey.StepWentBack)
            else -> line
        }
    }

    /** The line for a launch that was refused before anything opened. */
    fun launchRefusedLine(pkg: String, reason: LaunchTarget.Refusal): Pair<TextKey, List<String>> =
        TextKey.LoopLaunchRefused to listOf(pkg, reason.name.lowercase())

    /** The refusal in the owner's terms; see [LaunchTarget.Refusal]. */
    fun refusalKey(reason: LaunchTarget.Refusal): TextKey = when (reason) {
        LaunchTarget.Refusal.NOT_INSTALLED -> TextKey.RefusalNotInstalled
        LaunchTarget.Refusal.NO_LAUNCHER -> TextKey.RefusalNoLauncher
        LaunchTarget.Refusal.BLOCKED -> TextKey.RefusalBlocked
    }
}
