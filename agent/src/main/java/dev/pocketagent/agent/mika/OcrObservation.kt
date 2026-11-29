package dev.pocketagent.agent.mika

import dev.pocketagent.agent.crossapp.WeChatConversation

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.m0c.display.OcrLine

/**
 * The observation a self-drawn app gets from its picture.
 *
 * On the vivo V2405A (WeChat 8.0.80, 11-28) WeChat exposes no accessibility tree at all on either display:
 * `uiautomator` returns one empty node and our own capture says `windows=com.tencent.mm elements=0`. Mika's answer,
 * and the one this builds, is the current frame: each OCR line becomes a pixel-space [Element] the model can name,
 * and the gate can turn a point tap on it into a coordinate tap.
 *
 * The element's ref is prefixed `ocr:` so the input layer and the send proof can tell "pixels" from "platform
 * nodes" without a second observation type. Bounds are display pixels, not Mika's 0–999 grid: the gate's `TapAt`
 * and gesture injection both take pixels, and mixing the two spaces is how a tap lands on a line above the target.
 */
internal object OcrObservation {

    const val CHANNEL = "ocr"
    const val REF_PREFIX = "ocr:"

    /** Chrome at the bottom of a chat page that must not be mistaken for the message box. */
    private val NOT_INPUT = setOf(
        "\u53D1\u9001", "Send", "send", "\u8868\u60C5", "\u8BED\u97F3",
        "\u6309\u4F4F \u8BF4\u8BDD", "\u6309\u4F4F\u8BF4\u8BDD", "+", "\u66F4\u591A",
    )

    /**
     * Replace a tree-empty read with the frame's lines, or return null when the frame itself has nothing.
     *
     * The caller keeps the original observation when null: a real tree (even a partial one) is always better than
     * pretending OCR saw more than it did.
     */
    suspend fun enrich(
        observation: Observation,
        media: ScreenObservationMedia,
    ): Observation? {
        if (observation.blockedApp || observation.elements.isNotEmpty()) return null
        val window = observation.windows.lastOrNull { it.type == WindowType.APPLICATION } ?: return null
        val page = media.readOcrPage(observation) ?: return null
        val usable = page.lines.filter { line ->
            line.text.isNotBlank() && line.bounds.size >= 4 &&
                line.bounds[2] > line.bounds[0] && line.bounds[3] > line.bounds[1]
        }
        if (usable.isEmpty()) return null
        return from(observation, window, usable, page.composer, inferInputFromText = false)
    }

