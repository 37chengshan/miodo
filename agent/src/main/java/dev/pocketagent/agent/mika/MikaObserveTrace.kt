package dev.pocketagent.agent.mika

import dev.pocketagent.agent.display.ObserveTraceWriter
import dev.pocketagent.agent.display.PlanningNode
import dev.pocketagent.agent.display.StateLine
import dev.pocketagent.contracts.Observation

/**
 * F5C item 6: raw → filtered → prompt for one Mika observation, under that observation's own stamp.
 *
 * Attempt 4 of the F7 emulator run wrote **zero** observation rows: a Mika run never called F2's
 * [ObserveTraceWriter], so the run that most needed the three-stage file had nothing in it. The old loop writes
 * one row per read at the point it renders the prompt; Mika's loop has no such point in this host — the prompt is
 * the tool's result JSON, which the loop clips and hands to the model.
 *
 * So the row is written where the host does see all three stages: when the read's `ToolResult` arrives at
 * [MikaRun.EventBridge]. At that moment the observation the port handed the model is still the last one read, and
 * the result JSON is exactly what the model got.
 *
 * What each stage is here:
 *  - **raw** — the service's capture, taken one-shot by [ObserveTraceWriter] from `M0cService.takeTrace()`.
 *  - **filtered** — one line per element of that observation, rendered by the same
 *    [dev.pocketagent.agent.ModelPrompts.rowOf] the old loop uses, so the two paths' lines are comparable.
 *  - **prompt** — the clipped `resultJson` the model received, verbatim. Not a re-render: the third stage must be
 *    what was sent, or the file answers a different question than the one it exists for.
 *
 * Not every element of the observation reaches the model: Mika's `ScreenSession` applies its own visibility and
 * model-element limits after the port builds the snapshot. That gap is real and is named in the report rather than
 * papered over by re-deriving a table this host cannot see.
 */
internal class MikaObserveTrace(
    private val writer: ObserveTraceWriter?,
) {
    /** The reads the model's tools make; other tool results are not observations. */
    private val readTools = setOf("phone_observe", "phone_list_elements", "phone_query", "phone_extract")

    /** The last observation handed to the loop, and the row being assembled for it. */
    @Volatile
    private var pending: Observation? = null

    /** Called by the port's own read. */
    fun read(observation: Observation) {
        pending = observation
    }

    /**
     * One tool result, if it is a read.
     *
     * [resultJson] is passed through unchanged: the caller has already clipped it, and a second clip would make the
     * third stage differ from what the model saw.
     */
    fun result(tool: String, resultJson: String) {
        val w = writer ?: return
        if (tool !in readTools) return
        val observation = pending ?: return
        val rows = filteredRows(observation)
        runCatching { w.write(observation = observation, prompt = resultJson, filtered = rows) }
    }

    /**
     * One line per element of this observation, in the order the port listed them.
     *
     * Built from the observation itself, so this file and the gate cannot disagree about which elements existed;
     * the port builds its snapshot from exactly this list. See the class comment for where this stops being the
     * model's own table (Mika's Session applies its own limits after this).
     */
    private fun filteredRows(observation: Observation): List<String> = observation.elements.map { e ->
        dev.pocketagent.agent.ModelPrompts.rowOf(
            PlanningNode(
                // The port keeps the host's ref; a node without one is still a row the model can read.
                ref = e.ref.takeIf { it.isNotBlank() && e.actionable },
                role = e.role,
                label = e.label,
                searchField = e.searchField,
                state = StateLine.of(
                    checkable = e.checkable,
                    checked = e.checked,
                    selected = e.selected,
                    enabled = e.enabled,
                    focused = e.focused,
                    stateDescription = e.stateDescription,
                    secret = e.sensitiveField || e.sensitive,
                ),
            ),
        )
    }
}
