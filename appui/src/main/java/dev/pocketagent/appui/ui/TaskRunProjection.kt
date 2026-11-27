package dev.pocketagent.appui.ui

/**
 * F4's projection lives in `:agent` (`dev.pocketagent.agent.runui`) because the session feeds it: `:appui` may depend
 * on `:agent`, never the other way round.
 *
 * These aliases keep every F4 name working unchanged from the UI package, so the card, the ledger and their tests read
 * exactly as they did. New code should import from `dev.pocketagent.agent.runui`.
 */
typealias RunUiEvent = dev.pocketagent.agent.runui.RunUiEvent
typealias StepUiState = dev.pocketagent.agent.runui.StepUiState
typealias ToolOutcome = dev.pocketagent.agent.runui.ToolOutcome
typealias RunResult = dev.pocketagent.agent.runui.RunResult
typealias TaskRunCard = dev.pocketagent.agent.runui.TaskRunCard
typealias RunThought = dev.pocketagent.agent.runui.RunThought
typealias RunTool = dev.pocketagent.agent.runui.RunTool
typealias RunApproval = dev.pocketagent.agent.runui.RunApproval
typealias RunQuestion = dev.pocketagent.agent.runui.RunQuestion
typealias RunHeld = dev.pocketagent.agent.runui.RunHeld
typealias TaskRunPhase = dev.pocketagent.agent.runui.TaskRunPhase
typealias RunRequestKey = dev.pocketagent.agent.runui.RunRequestKey
typealias TaskRunLedger = dev.pocketagent.agent.runui.TaskRunLedger
typealias RunUi = dev.pocketagent.agent.runui.RunUi

/** F4's fold, under the name the UI used: the same object, reachable as `TaskRunProjection.fold(...)`. */
val TaskRunProjection: RunUi get() = dev.pocketagent.agent.runui.RunUi

/**
 * The card commands, re-exported as a Kotlin object of their own.
 *
 * A `typealias` cannot carry the nested classes, so `TaskRunCommand.Answer(…)` would not resolve; a delegating
 * subclass would not be the same type. These are value-preserving constructors for the one command vocabulary.
 */
object TaskRunCommand {
    fun Answer(key: RunRequestKey, text: String): dev.pocketagent.agent.runui.TaskRunCommand =
        dev.pocketagent.agent.runui.TaskRunCommand.Answer(key, text)

    fun Decide(key: RunRequestKey, allow: Boolean): dev.pocketagent.agent.runui.TaskRunCommand =
        dev.pocketagent.agent.runui.TaskRunCommand.Decide(key, allow)

    fun Cancel(runId: String): dev.pocketagent.agent.runui.TaskRunCommand =
        dev.pocketagent.agent.runui.TaskRunCommand.Cancel(runId)
}
