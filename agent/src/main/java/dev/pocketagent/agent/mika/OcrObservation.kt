package dev.pocketagent.agent.mika

import dev.pocketagent.agent.crossapp.WeChatConversation
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.m0c.display.OcrLine
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.math.abs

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

    private val CENTERED_SYSTEM_HINT = Regex(
        "^(?:\\d{1,2}:\\d{2}|" +
            "(?:\u4e0a\u5348|\u4e0b\u5348|\u51cc\u6668|\u65e9\u4e0a|\u4e2d\u5348|\u508d\u665a|\u665a\u4e0a|\u591c\u95f4)\\s*\\d{1,2}:\\d{2}|" +
            "(?:\\d{4}\u5e74)?\\d{1,2}\u6708\\d{1,2}\u65e5(?:\\s*(?:\u4e0a\u5348|\u4e0b\u5348|\u51cc\u6668|\u65e9\u4e0a|\u4e2d\u5348|\u508d\u665a|\u665a\u4e0a|\u591c\u95f4)?\\s*\\d{1,2}:\\d{2})?|" +
            "(?:\u4eca\u5929|\u6628\u5929|\u524d\u5929|\u661f\u671f[\u4e00\u4e8c\u4e09\u56db\u4e94\u516d\u65e5\u5929]|\u5468[\u4e00\u4e8c\u4e09\u56db\u4e94\u516d\u65e5\u5929]|Yesterday)(?:\\s*(?:\u4e0a\u5348|\u4e0b\u5348|\u51cc\u6668|\u65e9\u4e0a|\u4e2d\u5348|\u508d\u665a|\u665a\u4e0a|\u591c\u95f4)?\\s*\\d{1,2}:\\d{2})?|" +
            "(?:\u521a\u521a|\u4ee5\u4e0a\u662f\u5386\u53f2\u6d88\u606f|\u4ee5\u4e0b\u4e3a\u65b0\u6d88\u606f).*)$"
    )

    /**
     * Replace a tree-empty or weak-tree read with the frame's lines, or return null when the frame itself has nothing.
     *
     * Note: OCR never produces [dev.pocketagent.agent.crossapp.WeChatIdentityProof]; strong identity comes solely
     * from [dev.pocketagent.agent.crossapp.WeChatIdentityProducer].
     */
    suspend fun enrich(
        observation: Observation,
        media: ScreenObservationMedia,
    ): Observation? {
        if (!ObservationFacts.isWeakTreeForOcr(observation)) return null
        val window = ObservationFacts.foregroundWindow(observation)
            ?: observation.windows.lastOrNull {
                !it.ownedByUs &&
                    it.pkg.isNotBlank() &&
                    it.type != WindowType.INPUT_METHOD &&
                    it.type != WindowType.ACCESSIBILITY_OVERLAY
            }
            ?: return null
        val page = media.readOcrPage(observation) ?: return null
        val usable = page.lines.filter { line ->
            line.text.isNotBlank() && line.bounds.size >= 4 &&
                line.bounds[2] > line.bounds[0] && line.bounds[3] > line.bounds[1]
        }
        if (usable.isEmpty()) return null
        val enriched = from(observation, window, usable, page.composer, inferInputFromText = false)
        if (window.pkg == WeChatConversation.PACKAGE) {
            media.bindWeChatFrame(
                enriched,
                frameDigest(usable, window, observation.generation, observation.contentVersion),
            )
        }
        return enriched
    }

    internal fun frameDigest(
        lines: List<OcrLine>,
        window: Window,
        generation: Long,
        contentVersion: Long,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("${window.pkg}|${window.windowId}|${window.displayId}|$generation|$contentVersion\n".toByteArray(StandardCharsets.UTF_8))
        for (line in lines) {
            val b = if (line.bounds.size >= 4) "${line.bounds[0]},${line.bounds[1]},${line.bounds[2]},${line.bounds[3]}" else ""
            digest.update("${line.text.trim()}@$b\n".toByteArray(StandardCharsets.UTF_8))
        }
        return digest.digest().take(12).joinToString("") { "%02x".format(it) }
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
        val maxBottom = maxOf(lines.maxOf { it.bounds[3] }, composerBounds?.bottom ?: 0)
        val spanHeight = (lines.maxOf { it.bounds[3] } - minTop).coerceAtLeast(1)
        val clockFloor = lines.filter { Regex("^\\d{1,2}:\\d{2}$").matches(it.text.trim()) &&
            it.bounds[0] <= minLeft + spanWidth / 5 && it.bounds[1] <= minTop + spanHeight / 10 }
            .minByOrNull { it.bounds[1] }?.bounds?.get(3) ?: minTop
        // Restrict title candidate search to the top navigation bar so in-chat text cannot spoof `ocr:title`.
        val titleMaxTop = minOf(minTop + (spanHeight * 0.14).toInt(), (maxBottom * 0.20).toInt())
        val titleIndex = lines.indices.filter {
            lines[it].bounds[1] in clockFloor..titleMaxTop &&
                WeChatConversation.isTitleText(lines[it].text)
        }.minByOrNull { lines[it].bounds[1] }
        val inputs = if (composerBounds != null) lines.indices.filter { index ->
            val box = bounds(lines[index])
            box.top >= composerBounds.top && box.bottom <= composerBounds.bottom &&
                box.left >= composerBounds.left && box.right <= composerBounds.right &&
                lines[index].text.trim() !in NOT_INPUT
        }.toSet() else if (inferInputFromText) inputIndexes(lines) else emptySet()
        val minContentLeft = lines.minOf { it.bounds[0] }
        val right = lines.maxOf { it.bounds[2] }
        val titleCenter = titleIndex?.let { (lines[it].bounds[0] + lines[it].bounds[2]) / 2 }
        val left = if (titleCenter != null && titleCenter > minContentLeft && right > titleCenter) {
            val mirroredLeft = 2 * titleCenter - right
            when {
                mirroredLeft >= 0 -> minOf(minContentLeft, mirroredLeft)
                minContentLeft in 1..400 && mirroredLeft >= -120 -> 0
                else -> minContentLeft
            }
        } else {
            minContentLeft
        }
        val width = (right - left).coerceAtLeast(1)
        val elements = buildClusteredElements(
            lines = lines,
            titleIndex = titleIndex,
            inputs = inputs,
            clockFloor = clockFloor,
            left = left,
            width = width,
            pkg = window.pkg,
            windowId = window.windowId,
            displayId = observation.displayId,
        )
        // Every OCR line is a TEXT row, as the picture saw it (with multi-line right-aligned outgoing bubbles
        // clustered into a single element). The editor is a *second* address for all bottom lines.
        val orderedInputLines = inputs
            .sortedWith(compareBy({ lines[it].bounds[1] }, { lines[it].bounds[0] }, { it }))
            .map { lines[it].text.trim() }
            .filter { it.isNotEmpty() }
        val inputText = joinClusterLines(orderedInputLines)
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
        val titleRef = titleIndex?.let { "${REF_PREFIX}$it" }
        val named = elements.map { e ->
            if (titleRef != null && e.ref == titleRef) e.copy(ref = "${REF_PREFIX}title", chatEvidence = null) else e
        }
        return observation.copy(
            elements = named + listOfNotNull(input?.takeIf { composerBounds != null }),
            channel = CHANNEL,
            ocrInput = input,
            treeProblem = null,
        )
    }

    private data class IndexedLine(
        val index: Int,
        val text: String,
        val bounds: Bounds,
        val excluded: Boolean,
        val isCenteredSystem: Boolean,
        val isOutgoingCandidate: Boolean,
        val isInboundCandidate: Boolean,
    )

    private fun buildClusteredElements(
        lines: List<OcrLine>,
        titleIndex: Int?,
        inputs: Set<Int>,
        clockFloor: Int,
        left: Int,
        width: Int,
        pkg: String,
        windowId: Int,
        displayId: Int,
    ): List<Element> {
        val rightThreshold = (width * 78) / 100
        val indexed = lines.mapIndexed { index, line ->
            val b = bounds(line)
            val text = line.text.trim()
            val lineWidth = b.right - b.left
            val relLeft = b.left - left
            val relRight = b.right - left
            val rightMargin = width - relRight
            val center = (b.left + b.right) / 2 - left
            val excluded = index == titleIndex || index in inputs || b.bottom <= clockFloor
            val nearCenter = abs(center - width / 2) <= (width * 0.18).toInt()
            val isCenteredSystem = !excluded &&
                nearCenter &&
                relRight < rightThreshold &&
                lineWidth < (width * 60) / 100 &&
                CENTERED_SYSTEM_HINT.matches(text)
            val isControl = text in NOT_INPUT
            val isOutgoing = !excluded && !isCenteredSystem && !isControl &&
                rightMargin < relLeft &&
                (relRight >= rightThreshold || center >= width * 3 / 5)
            val isInbound = !excluded && !isCenteredSystem && !isOutgoing && !isControl &&
                center <= width * 2 / 5
            IndexedLine(
                index = index,
                text = text,
                bounds = b,
                excluded = excluded,
                isCenteredSystem = isCenteredSystem,
                isOutgoingCandidate = isOutgoing,
                isInboundCandidate = isInbound,
            )
        }

        // Cluster vertically contiguous right-aligned lines into single outgoing bubbles while preserving
        // barriers (title, inputs, inbound bubbles, centered system timestamps) and separate short bubbles.
        val sortedForCluster = indexed.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }, { it.index }))
        val clusterByFirstIndex = mutableMapOf<Int, List<IndexedLine>>()
        val absorbedIndices = mutableSetOf<Int>()

        var activeCluster: MutableList<IndexedLine>? = null
        fun flushCluster() {
            val cluster = activeCluster ?: return
            if (cluster.size >= 2) {
                val first = cluster.first()
                clusterByFirstIndex[first.index] = cluster.toList()
                cluster.drop(1).forEach { absorbedIndices += it.index }
            }
            activeCluster = null
        }

        for (curr in sortedForCluster) {
            if (curr.excluded || curr.isCenteredSystem || curr.text in NOT_INPUT) {
                flushCluster()
                continue
            }
            val current = activeCluster
            if (current == null) {
                if (curr.isOutgoingCandidate) {
                    activeCluster = mutableListOf(curr)
                }
                continue
            }
            val prev = current.last()
            if (canMergeOutgoingLine(prev, curr, left, width)) {
                current += curr
            } else {
                flushCluster()
                if (curr.isOutgoingCandidate) {
                    activeCluster = mutableListOf(curr)
                }
            }
        }
        flushCluster()

        val result = ArrayList<Element>(indexed.size)
        for (item in indexed) {
            if (item.index in absorbedIndices) continue
            val cluster = clusterByFirstIndex[item.index]
            if (cluster != null) {
                val mergedBounds = cluster.map { it.bounds }.reduce { a, b ->
                    Bounds(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
                }
                val ref = "$REF_PREFIX${item.index}"
                result += element(
                    ref = ref,
                    role = ElementRole.TEXT,
                    label = joinClusterLines(cluster.map { it.text }),
                    bounds = mergedBounds,
                    pkg = pkg,
                    windowId = windowId,
                    displayId = displayId,
                    value = null,
                    chatEvidence = "out:$ref",
                )
            } else {
                val ref = "$REF_PREFIX${item.index}"
                val direction = when {
                    item.isOutgoingCandidate -> "out:$ref"
                    item.isInboundCandidate -> "in:$ref"
                    else -> null
                }
                result += element(
                    ref = ref,
                    role = ElementRole.TEXT,
                    label = item.text,
                    bounds = item.bounds,
                    pkg = pkg,
                    windowId = windowId,
                    displayId = displayId,
                    value = null,
                    chatEvidence = direction,
                )
            }
        }
        return result
    }

    private fun canMergeOutgoingLine(
        prev: IndexedLine,
        curr: IndexedLine,
        left: Int,
        width: Int,
    ): Boolean {
        val prevH = (prev.bounds.bottom - prev.bounds.top).coerceAtLeast(1)
        val currH = (curr.bounds.bottom - curr.bounds.top).coerceAtLeast(1)
        val lineH = maxOf(prevH, currH)
        val gap = curr.bounds.top - prev.bounds.bottom
        if (gap < -lineH / 2 || gap > (lineH * 0.65).toInt()) return false

        val rightThreshold = left + (width * 78) / 100
        val minWrappedWidth = (width * 32) / 100

        if (prev.bounds.right < rightThreshold) return false

        val prevWidth = prev.bounds.right - prev.bounds.left
        if (abs(curr.bounds.left - prev.bounds.left) > (lineH * 1.5).toInt()) return false
        if (curr.bounds.right > prev.bounds.right + lineH) return false

        // Only continue a bubble when prev is wide enough to have wrapped onto the next line.
        return prevWidth >= minWrappedWidth
    }

    private fun joinClusterLines(lines: List<String>): String {
        if (lines.isEmpty()) return ""
        val sb = StringBuilder(lines.first().trim())
        for (i in 1 until lines.size) {
            val next = lines[i].trim()
            if (next.isEmpty()) continue
            if (sb.isEmpty()) {
                sb.append(next)
                continue
            }
            val prevChar = sb[sb.length - 1]
            val nextChar = next[0]
            if (isCjkOrCjkPunct(prevChar) && isCjkOrCjkPunct(nextChar)) {
                sb.append(next)
            } else {
                sb.append(' ').append(next)
            }
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun isCjkOrCjkPunct(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x4E00..0x9FFF) ||
            (code in 0x3400..0x4DBF) ||
            (code in 0x3000..0x303F) ||
            (code in 0xFF00..0xFFEF) ||
            (code in 0x2010..0x2015) ||
            (code in 0x2018..0x201F) ||
            code == 0x2022 ||
            code == 0x2026 ||
            code == 0x00B7 ||
            (code in 0xFE30..0xFE4F)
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
