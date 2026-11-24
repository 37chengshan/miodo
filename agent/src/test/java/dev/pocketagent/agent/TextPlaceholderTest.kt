package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * b18: every `TextKey` declares the same argument slots in both languages, and every call site fills them.
 *
 * The bug this exists for was a sentence wrapped around itself: `problemText(null)` returned the **whole**
 * `agent_schedule_not_saved` sentence, its caller used that as the template's `%1$s`, and the owner read
 * "I did not save that plan: I did not save that plan: ." (or a literal `%1$s` when the resource was missing).
 *
 * Resources are read with a real XML parser — not a regex over the file — so attributes, CDATA and entity escapes are
 * handled the way the platform handles them. Call sites are bracket-matched for the same reason: a nested
 * `texts.text(...)` argument must count as one argument, not two.
 */
class TextPlaceholderTest {

    private fun resources(language: String): Map<String, String> {
        val file = File("src/main/res/$language/strings.xml")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
            .newDocumentBuilder().parse(file)
        val out = mutableMapOf<String, String>()
        val nodes = doc.getElementsByTagName("string")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i)
            val name = el.attributes?.getNamedItem("name")?.nodeValue ?: continue
            out[name] = el.textContent
        }
        return out
    }

    /** How many argument slots a format string declares: the highest positional index, else the unnumbered count. */
    private fun slots(format: String): Int {
        val positional = Regex("""%(\d+)\$""").findAll(format).map { it.groupValues[1].toInt() }.toList()
        if (positional.isNotEmpty()) return positional.max()
        return Regex("""%(?!\d+\$)[-#+ 0,(]*\d*(?:\.\d+)?[sdfxXeEgGcbo]""").findAll(format).count()
    }

    private fun resourceName(key: TextKey): String =
        "agent_" + key.name.replace(Regex("(?<!^)(?=[A-Z])"), "_").lowercase()

    @Test
    fun bothLanguagesDeclareTheSameSlots() {
        val zh = resources("values")
        val en = resources("values-en")
        val disagreements = zh.keys.union(en.keys).mapNotNull { name ->
            val a = slots(zh[name].orEmpty())
            val b = slots(en[name].orEmpty())
            if (a == b) null else "$name zh=$a en=$b"
        }
        assertEquals("a slot in one language and not the other", emptyList<String>(), disagreements)
    }

    @Test
    fun everyKeyHasAStringInBothLanguages() {
        // The control: a key with no resource would otherwise pass the slot comparison (0 == 0).
        val zh = resources("values")
        val en = resources("values-en")
        val missing = TextKey.entries.filter { key ->
            val name = resourceName(key)
            name !in zh || name !in en
        }
        assertEquals("keys with no string", emptyList<TextKey>(), missing)
    }

    @Test
    fun everyCallSiteFillsExactlyItsKeysSlots() {
        // `text(key, vararg args)` accepts any count, so the compiler cannot see this and a wrong count renders a
        // literal `%1$s` or silently drops an argument.
        val zh = resources("values")
        val mismatches = mutableListOf<String>()
        File("src/main/java").walkTopDown().filter { it.name.endsWith(".kt") }.forEach { file ->
            val text = file.readText()
            Regex("""texts\.text\(""").findAll(text).forEach { hit ->
                val start = hit.range.last + 1
                var depth = 1
                var i = start
                while (i < text.length && depth > 0) {
                    when (text[i]) {
                        '(' -> depth++
                        ')' -> depth--
                    }
                    i++
                }
                val inner = text.substring(start, i - 1)
                val parts = splitTopLevel(inner)
                val keyName = parts.firstOrNull()?.trim()?.removePrefix("TextKey.")
                val key = TextKey.entries.firstOrNull { it.name == keyName } ?: return@forEach
                // The key itself is the first part; a trailing comma in a `when` or a multi-line list must not be
                // counted as an argument.
                val args = parts.drop(1).filter { it.isNotBlank() }
                val passed = args.size
                val expected = slots(zh[resourceName(key)].orEmpty())
                if (passed != expected) {
                    mismatches += "${file.path}:${text.substring(0, hit.range.first).count { it == '\n' } + 1} " +
                        "$key expects=$expected passed=$passed"
                }
            }
        }
        assertEquals("call sites that do not fill their sentence", emptyList<String>(), mismatches)
    }

    @Test
    fun aScheduledFailureWithNoReasonIsAFragmentNotTheWholeSentence() {
        // The measured bug, pinned by value: the fragment must not itself be the template the caller wraps.
        val fragment = FixedTexts.text(TextKey.ScheduleUnknownReason)
        val wrapped = FixedTexts.text(TextKey.ScheduleNotSaved, fragment)
        assertTrue("the wrapper names the reason: $wrapped", wrapped.contains(fragment))
        assertEquals(
            "and it is wrapped exactly once",
            1,
            Regex(Regex.escape(fragment)).findAll(wrapped).count(),
        )
        assertTrue("no bare placeholder survives: $wrapped", "%1\$s" !in wrapped)
    }

    private fun splitTopLevel(s: String): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        val current = StringBuilder()
        for (ch in s) {
            when (ch) {
                '(', '[', '{' -> { depth++; current.append(ch) }
                ')', ']', '}' -> { depth--; current.append(ch) }
                ',' -> if (depth == 0) { parts += current.toString(); current.clear() } else current.append(ch)
                else -> current.append(ch)
            }
        }
        if (current.isNotBlank() || parts.isNotEmpty()) parts += current.toString()
        return parts
    }
}
