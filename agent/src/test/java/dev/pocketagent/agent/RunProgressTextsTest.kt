package dev.pocketagent.agent

import dev.pocketagent.agent.display.WaitReason
import dev.pocketagent.agent.display.resourceName
import dev.pocketagent.agent.display.textKey
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M02: every wait reason has one human sentence in both languages.
 *
 * The card must never show a log word. The loop's vocabulary is `WaitReason`, and this walks the whole enum:
 * a reason added without copy fails here rather than becoming an empty line on a phone. It also pins the two
 * things the sentences share: the four that name the app use `%1$s`, and none of them leaks an internal term
 * the owner never asked to see.
 *
 * Resource files are read directly because the agent module's unit tests have no Android runtime; the
 * appui locale gate exercises the same strings through `ResourcesTexts` under Robolectric.
 */
class RunProgressTextsTest {

    private fun strings(dir: String): String = java.io.File("src/main/res/$dir/strings.xml").readText()

    private fun sentence(xml: String, name: String): String? =
        Regex("""<string name="$name">(.+?)</string>""").find(xml)?.groupValues?.get(1)

    @Test
    fun everyReasonHasChineseAndEnglish() {
        val zh = strings("values")
        val en = strings("values-en")

        // The four reasons whose sentence has to name the app the owner is waiting on.
        val namesTheApp = setOf(
            WaitReason.NoWindow,
            WaitReason.ElementsMissing,
            WaitReason.ScreenshotUnavailable,
            WaitReason.ProtectedWindow,
        )

        WaitReason.entries.forEach { reason ->
            val name = reason.resourceName
            val chinese = sentence(zh, name)
            val english = sentence(en, name)
            assertNotNull("$reason has no Chinese sentence in values/strings.xml", chinese)
            assertNotNull("$reason has no English sentence in values-en/strings.xml", english)
            assertTrue("$reason's Chinese sentence is empty", chinese!!.isNotBlank())
            assertTrue("$reason's English sentence is empty", english!!.isNotBlank())
            assertFalse(
                "$reason's Chinese and English sentences are the same (untranslated)",
                chinese == english,
            )
            assertTrue(
                "$reason has no fixed English fallback (FixedTexts)",
                FixedTexts.text(reason.textKey, "X").isNotBlank(),
            )
            if (reason in namesTheApp) {
                assertTrue("$reason must leave room for the app name in Chinese: $chinese", chinese.contains("%1\$s"))
                assertTrue("$reason must leave room for the app name in English: $english", english.contains("%1\$s"))
            }
            listOf(chinese, english).forEach { line ->
                listOf("NO_VIEW", "NOTHING_ACTIONABLE", "elements=", "frame_refused").forEach { word ->
                    assertFalse("$reason leaks the internal term '$word': $line", line.contains(word))
                }
            }
            // The enum is the wiring's own name; the owner must not read it either.
            assertFalse("$reason shows its enum name", chinese.contains(reason.name) || english.contains(reason.name))
        }
    }
}
