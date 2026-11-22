package dev.pocketagent.agent

import dev.pocketagent.sysintent.Refusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * M11: every refusal the device can answer with has a sentence in both shipped languages.
 *
 * The codes are how the layers that have no Android resources talk ([Refusal]); this is where they become copy. A
 * refusal with no words is the failure this round exists to remove: the alarm silently not set, the calendar event
 * not posted, and a card that says nothing about either.
 *
 * Read as files rather than through a `Context`, like [NoHardCodedCopyTest], so the check runs without Android and
 * names the missing translation itself.
 */
class SystemIntentTextsTest {

    private val zh = File("src/main/res/values/strings.xml").readText()
    private val en = File("src/main/res/values-en/strings.xml").readText()

    @Test
    fun everyRefusalHasChineseAndEnglish() {
        Refusal.entries.forEach { code ->
            val name = IntentCopy.key(code).resourceName()
            val zhText = body(zh, name)
            val enText = body(en, name)
            assertTrue("${code.wire} has no values/$name", zhText.isNotBlank())
            assertTrue("${code.wire} has no values-en/$name", enText.isNotBlank())

            // The owner reads what happened, never the machinery: no shell command, no intent action, no code.
            for (text in listOf(zhText, enText)) {
                listOf("appops", "android.", "ACTION_", code.wire).forEach { mechanic ->
                    assertTrue("mechanic \"$mechanic\" in the copy for ${code.wire}: $text", !text.contains(mechanic))
                }
            }
        }

        // One sentence per code: two codes sharing one would blur exactly the distinction the codes keep.
        assertEquals(Refusal.entries.size, Refusal.entries.map { IntentCopy.key(it) }.toSet().size)
        // And the names the device writes down are distinct, so a report can quote one and mean one.
        assertEquals(Refusal.entries.size, Refusal.entries.map { it.wire }.toSet().size)
        assertTrue(Refusal.entries.all { it.wire.isNotBlank() })
    }

    @Test
    fun aRefusalNameCanBeReadBackFromTheDevicesAnswer() {
        // The card is handed `ActionResult.reason`, which is the wire name; this is the round trip that makes it a
        // sentence again, and the null case is a failure from somewhere else (a denied approval, a lost binding).
        Refusal.entries.forEach { code -> assertEquals(code, IntentCopy.refusalOf(code.wire)) }
        assertNull(IntentCopy.refusalOf("not_a_refusal"))
        assertNull(IntentCopy.refusalOf(null))
    }

    /** The body of `<string name="…">…</string>`, or a failure that names the missing resource. */
    private fun body(xml: String, name: String): String =
        Regex("""<string name="${Regex.escape(name)}"[^>]*>([^<]*)</string>""").find(xml)
            ?.groupValues?.get(1)
            ?: throw AssertionError("missing <string name=\"$name\">")

    /** M11 wiring: a handback carrying a refusal's wire name is told with that refusal's own sentence. */
    @Test
    fun aHandbackCarryingAnIntentRefusalUsesItsOwnSentence() {
        Refusal.entries.forEach { code -> assertEquals(IntentCopy.key(code), LoopOutcome.intentRefusalKey(code.wire)) }
        assertNull(LoopOutcome.intentRefusalKey("not_dispatched"))
        assertNull(LoopOutcome.intentRefusalKey(null))
    }
}
