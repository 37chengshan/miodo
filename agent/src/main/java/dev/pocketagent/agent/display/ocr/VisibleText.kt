/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Source:  core/src/main/kotlin/com/wangzan101/mika/core/uistate/VisibleText.kt
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.display.ocr
 *  - bounds are pixels (see [OcrScreen]); the geometric rules are unchanged
 *  - the JSON emitter is gone: our model prompt carries the lines as text, not as a tool result object
 */
package dev.pocketagent.agent.display.ocr

/**
 * Text OCR found on the screen, and the rules for trusting it.
 *
 * OCR only adds *visible words the tree does not have*. It never turns a word in a picture into a claim that
 * something is clickable: a line is offered as a point to tap, and the tap is a coordinate tap.
 */
object VisibleText {
    /** Drop a line below this confidence when the recogniser reports one; no confidence means keep. */
    private const val MIN_CONFIDENCE = 0.4f

    /** On a mostly-Chinese screen, a short alphanumeric fragment that is not Chinese is likely a mis-read icon. */
    private const val FRAGMENT = 4

    /**
     * Drop lines that are recogniser noise.
     *
     * The rules, in Mika's order: low confidence; no letters or digits at all; more symbols than words; and on a
     * mostly-Chinese screen, a short non-Chinese fragment (a single letter, or at most [FRAGMENT] characters
     * mixing digits and symbols) — those are avatars and icons read as text. Pure numbers (a clock, a count) and
     * whole short words stay.
     */
    fun legible(lines: List<VisibleTextLine>): List<VisibleTextLine> {
        val letters = lines.flatMap { line -> line.text.filter(Char::isLetter).toList() }
        val cjkScreen = letters.isNotEmpty() && letters.count(::cjk) * 2 >= letters.size
        return lines.filterNot { noise(it, cjkScreen) }
    }

    private fun noise(line: VisibleTextLine, cjkScreen: Boolean): Boolean {
        if (line.confidence != null && line.confidence < MIN_CONFIDENCE) return true
        val text = line.text.filterNot(Char::isWhitespace)
        val word = text.filter(Char::isLetterOrDigit)
        if (word.isEmpty() || text.length - word.length > word.length) return true
        if (!cjkScreen || word.any(::cjk) || word.all(Char::isDigit)) return false
        return word.length == 1 || word.length <= FRAGMENT && (word.any(Char::isDigit) || text.length > word.length)
    }

    private fun cjk(c: Char) = when (Character.UnicodeScript.of(c.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL,
        -> true
        else -> false
    }

    /**
     * The recognised lines that the tree does not already account for.
     *
     * A line is dropped when it sits on a secret field (never repeat a password into a prompt), when it matches
     * the name of a node it overlaps (the tree already has it), or when it duplicates an earlier line.
     */
    fun missing(screen: OcrScreen, recognized: List<VisibleTextLine>): List<VisibleTextLine> {
        val secret = screen.nodes.filter { it.secret }.map { it.bounds }
        val known = screen.nodes.filter { !it.secret && it.name.isNotBlank() }
        val unique = mutableListOf<VisibleTextLine>()
        val sorted = recognized.sortedWith(compareBy({ it.bounds.getOrElse(1) { 0 } }, { it.bounds.getOrElse(0) { 0 } }))
        for (line in sorted) {
            val value = key(line.text)
            if (value.isEmpty() || line.bounds.size != 4) continue
            if (line.bounds[2] <= line.bounds[0] || line.bounds[3] <= line.bounds[1]) continue
            if (secret.any { overlap(line.bounds, it) >= 0.3 }) continue
            if (known.any { overlap(line.bounds, it.bounds) >= 0.5 && same(value, key(it.name)) }) continue
            val duplicate = unique.indexOfFirst { overlap(line.bounds, it.bounds) >= 0.65 && same(value, key(it.text)) }
            if (duplicate >= 0) {
                if (value.length > key(unique[duplicate].text).length) unique[duplicate] = line
            } else {
                unique += line
            }
        }
        return unique
    }

    private fun key(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

    private fun same(a: String, b: String) = a == b || a.length >= 3 && b.contains(a) || b.length >= 3 && a.contains(b)

    /** Intersection as a fraction of the OCR line's own area: a big container cannot hide a line by area. */
    private fun overlap(a: List<Int>, b: List<Int>): Double {
        if (b.size != 4 || a.size != 4) return 0.0
        val width = (minOf(a[2], b[2]) - maxOf(a[0], b[0])).coerceAtLeast(0)
        val height = (minOf(a[3], b[3]) - maxOf(a[1], b[1])).coerceAtLeast(0)
        val area = (a[2] - a[0]).toLong() * (a[3] - a[1])
        return if (area > 0) width.toLong() * height / area.toDouble() else 0.0
    }
}
