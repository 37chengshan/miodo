package dev.pocketagent.agent

import dev.pocketagent.m0c.care.MuteOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * M03: the mute outcomes the owner can be told about, and the two that must stay silent.
 *
 * The failure sentence is one sentence for four reasons on purpose (see [MuteCopy]): the owner cannot do anything
 * different about a missing channel, a platform refusal or a read-back that disagrees, and four sentences would
 * read as four different problems. What this test holds is the other half — that **every** failure really has
 * that sentence, in both shipped languages, with the app name in it — because an outcome that quietly maps to
 * nothing is exactly the failure this round is about: a card that says nothing while the app may be playing.
 *
 * Read as files rather than through a `Context`, like [NoHardCodedCopyTest], so the check runs without Android
 * and names the missing translation itself.
 */
class MuteTextsTest {

    private val zh = File("src/main/res/values/strings.xml").readText()
    private val en = File("src/main/res/values-en/strings.xml").readText()

    @Test
    fun everyFailureOutcomeHasChineseAndEnglish() {
        val silent = listOf(MuteOutcome.Muted, MuteOutcome.SkippedOwnerUsing)
        val failures = MuteOutcome.entries.filter { it !in silent }
        assertEquals(
            "the silent outcomes are exactly the two the spec names",
            MuteOutcome.entries.size - silent.size,
            failures.size,
        )

        for (outcome in failures) {
            val key = MuteCopy.key(outcome)
            assertNotNull("$outcome must be told to the owner: a failure that says nothing is the bug", key)

            val name = key!!.resourceName()
            val zhText = body(zh, name)
            val enText = body(en, name)
            assertTrue("$outcome has no values/$name", zhText.isNotEmpty())
            assertTrue("$outcome has no values-en/$name", enText.isNotEmpty())

            // The app name is what makes the sentence usable: "couldn't mute" with no app is a shrug.
            assertTrue("values/$name must place the app name: $zhText", zhText.contains("%1\$s"))
            assertTrue("values-en/$name must place the app name: $enText", enText.contains("%1\$s"))
        }

        for (outcome in silent) {
            assertNull("$outcome needs no sentence", MuteCopy.key(outcome))
        }
    }

    /**
     * The wording itself, so a "fix" that swaps the sentence for a mechanic fails here: the owner is told what
     * happened to *their* app, never `PLAY_AUDIO`, `deny` or an exit code.
     */
    @Test
    fun theFailureSentenceSaysWhatMayHappenAndNeverHowItIsDone() {
        val name = TextKey.MuteFailed.resourceName()
        val zhText = body(zh, name)
        val enText = body(en, name).replace("\\'", "'")

        assertTrue("the Chinese line is the spec's: $zhText", zhText.contains("暂时没法把「%1\$s」静音"))
        assertTrue("and says it may make sound: $zhText", zhText.contains("可能会出声"))
        assertTrue("the English line is the spec's: $enText", enText.contains("Couldn't mute %1\$s"))
        assertTrue("and says it may make sound: $enText", enText.contains("may make sound"))

        for (text in listOf(zhText, enText)) {
            assertTrue("no mechanic in the copy: $text", !text.contains("PLAY_AUDIO") && !text.contains("appops"))
        }
    }

    /** The body of `<string name="…">…</string>`, or a failure that names the missing resource. */
    private fun body(xml: String, name: String): String =
        Regex("""<string name="${Regex.escape(name)}"[^>]*>([^<]*)</string>""").find(xml)
            ?.groupValues?.get(1)
            ?: throw AssertionError("missing <string name=\"$name\">")
}
