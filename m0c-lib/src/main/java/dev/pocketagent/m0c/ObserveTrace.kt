/*
 * The observe trace: raw tree → filtered table → prompt, for one observation, in one line.
 *
 * Why this exists (evidence: loop/evidence/2026-11-27-jd-m6mini, vivo on the JD home page): the prompt showed
 * `- (not actionable) other: 搜索栏` and nothing else near it, while the main-screen dump had the whole search bar.
 * Nothing in the logs could say *which* of four steps removed the rest — the window set, the visibility rule, the
 * keep rule, or the prompt renderer — because none of them recorded its input. This record makes the question
 * answerable from one file: every visited node's path, role, identity, parentage, visibility, bounds and what became
 * of it, plus the exact prompt text the model was given.
 *
 * It is a *diagnostic*: it never decides anything, and a build without it behaves identically.
 */
package dev.pocketagent.m0c

/** One node of the raw tree, as the trace prints it. */
data class TraceNode(
    val path: String,
    val depth: Int,
    val childCount: Int,
    val role: String,
    val pkg: String,
    val viewId: String?,
    val text: String?,
    val description: String?,
    val hint: String?,
    val visible: Boolean,
    val bounds: String?,
    val clickable: Boolean,
    val scrollable: Boolean,
    /** `kept:<ref>:<why>` or `dropped:<why>`; see [KeptBecause]/[DropReason]. */
    val outcome: String,
)

