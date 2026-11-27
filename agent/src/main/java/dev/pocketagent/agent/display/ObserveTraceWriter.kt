/*
 * The three-stage observation record: what the tree had, what survived the filter, and what the model was told.
 *
 * Why (loop/evidence/2026-11-27-jd-m6mini): on the JD home page the prompt's only row near the search bar was
 * `- (not actionable) other: 搜索栏`, and nothing could say which stage lost the rest. This file joins the two halves
 * that already exist — the service's raw tree (`M0cService.takeTrace`) and this turn's rendered prompt — into one line
 * per observation, keyed by the observation's own stamp so a record can never belong to another screen.
 *
 * It emits; it never decides. A build with the trace off does nothing here, and a failure to write is swallowed: a
 * diagnostic must not be able to fail a run.
 */
package dev.pocketagent.agent.display

import dev.pocketagent.contracts.Observation
import dev.pocketagent.m0c.ObserveTrace
import dev.pocketagent.m0c.ObserveTraceRecord
import dev.pocketagent.m0c.TraceCapture

/**
 * Aligns one observation's raw tree, its filtered table and its prompt.
 *
 * [takeCaptures] is the service's one-shot hand-over: the raw records of the capture this observation came from.
 * [lease] is the lease the display was registered with (null on the owner's screen), so a record from a virtual screen
 * says which lease produced it.
 */
internal class ObserveTraceWriter(
    private val trace: ObserveTrace,
    private val runId: String,
    private val takeCaptures: () -> List<TraceCapture>,
    private val lease: () -> String? = { null },
) {
    /**
     * Writes this observation's record.
     *
     * [prompt] is the exact screen section the model was given — the caller passes the string it rendered, so the third
     * stage cannot be a re-derivation that drifts from what was sent. [filtered] is the same rendering, one entry per
     * element of the table, in prompt order.
     *
     * A capture of a window the observation does not name is still recorded, under its own window id: a popup or an IME
     * has its own tree, and "was the node even in that window" is exactly the question the file answers.
     */
    fun write(
        observation: Observation,
        prompt: String?,
        filtered: List<String>,
        source: ScreenSource = ScreenSource.TREE,
    ) {
        if (!trace.enabled) return
        val captures = runCatching(takeCaptures).getOrDefault(emptyList())
        if (captures.isEmpty()) return
        // The observation's own windows first, in its order; the rest of the read's windows after them.
        val named = observation.windows.map { it.windowId }
        val ordered = captures.sortedBy { named.indexOf(it.windowId).let { index -> if (index < 0) named.size else index } }
        val leaseId = runCatching(lease).getOrNull()
        ordered.forEach { capture ->
            runCatching {
                trace.write(
                    record = ObserveTraceRecord(
                        runId = runId,
                        taskId = observation.taskId,
                        epoch = observation.epoch,
                        displayId = observation.displayId,
                        leaseId = leaseId,
                        windowId = capture.windowId,
                        pkg = capture.pkg,
                        windowSource = capture.windowSource,
                        incarnation = observation.incarnation,
                        generation = observation.generation,
                        contentVersion = observation.contentVersion,
                        capturedAt = observation.capturedAt,
                        nodes = capture.nodes,
                        filtered = filtered,
                        prompt = prompt,
                        source = source.wire,
                        truncated = capture.truncated,
                        captureNote = capture.captureNote,
                        windowInventory = capture.windowInventory,
                    ),
                )
            }
        }
    }
}
