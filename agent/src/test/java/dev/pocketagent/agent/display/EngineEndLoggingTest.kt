package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

    /** The real loop: the phone refused a tap, and the line says what refused it. */
    @Test
    fun aRefusedActionIsLoggedWithTheEnginesReason() {
        val pkg = "com.android.settings"
        fun screen(generation: Long) = Observation(
            taskId = "t", epoch = 1, capturedAt = 1_000, generation = generation, contentVersion = generation,
            incarnation = "lease", displayId = 4,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = 4)),
            elements = listOf(
                Element("row", ElementRole.BUTTON, "Secret label", pkg = pkg, windowId = 7,
                    bounds = Bounds(0, 0, 1000, 200), actionable = true, displayId = 4),
            ),
        )
        var generation = 1L
        var current = screen(generation)
        val lines = mutableListOf<String>()
        DisplayPlanningView.logger = { if (it.startsWith("engine-end")) lines += it }
        val result = try {
            runBlocking {
                DisplayAgentLoop(
                    budget = LoopBudget(),
                    clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
                    route = null,
                    observe = { current = screen(++generation); current },
                    stamp = { current.stamp() },
                    settle = { current = screen(++generation); current },
                    planner = DisplayPlanner { _, nodes, _ -> DisplayTool.Tap(nodes.first().ref!!) },
                    submitter = DisplayActionSubmitter { _, _ ->
                        FlowResult(TaskState.REJECTED, ActionResult(ActionStatus.NOT_DISPATCHED, "some_new_refusal"))
                    },
                    displayId = 4,
                    packageName = pkg,
                    emit = {},
                ).run("x")
            }
        } finally {
            DisplayPlanningView.logger = {}
        }
        assertEquals(LoopHandback.ENGINE, (result as LoopResult.HandedBack).reason)
        val line = lines.single()
        assertTrue(line, "reason=some_new_refusal" in line && "/tap" in line.lowercase())
        assertTrue(line, "Secret label" !in line)
    }
}
