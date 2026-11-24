package dev.pocketagent.agent

import org.junit.Assert.assertEquals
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

    // ---- VD-1124 a16: the seams the first round had and the later segments did not ----------------------------

    @Test
    fun everyConstructionCanReadAPictureWhenTheTreeCannot() {
        // The measured gap: a self-drawn app (no accessibility tree) was readable in the first round and unreadable
        // in the continuation, the stages and the send stage — because those passed no textFallback/vision.
        constructions("DisplayRun(").forEach { (line, body) ->
            listOf("textFallback =", "vision =", "visionBound =", "visionLease =").forEach { wire ->
                assertTrue(
                    "the construction at EngineSession.kt:$line passes no `$wire`, so a screen with no tree is " +
                        "unreadable in this segment",
                    body.contains(wire),
                )
            }
        }
    }

    @Test
    fun everyConstructionRefusesActionsOnALockedPhone() {
        // The same shape: a locked phone was refused in the first round and acted on in the later ones.
        constructions("DisplayRun(").forEach { (line, body) ->
            assertTrue(
                "the construction at EngineSession.kt:$line passes no deviceGate, so a locked phone is acted on here",
                body.contains("deviceGate ="),
            )
        }
    }

    @Test
    fun everyConstructionCanFollowTheModelIntoAnotherApp() {
        // `open_app` needs both halves: the launch's confirmation and the engine rebuild. A segment with one and not
        // the other reports success and then acts through an engine that still believes it is in the old app.
        //
        // The send stage is deliberately exempt: its whole job is one tap on send in the conversation the pre-check
        // confirmed, and following the model into another app there would be a send to an app nothing verified. Its
        // `actionIdPrefix = "vd-send"` is how it is told apart from the segments that do follow.
        val following = constructions("DisplayRun(").filterNot { (_, body) -> body.contains("actionIdPrefix = \"vd-send\"") }
        assertTrue("no following construction found", following.isNotEmpty())
        following.forEach { (line, body) ->
            assertTrue(
                "the construction at EngineSession.kt:$line passes no takePendingOpen",
                body.contains("takePendingOpen ="),
            )
            assertTrue(
                "the construction at EngineSession.kt:$line passes no rebuildEngineFor",
                body.contains("rebuildEngineFor ="),
            )
        }
    }

    /** A fill stage that changed apps was given the single-app guard, under which a send can be approved. */
    @Test
    fun aStageKeepsItsOwnGuardWhenItChangesApps() {
        val stage = constructions("DisplayRun(").map { it.second }.single { "afterAnswer = bringBackAfterAnswer(service, displayId, runId)" in it && "sendOutcome" !in it }
        assertTrue("rebuildEngineFor(target, service, displayId, runId, draftStageGuard)" in stage)
        assertTrue("mayFollow(" in stage)
    }

    @Test
    fun everyConstructionPhotographsOnlyTheRunsWindows() {
        // A3: the capture is told the packages this run may act on, live. Without the installer the capture keeps
        // whatever set the previous run left.
        constructions("DisplayRun(").forEach { (line, body) ->
            assertTrue(
                "the construction at EngineSession.kt:$line passes no installAllowed",
                body.contains("installAllowed ="),
            )
        }
    }

    @Test
    fun everyLaterSegmentBuildsItsSeamsFromTheOneFactory() {
        // One place decides what a segment can see and touch (a16). A construction that assembles its own copy is
        // how the continuation and the stages drifted apart from the first round in the first place.
        val text = source.readText()
        val later = constructions("DisplayRun(").filterNot { (_, body) ->
            // The first round predates the factory and is the reference it reproduces; it builds its fallback with a
            // sample sink the factory has no run id for.
            body.contains("onAction = { request ->") && body.contains("sendOutcome = settlement.wrap")
        }
        assertTrue("no later construction found", later.isNotEmpty())
        later.forEach { (line, body) ->
            assertTrue(
                "the construction at EngineSession.kt:$line passes a fallback of its own instead of the factory's",
                !body.contains("textFallbackFor(") || body.contains("textFallback = layer.fallback"),
            )
        }
        assertEquals(
            "the continuation, the stages and the send stage all build their seams from the factory",
            3,
            // Calls only: the declaration's parameter list is on the next line and has no `displayId` immediately.
            Regex("""displayLayerFor\(displayId""").findAll(text).count(),
        )
    }
}
