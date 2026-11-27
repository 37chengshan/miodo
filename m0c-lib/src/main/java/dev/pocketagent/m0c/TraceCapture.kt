/*
 * The raw side of one window's read, kept so an observation can be aligned against what the tree actually had.
 *
 * The three-stage record (`loop/specs/TEST-FLOW.md`: raw tree → filtered table → prompt) has to be *one* identity:
 * the same window of the same read. The service is the only place the raw tree exists, and the prompt is only built
 * in the agent; this type is what travels between them, and [M0cService.takeTrace] is the hand-over.
 *
 * Deliberately not a contract type: nothing in the engine or the gate may branch on a diagnostic. A build with the
 * trace off never constructs one (the collector is asked for `record = false`), so the cost is only ever paid by a
 * debug build that is going to write the file.
 */
package dev.pocketagent.m0c

import dev.pocketagent.contracts.Element

/**
 * What one window looked like, whole and filtered.
 *
 * [elements] is exactly the list the model's table was built from, so the middle stage cannot disagree with itself:
 * the alignment is between *this* list and the prompt lines rendered from it.
 */
data class TraceCapture(
    val displayId: Int,
    val windowId: Int,
    val pkg: String,
    /** `windowsOnAllDisplays` / `windows` / `rootInActiveWindow`, as the service answered. */
    val windowSource: String,
    /** The service's own note about this capture (`ok`, `wNNN=no_root`, …). */
    val captureNote: String,
    /** Every window on the display, as `pkg/windowId`. Part of the record: "was the tree even there". */
    val windowInventory: List<String>,
    /** Every visited node, post-order, with its verdict. */
    val nodes: List<TraceNode>,
    val elements: List<Element>,
    val truncated: Boolean,
)
