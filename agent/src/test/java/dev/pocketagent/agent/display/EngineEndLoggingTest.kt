package dev.pocketagent.agent.display

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F12 (VIVO-FINDINGS-1123PM): an engine-caused ending must leave a line naming the action, the reason and the rule.
 *
 * On the device a task ended 4.5 s after its first step with "the phone would not do this step", and the release
 * build's journal was unreadable — so there was nothing to read afterwards. The line is identity only (action id and
 * tool, `ActionResult.reason`, the rule, turn, display); never screen text or typed input.
 */
class EngineEndLoggingTest {

    private val loop = java.io.File("src/main/java/dev/pocketagent/agent/display/DisplayAgentLoop.kt").readText()

    /** The function body, by brace matching — a fixed window is how a previous audit missed a site. */
    private fun runBody(): String {
        val start = loop.indexOf("private suspend fun runBody(")
        check(start >= 0)
        var depth = 0
        for (i in start until loop.length) {
            when (loop[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return loop.substring(start, i + 1)
                }
            }
        }
        error("unterminated runBody")
    }

    @Test
    fun everyEngineEndingLogsItsActionAndReason() {
        val body = runBody()
        // Only the literal that is *returned*; the value inside an `if/else` feeding a logged variable is covered
        // by that variable's own log line just above.
        val ends = Regex("""return LoopResult\.HandedBack\(\s*LoopHandback\.ENGINE""")
            .findAll(body).map { it.range.first }.toList()
        assertTrue("the loop has engine endings at all", ends.isNotEmpty())
        for (at in ends) {
            // Either a log call immediately precedes this return, or it is the value of a `reason` that is logged
            // just above (the UCERTAIN/ENGINE choice).
            val before = body.substring(maxOf(0, at - 400), at)
            assertTrue(
                "an engine ending with no log line at ${body.substring(0, at).count { it == '\n' } + 1}",
                "logEngineEnd(" in before,
            )
        }
    }

    @Test
    fun theLineCarriesIdentityOnly() {
        val body = runBody()
        val fn = body.substringAfter("fun logEngineEnd(").substringBefore("\n        }")
        assertTrue("the action id and tool are named", "actionId" in fn && "toolNameOf" in fn)
        assertTrue("the reason is named", "reason=" in fn)
        assertTrue("the rule is named", "rule=" in fn)
        // Never the screen's words or what the owner typed: those can be personal data.
        for (forbidden in listOf("label", "text=", "body=", "typed")) {
            assertTrue("the log carries $forbidden", forbidden !in fn)
        }
    }
}
