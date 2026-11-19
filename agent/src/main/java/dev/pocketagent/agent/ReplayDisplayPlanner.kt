package dev.pocketagent.agent

import dev.pocketagent.agent.display.DisplayPlanner
import dev.pocketagent.agent.display.DisplayTool
import dev.pocketagent.agent.display.PlanningNode

/**
 * A recorded planner for device runs where a real model is not the thing under test.
 *
 * The device harness proves that a task is launched on the right display, that every action passes the same
 * gate, and that steps reach the task row. A model leg would prove those *plus* the model, and would need a key
 * on a machine that must not have one — so the loop is fed a script instead, one answer per turn.
 *
 * The script names elements by their **label**, never by ref: a ref is minted per observation and replaying a
 * recorded one would test nothing but the recorder. A label that is not on screen is not invented — the planner
 * falls back to [DisplayTool.Wait], which is what the loop does with an unusable answer anyway.
 */
class ReplayDisplayPlanner(private val script: List<Step>) : DisplayPlanner {

    /** One turn of the recording. */
    sealed interface Step {
        /** Tap the first node whose label contains [label]. */
        data class TapLabel(val label: String) : Step

        /** Replace the text of the first editable node whose label contains [label]. */
        data class TypeInto(val label: String, val text: String) : Step

        /** Press back. */
        data object Back : Step

        /** Answer the owner. */
        data class Done(val answer: String) : Step

        /** Ask the owner. */
        data class Ask(val question: String) : Step
    }

    private var turn = 0

    override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
        val step = script.getOrNull(turn++) ?: return DisplayTool.Wait
        return when (step) {
            is Step.TapLabel -> {
                val node = nodes.firstOrNull { it.ref != null && it.label?.contains(step.label, ignoreCase = true) == true }
                node?.ref?.let { DisplayTool.Tap(it) } ?: DisplayTool.Wait
            }
            is Step.TypeInto -> {
                val node = nodes.firstOrNull { it.ref != null && it.label?.contains(step.label, ignoreCase = true) == true }
                node?.ref?.let { DisplayTool.Type(it, step.text) } ?: DisplayTool.Wait
            }
            Step.Back -> DisplayTool.Back
            is Step.Done -> DisplayTool.Done(step.answer)
            is Step.Ask -> DisplayTool.AskUser(step.question)
        }
    }

    companion object {
        /**
         * Parses a harness script: `tap:<label>`, `type:<label>=<text>`, `back`, `done:<answer>`, `ask:<question>`.
         *
         * Semicolon-separated, so a debug build can be driven from `am start` extras without a config file.
         */
        fun parse(spec: String): ReplayDisplayPlanner = ReplayDisplayPlanner(
            // A semicolon separates steps: a pipe cannot survive ADB's two passes through a shell, and a comma
            // appears in labels (": " is common), so neither of those is usable here.
            spec.split(";").mapNotNull { piece ->
                val trimmed = piece.trim()
                when {
                    trimmed.startsWith("tap:") -> Step.TapLabel(trimmed.removePrefix("tap:"))
                    trimmed.startsWith("type:") -> {
                        val body = trimmed.removePrefix("type:")
                        val label = body.substringBefore("=")
                        val text = body.substringAfter("=", "")
                        if (label.isBlank()) null else Step.TypeInto(label, text)
                    }
                    trimmed == "back" -> Step.Back
                    trimmed.startsWith("done:") -> Step.Done(trimmed.removePrefix("done:"))
                    trimmed.startsWith("ask:") -> Step.Ask(trimmed.removePrefix("ask:"))
                    else -> null
                }
            },
        )
    }
}
