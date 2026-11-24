package dev.pocketagent.agent

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wires that reach every `DisplayRun` this session builds (c17 item 3).
 *
 * This is a source test on purpose. The parameter it guards — the phone's own launcher and IME list — has a null
 * default that silently falls back to the hard-coded AOSP ids, so a construction that forgets it *works*, compiles,
 * and acts on the owner's home screen on the one phone this is built for. There is no behaviour to observe without
 * a device, and four constructions inside one private function are not reachable from a unit test; what can be
 * checked is that each of them passes the wire.
 *
 * The same shape caught the real bug these came from: the continuation loop and both cross-app stages passed no
 * `neverAdopted` at all, so only the first loop knew the phone's launcher.
 */
class DisplayRunWiringTest {

    private val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt")

    @Test
    fun everyDisplayRunIsToldWhichPackagesThisPhoneMustNeverAdopt() {
        val run = constructions("DisplayRun(")
        assertTrue("no DisplayRun construction found: ${source.absolutePath}", run.isNotEmpty())
        run.forEach { (line, body) ->
            assertTrue(
                "the construction at EngineSession.kt:$line passes no neverAdopted, so it falls back to the AOSP " +
                    "launcher/IME ids on a phone whose own ids differ",
                body.contains("neverAdopted = neverAdopted"),
            )
        }
    }

    @Test
    fun aConstructionOnTheOwnersScreenKnowsToBringTheAppBack() {
        // Only an on-main construction has an owner screen to return to; the virtual-display ones correctly pass
        // nothing. So the assertion is the weaker, honest one: whenever `displayId` is the main display constant,
        // `afterAnswer` must be there too.
        constructions("DisplayRun(").forEach { (line, body) ->
            if (body.contains("dev.pocketagent.contracts.MAIN_DISPLAY_ID")) {
                assertTrue(
                    "the main-display construction at EngineSession.kt:$line passes no afterAnswer",
                    body.contains("afterAnswer ="),
                )
            }
        }
    }

    /** Each `name(` call in the file, with the line it starts on and the full argument text. */
    private fun constructions(name: String): List<Pair<Int, String>> {
        val text = source.readText()
        val out = mutableListOf<Pair<Int, String>>()
        var index = text.indexOf(name)
        while (index >= 0) {
            var depth = 0
            var i = index + name.length - 1
            while (i < text.length) {
                when (text[i]) {
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                i++
            }
            out += (text.take(index).count { it == '\n' } + 1) to text.substring(index, minOf(i + 1, text.length))
            index = text.indexOf(name, i)
        }
        return out
    }
}
