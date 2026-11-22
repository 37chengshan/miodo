package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/**
 * A launch refused before anything opened is one sentence in the owner's words. It used to read
 * "I did not open WeChat: not_installed it is not installed on this phone" — the enum's name in the middle.
 */
class LaunchRefusedLineTest {

    @Test
    fun theLineIsOneSentenceWithTheReasonInWords() {
        LaunchTarget.Refusal.entries.forEach { reason ->
            val line = FixedTexts.text(TextKey.LoopLaunchRefused, "WeChat", FixedTexts.text(LoopOutcome.refusalKey(reason)))
            assertFalse("no enum name in \"$line\"", line.contains(reason.name, ignoreCase = true))
            assertEquals('.', line.last())
        }
        assertEquals(
            "I did not open WeChat: it is not installed on this phone.",
            FixedTexts.text(TextKey.LoopLaunchRefused, "WeChat", FixedTexts.text(TextKey.RefusalNotInstalled)),
        )
    }

    @Test
    fun theSessionPassesTheSentenceNotTheEnum() {
        val source = File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val at = source.indexOf("is InstalledApps.Result.Refused ->")
        val block = source.substring(at, source.indexOf("return@onSuccess", at))
        assertFalse(block.contains("reason.name"))
        assertEquals(true, block.contains("texts.text(LoopOutcome.refusalKey(resolved.reason))"))
    }
}
