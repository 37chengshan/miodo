package dev.pocketagent.agent

import dev.pocketagent.agent.display.DisplayPlanner
import dev.pocketagent.agent.display.DisplayTool
import dev.pocketagent.agent.display.PlanningNode
import dev.pocketagent.agent.display.TextScreenPlanner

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
class ReplayDisplayPlanner(private val script: List<Step>) : DisplayPlanner, TextScreenPlanner {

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

        /** Hand a human check (a drawn captcha) to the owner, as `need_verification` does. */
        data class Verify(val description: String) : Step

        /**
         * Tap the recognised line whose text contains [label] — the step a page with no accessibility tree allows.
         *
         * Recorded by *text*, like [TapLabel], and for the same reason: an index is minted per observation. The
         * point is taken from the line by the step, never from the recording.
         */
        data class TapTextLabel(val label: String) : Step

        /**
         * Think for [millis] before the next answer — a slow model, for the deadline and approval-window device
         * checks. It is not a turn of its own: the step after it is the answer.
         */
        data class Pause(val millis: Long) : Step
    }

    private var turn = 0

    /** The next answering step, after sitting out any pauses in front of it. */
    private suspend fun nextStep(): Step? {
        var step = script.getOrNull(turn++)
        while (step is Step.Pause) {
            kotlinx.coroutines.delay(step.millis)
            step = script.getOrNull(turn++)
        }
        return step
    }

    override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
        val step = nextStep() ?: return DisplayTool.Wait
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
            is Step.Verify -> DisplayTool.AskUser(step.description, dev.pocketagent.obstacle.HumanReason.CAPTCHA)
            // Only reachable through [nextFromText]; on a tree screen there is nothing to find.
            is Step.TapTextLabel, is Step.Pause -> DisplayTool.Wait
        }
    }

    /**
     * The same recording, for a screen read from its picture.
     *
     * A page with no tree has no labels to match, only recognised lines — so a `tap:` step falls back to matching
     * the line's text. That keeps one script working across a route that walks from a tree page onto a no-tree
     * one: `tap:Network & internet;tap:Internet;tapText:AndroidWifi`.
     */
    override suspend fun nextFromText(
        userText: String,
        lines: List<dev.pocketagent.agent.display.OcrLineView>,
        quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
        done: List<String>,
    ): DisplayTool {
        val step = nextStep() ?: return DisplayTool.Wait
        val wanted = when (step) {
            is Step.TapTextLabel -> step.label
            is Step.TapLabel -> step.label
            else -> return when (step) {
                Step.Back -> DisplayTool.Back
                is Step.Done -> DisplayTool.Done(step.answer)
                is Step.Ask -> DisplayTool.AskUser(step.question)
                is Step.Verify -> DisplayTool.AskUser(step.description, dev.pocketagent.obstacle.HumanReason.CAPTCHA)
                else -> DisplayTool.Wait
            }
        }
        // An exact line first, then a containing one. "Internet" is a substring of "Network & internet", and on
        // the Wi-Fi list both are present: taking the container would tap the back row and walk out of the page.
        val exact = lines.indexOfFirst { it.text.trim().equals(wanted.trim(), ignoreCase = true) }
        val index = if (exact >= 0) exact else lines.indexOfFirst { it.text.contains(wanted, ignoreCase = true) }
        return if (index >= 0) DisplayTool.TapText(index, 0, 0) else DisplayTool.Wait
    }

    companion object {
        /**
         * Parses a harness script: `tap:<label>`, `tapText:<text>`, `type:<label>=<text>`, `back`,
         * `done:<answer>`, `ask:<question>`, `verify:<what>` (a human check), `pause:<ms>` (a slow model before the next answer).
         *
         * Semicolon-separated, so a debug build can be driven from `am start` extras without a config file.
         */
        fun parse(spec: String): ReplayDisplayPlanner = ReplayDisplayPlanner(
            // A semicolon separates steps: a pipe cannot survive ADB's two passes through a shell, and a comma
            // appears in labels (": " is common), so neither of those is usable here.
            spec.split(";").mapNotNull { piece ->
                val trimmed = piece.trim()
                when {
                    trimmed.startsWith("tapText:") -> Step.TapTextLabel(trimmed.removePrefix("tapText:"))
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
                    trimmed.startsWith("verify:") -> Step.Verify(trimmed.removePrefix("verify:"))
                    trimmed.startsWith("pause:") -> trimmed.removePrefix("pause:").toLongOrNull()?.let { Step.Pause(it) }
                    else -> null
                }
            },
        )
    }
}
