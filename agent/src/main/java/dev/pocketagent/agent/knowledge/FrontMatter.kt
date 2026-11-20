/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/knowledge/FrontMatter.kt
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: package moved to dev.pocketagent.agent.knowledge; Chinese comments rewritten in
 * English. The parser itself is unchanged — it is small, correct, and the file format is Mika's.
 */
package dev.pocketagent.agent.knowledge

/**
 * Parses the `---` header of an `APP.md`: `key: value`, `key: [a, b]`, and quoted strings.
 *
 * Values come back as `String` or `List<String>`. A document without a header is not an error: the whole text is
 * the body and the map is empty, which is exactly what a hand-written file with no metadata looks like.
 */
object FrontMatter {

    fun parse(md: String): Pair<Map<String, Any>, String> {
        val text = md.removePrefix("\uFEFF").replace("\r\n", "\n")
        if (!text.startsWith("---\n")) return emptyMap<String, Any>() to text
        val lines = text.split("\n")
        val end = (1 until lines.size).firstOrNull { lines[it].trimEnd() == "---" }
            ?: return emptyMap<String, Any>() to text
        val map = LinkedHashMap<String, Any>()
        for (line in lines.subList(1, end)) {
            if (line.isBlank() || line.trimStart().startsWith("#")) continue
            val i = line.indexOf(':')
            if (i <= 0) continue
            val key = line.substring(0, i).trim()
            val raw = line.substring(i + 1).trim()
            map[key] = if (raw.startsWith("[") && raw.endsWith("]")) {
                splitList(raw.substring(1, raw.length - 1)).map(::unquote).filter { it.isNotEmpty() }
            } else {
                unquote(raw)
            }
        }
        return map to lines.drop(end + 1).joinToString("\n").trim()
    }

    /** Commas inside quotes do not separate: `["a, b", c]` is two items. */
    private fun splitList(s: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (c in s) {
            when {
                quote != null -> {
                    cur.append(c)
                    if (c == quote) quote = null
                }
                c == '"' || c == '\'' -> {
                    quote = c
                    cur.append(c)
                }
                c == ',' -> {
                    out += cur.toString()
                    cur.clear()
                }
                else -> cur.append(c)
            }
        }
        out += cur.toString()
        return out
    }

    private fun unquote(s: String): String {
        val t = s.trim()
        return if (t.length >= 2 && (t[0] == '"' || t[0] == '\'') && t.last() == t[0]) {
            t.substring(1, t.length - 1)
        } else {
            t
        }
    }
}