    /** Build the OCR observation from already-pixel-space lines. Pure, so the shape is a JVM test. */
    fun from(observation: Observation, window: Window, lines: List<OcrLine>,
        composerBounds: Bounds? = null, inferInputFromText: Boolean = true,
    ): Observation {
        if (lines.isEmpty()) {
            return observation.copy(elements = emptyList(), channel = CHANNEL, ocrInput = null, treeProblem = null)
        }
        // Skip the whole status-clock row, not just its clock: network/battery OCR may share that row.
        val minLeft = lines.minOf { it.bounds[0] }
        val spanWidth = (lines.maxOf { it.bounds[2] } - minLeft).coerceAtLeast(1)
        val minTop = lines.minOf { it.bounds[1] }
        val spanHeight = (lines.maxOf { it.bounds[3] } - minTop).coerceAtLeast(1)
        val clockFloor = lines.filter { Regex("^\\d{1,2}:\\d{2}$").matches(it.text.trim()) &&
            it.bounds[0] <= minLeft + spanWidth / 5 && it.bounds[1] <= minTop + spanHeight / 10 }
            .minByOrNull { it.bounds[1] }?.bounds?.get(3) ?: minTop
        val titleIndex = lines.indices.filter { lines[it].bounds[1] >= clockFloor &&
            WeChatConversation.isTitleText(lines[it].text) }.minByOrNull { lines[it].bounds[1] }
        val inputs = if (composerBounds != null) lines.indices.filter { index ->
            val box = bounds(lines[index])
            box.top >= composerBounds.top && box.bottom <= composerBounds.bottom &&
                box.left >= composerBounds.left && box.right <= composerBounds.right &&
                lines[index].text.trim() !in NOT_INPUT
        }.toSet() else if (inferInputFromText) inputIndexes(lines) else emptySet()
        val left = lines.minOf { it.bounds[0] }
        val right = lines.maxOf { it.bounds[2] }
        val width = (right - left).coerceAtLeast(1)
        val elements = lines.mapIndexed { index, line ->
            val bounds = bounds(line)
            val center = (bounds.left + bounds.right) / 2 - left
            // A chat bubble's side is its alignment. This is the only direction evidence a self-drawn page gives;
            // a bubble that spans the middle is unknown and never counts as delivery.
            val direction = when {
                index == titleIndex || index in inputs -> null
                center >= width * 3 / 5 -> "out:$REF_PREFIX$index"
                center <= width * 2 / 5 -> "in:$REF_PREFIX$index"
                else -> null
            }
            element(
                ref = "$REF_PREFIX$index",
                role = ElementRole.TEXT,
                label = line.text.trim(),
                bounds = bounds,
                pkg = window.pkg,
                windowId = window.windowId,
                displayId = observation.displayId,
                value = null,
                chatEvidence = direction,
            )
        }
        // Every OCR line is a TEXT row, as the picture saw it. The editor is a *second* address for all bottom
        // lines — long drafts wrap — rather than a second row the model sees.
        val inputText = inputs.map { lines[it].text.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
            .takeIf { it.isNotEmpty() || composerBounds != null }
        val inputBounds = composerBounds ?: inputs.map { bounds(lines[it]) }.reduceOrNull { a, b ->
            Bounds(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
        }
        val input = inputText?.let { text ->
            Element(
                ref = "${REF_PREFIX}input:${observation.generation}",
                role = ElementRole.EDIT_TEXT,
                label = text,
                value = text,
                pkg = window.pkg,
                windowId = window.windowId,
                bounds = inputBounds ?: error("an input has bounds"),
                visible = true,
                actionable = true,
                displayId = observation.displayId,
            )
        }
        val title = elements.getOrNull(titleIndex ?: -1)
        val named = elements.map { e -> if (e.ref == title?.ref) e.copy(ref = "${REF_PREFIX}title", chatEvidence = null) else e }
        return observation.copy(
            elements = named + listOfNotNull(input?.takeIf { composerBounds != null }),
            channel = CHANNEL,
            ocrInput = input,
            treeProblem = null,
        )
    }

    /**
     * The single bottom-area line that is the message box.
     *
     * WeChat's draft is drawn, so OCR sees its words; it does not see an editor. The bottom band is the input,
     * and labels that are clearly controls (a send word, the voice button) are not it. If two candidates remain, the
     * lower one wins: the input sits below the message list.
     */
    private fun inputIndexes(lines: List<OcrLine>): Set<Int> {
        if (lines.isEmpty()) return emptySet()
        val top = lines.minOf { it.bounds[1] }
        val bottom = lines.maxOf { it.bounds[3] }
        val band = top + (bottom - top) * 0.62
        return lines.indices
            .filter { index ->
                val text = lines[index].text.trim()
                text.isNotBlank() &&
                    text !in NOT_INPUT &&
                    lines[index].bounds[1] >= band
            }
            .toSet()
    }

    private fun bounds(line: OcrLine): Bounds =
        Bounds.orNull(line.bounds[0], line.bounds[1], line.bounds[2], line.bounds[3])
            ?: error("the line was filtered for usable bounds")

    private fun element(
        ref: String,
        role: ElementRole,
        label: String?,
        bounds: Bounds,
        pkg: String,
        windowId: Int,
        displayId: Int,
        value: String?,
        chatEvidence: String? = null,
    ) = Element(
        ref = ref,
        role = role,
        label = label,
        value = value,
        pkg = pkg,
        windowId = windowId,
        bounds = bounds,
        visible = true,
        actionable = true,
        displayId = displayId,
        chatEvidence = chatEvidence,
    )
}