/** One observation, aligned three ways: what the tree had, what survived, and what the model was told. */
data class ObserveTraceRecord(
    /** Identity of this observation, from the run that read it. Null when the reader had no run. */
    val runId: String?,
    val taskId: String,
    val epoch: Long,
    val displayId: Int,
    /** The lease the display was registered with, or null on the owner's screen. */
    val leaseId: String?,
    val windowId: Int,
    val pkg: String,
    /** `windowsOnAllDisplays`, `windows`, `rootInActiveWindow` — which source the window list came from. */
    val windowSource: String,
    /** The observation backend's incarnation: a rebuilt backend is a different screen with the same id. */
    val incarnation: String,
    val generation: Long,
    val contentVersion: Long,
    val capturedAt: Long,
    val nodes: List<TraceNode>,
    /** Every element of the table the model reads, in the order the prompt prints them. */
    val filtered: List<String>,
    /** The prompt's screen section, verbatim. Null when this write happened before the model was asked. */
    val prompt: String?,
    /**
     * Which channel produced the table above: `tree`, `ocr` or `vision`.
     *
     * The middle stage of the alignment is only meaningful next to this: a table read from a picture has no refs at
     * all, and a reader comparing it with the raw tree without knowing why would conclude the filter lost everything.
     */
    val source: String = "tree",
    val truncated: Boolean,
    /** Any read-level note from the service (`capture=`), for the "the tree was not there" case. */
    val captureNote: String? = null,
    /**
     * Every window the read could see on this display, as `w<id>:<pkg>`.
     *
     * The fact that answers "was there a second window (a popup, an IME) that the table never mentioned": the
     * inventory is the read's, not this capture's, so a window that produced no root still appears.
     */
    val windowInventory: List<String> = emptyList(),
) {
    /**
     * The one line written to `observe-trace.jsonl`.
     *
     * Hand-written rather than `JSONObject`: this module has no Android dependency, its tests run on a bare JVM, and
     * the shape is small and fixed. Every string goes through [quote], so a label with a newline cannot break the
     * line-oriented file the reader greps.
     */
    fun toJsonLine(): String = buildString {
        append("{")
        append("\"runId\":").append(runId?.let(::quote) ?: "null")
        append(",\"taskId\":").append(quote(taskId))
        append(",\"epoch\":").append(epoch)
        append(",\"displayId\":").append(displayId)
        append(",\"leaseId\":").append(leaseId?.let(::quote) ?: "null")
        append(",\"windowId\":").append(windowId)
        append(",\"pkg\":").append(quote(pkg))
        append(",\"windowSource\":").append(quote(windowSource))
        append(",\"incarnation\":").append(quote(incarnation))
        append(",\"generation\":").append(generation)
        append(",\"contentVersion\":").append(contentVersion)
        append(",\"capturedAt\":").append(capturedAt)
        append(",\"source\":").append(quote(source))
        append(",\"truncated\":").append(truncated)
        append(",\"captureNote\":").append(captureNote?.let(::quote) ?: "null")
        append(",\"windowInventory\":[")
        windowInventory.forEachIndexed { index, window ->
            if (index > 0) append(",")
            append(quote(window))
        }
        append("]")
        append(",\"counts\":{\"visited\":").append(nodes.size)
        append(",\"kept\":").append(nodes.count { it.outcome.startsWith("kept:") })
        append(",\"dropped\":").append(nodes.count { it.outcome.startsWith("dropped:") })
        append(",\"filtered\":").append(filtered.size).append("}")
        append(",\"nodes\":[")
        nodes.forEachIndexed { index, node ->
            if (index > 0) append(",")
            append("{")
            append("\"path\":").append(quote(node.path))
            append(",\"depth\":").append(node.depth)
            append(",\"children\":").append(node.childCount)
            append(",\"role\":").append(quote(node.role))
            append(",\"pkg\":").append(quote(node.pkg))
            append(",\"viewId\":").append(node.viewId?.let(::quote) ?: "null")
            append(",\"text\":").append(node.text?.let(::quote) ?: "null")
            append(",\"desc\":").append(node.description?.let(::quote) ?: "null")
            append(",\"hint\":").append(node.hint?.let(::quote) ?: "null")
            append(",\"visible\":").append(node.visible)
            append(",\"bounds\":").append(node.bounds?.let(::quote) ?: "null")
            append(",\"clickable\":").append(node.clickable)
            append(",\"scrollable\":").append(node.scrollable)
            append(",\"outcome\":").append(quote(node.outcome))
            append("}")
        }
        append("],\"filtered\":[")
        filtered.forEachIndexed { index, line ->
            if (index > 0) append(",")
            append(quote(line))
        }
        append("]")
        if (prompt != null) append(",\"prompt\":").append(quote(prompt))
        append("}")
    }

    private fun quote(raw: String): String {
        val out = StringBuilder(raw.length + 2)
        out.append('"')
        for (char in raw) {
            when {
                char == '"' -> out.append("\\\"")
                char == '\\' -> out.append("\\\\")
                char == '\n' -> out.append("\\n")
                char == '\r' -> out.append("\\r")
                char == '\t' -> out.append("\\t")
                char.code < 0x20 -> out.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                else -> out.append(char)
            }
        }
        out.append('"')
        return out.toString()
    }

    companion object {
        /** Where the debug app writes the trace; `files/` is app-private and readable only via `run-as`. */
        const val FILE_NAME = "observe-trace.jsonl"

        /**
         * The size at which the file rotates, the same ceiling `model-trace.jsonl` uses.
         *
         * Five megabytes is roughly a thousand observations, several days of ordinary use. The previous file is kept
         * as `.1`; the one before it is deleted, so a runaway loop cannot fill the phone.
         */
        const val MAX_BYTES = 5L * 1024 * 1024
    }
}

/** A [RawNode] as the trace prints it: the collector's own verdict, spelled once. */
internal fun RawNode.toTraceNode(): TraceNode = TraceNode(
    path = path,
    depth = depth,
    childCount = childCount,
    role = role.name.lowercase(),
    pkg = pkg,
    viewId = viewId,
    text = text,
    description = description,
    hint = hint,
    visible = visible,
    bounds = bounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" },
    clickable = clickable,
    scrollable = scrollable,
    outcome = when (val verdict = outcome) {
        is Outcome.Kept -> "kept:${verdict.ref}:${verdict.because.wire}"
        is Outcome.Dropped -> "dropped:${verdict.reason.wire}"
    },
)
