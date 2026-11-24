package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ENGINE-1124, review rounds 7-11: the five remaining ways the app could speak, cling to a live-looking step, or
 * claim an engine it does not have.
 *
 * 11 is a device fact (a flow), 7/8/9/10 are the session's own decisions, and both are pinned here as values.
 */
class EngineHonestyTest {

    // ---- 7/9: a dispatch failure is a notice with its real reason -----------------------------

    /** The source of one Kotlin function, by brace matching — a fixed window is how the last three of these tests
     *  failed against code that was correct. */
    private fun bodyOf(source: String, signature: String): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "no $signature" }
        var depth = 0
        var seenBrace = false
        for (i in start until source.length) {
            when (source[i]) {
                '{' -> { depth++; seenBrace = true }
                '}' -> { depth--; if (seenBrace && depth == 0) return source.substring(start, i + 1) }
            }
        }
        error("unterminated $signature")
    }

    @Test
    fun aDispatchFailureIsANoticeWithTheCallersReason() {
        // `failDispatch` used to end in `say(message)`, so every dispatch failure — a user's "no", a VirtualOnly
        // refusal, a missing engine — arrived as the app talking in the chat. It now needs a kind, a state and the
        // card's reason, and the compiler refuses a caller that does not say why.
        val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val body = bodyOf(source, "private fun failDispatch(")
        assertFalse("failDispatch still speaks: $body", Regex("""\bsay(Now)?\(""").containsMatchIn(body))
        assertTrue("it raises a notice instead", "notice(kind, message" in body)
        assertTrue("and writes the card's reason", "endTaskWithReason(reason, state = state)" in body)

        // Every caller names its kind: none may pass the message alone and inherit a default. The arguments are
        // bracket-matched, not regexed, because the first argument is itself a call with parentheses.
        // Code only: the KDoc names the function too, and a doc mention is not a caller.
        val code = source.lines().filterNot { it.trimStart().startsWith("*") }.joinToString("\n")
        val callers = code.split("failDispatch(").drop(1)
            // The declaration's own argument list is the one that begins with the `message` parameter.
            .filterNot { it.trimStart().startsWith("message: String,\n        kind: SessionNoticeKind,") }
            .map { rest ->
            var depth = 1
            var i = 0
            while (i < rest.length && depth > 0) {
                when (rest[i]) {
                    '(' -> depth++
                    ')' -> depth--
                }
                i++
            }
            rest.substring(0, i - 1)
        }
        assertTrue("callers: $callers", callers.isNotEmpty())
        for (args in callers) {
            assertTrue("a caller without a kind: $args", "SessionNoticeKind." in args)
        }
    }

    @Test
    fun aRefusedTaskIsStoppedWithItsOwnReasonNotAnEngineFailure() {
        // Review 9: refuseRun ended with `failDispatch(EngineUnreachable)`, so "no hidden screen in VirtualOnly"
        // was reported as "the engine is not responding".
        val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val refuse = bodyOf(source, "private fun refuseRun(")
        assertFalse("a refusal names the engine", "EngineUnreachable" in refuse)
        assertTrue("a refusal keeps its own line", "SessionNoticeKind.LAUNCH_REFUSED" in refuse)
        assertTrue("and a 'no' is Stopped, not Failed", "TaskState.Stopped" in refuse)
    }

    @Test
    fun aMemoryReceiptIsANoticeWithItsOwnUndoId() {
        // Review 8: the memory receipt was a chat row wrapped in ModelText, and the undo button's id was that
        // row's. Both are gone: the receipt is a notice, and the id the UI hands back is its own field.
        val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val receipt = source.substringAfter("private fun memoryCommand(").substringBefore("private fun memoryReply(")
        assertTrue("the receipt is a notice", "SessionNoticeKind.MEMORY_RESULT" in receipt)
        assertFalse("and no longer an assistant row", "streamedAssistantRow" in receipt)
        assertTrue("the id is kept for the UI", "memoryUndoReceiptId" in receipt)
        assertTrue("and still accepted by undo", "memoryUndoReceiptId ?: state.value.memoryUndoRowId" in source)
    }

    // ---- 10: an ended task leaves nothing looking live --------------------------------------

    @Test
    fun anEndedTaskLeavesNoCurrentStep() {
        // The reported symptom was a breathing green dot under a failed/stopped card: `AgentLogic.steps` kept
        // `i == done` as Current whenever the state was not Failed, which Stopped never was.
        val failed = AgentLogic.steps(listOf("open", "type"), TaskState.Failed, current = 0, waiting = false, doneCount = 1)
        assertEquals("the step it died on", StepState.Failed, failed[1].state)
        assertFalse("nothing is still running", failed.any { it.state == StepState.Current })

        val stopped = AgentLogic.steps(listOf("open", "type"), TaskState.Stopped, current = 0, waiting = false, doneCount = 1)
        assertFalse("a stop leaves nothing running either: $stopped", stopped.any { it.state == StepState.Current })
        assertEquals("the step it stopped at is not a success", StepState.Failed, stopped[1].state)

        // A running task is unchanged: its current step is Current, and the ones before it are Done.
        val running = AgentLogic.steps(listOf("open", "type", "send"), TaskState.Running, current = 1, waiting = false, doneCount = 1)
        assertEquals(listOf(StepState.Done, StepState.Current), running.map { it.state })
    }

    @Test
    fun anEngineThatVanishedClosesTheCard() {
        val row = Row.Task(
            1, "t", "Settings", "com.android.settings", listOf(Step("open", StepState.Current)),
            emptyList(), TaskState.Running, startedAt = 1L,
        )
        val after = AgentLogic.engineAbsentState(AgentUiState(rows = listOf(row)), now = 2L)
        val task = after.rows.single() as Row.Task
        assertEquals(TaskState.Failed, task.state)
        assertNotNull("the card is closed", task.endedAt)
    }

    // ---- 11: the badge is live, and "the service is off" is not "ready" ----------------------

    @Test
    fun readinessIsNotReadyWithoutTheAccessibilityService() {
        // 5560: no accessibility service, and the badge still said Ready while every dispatch failed. The rule is
        // that the engine's own eye must be there; the watcher publishes this without waiting for a task.
        val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue("the accessibility service gates readiness", "accessibility?.value?.loss != null" in source)
        assertTrue("it is published before any task", "watchReadiness()" in source.substringAfter("init {"))
        assertTrue(
            "the pairing link is followed, not merely read",
            "connectionStateFlow()" in source,
        )
    }

    @Test
    fun theConnectionStatesMapToTheThreeHonestAnswers() {
        // The split from review 5, re-checked here because it is the same badge: Ready only when connected, an
        // attempt in flight is a disconnect (a hidden screen cannot be made *yet*), and never-paired is its own
        // answer with its own next step.
        val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val readiness = source.substringAfter("private fun deviceReadiness()").substringBefore("private fun causeFor(")
        val readyArm = readiness.substringAfter("is DebugConnectionState.Ready ->")
        describe(readyArm, ScreenReadiness.Ready)
        val inFlight = readiness.substringAfter("DebugConnectionState.Pairing,").substringBefore("is DebugConnectionState.Disconnected ->")
        describe(inFlight, ScreenReadiness.Disconnected)
        assertNull("and no silent NotPaired fallback", Regex("""getOrElse \{ ScreenReadiness\.NotPaired""").find(readiness))
    }

    private fun describe(arm: String, expected: ScreenReadiness) {
        assertTrue("$arm should be $expected", "ScreenReadiness.${expected.name}" in arm)
    }

    // ---- b8-2: the device's own "不继续" path ------------------------------------------------

    @Test
    fun aDeclinedDegradeStopsTheRunAndSaysNothingInTheModelsVoice() {
        // Reproduced on 5560 (Auto, not paired, "不继续"): a task row stopped correctly, but a model bubble said
        // "the engine is not responding" and the failed card's first step was still a green in-progress dot. Three
        // claims, one per part of the fix.
        assertEquals("a no stops the run, it does not fail it", TaskState.Stopped, AgentLogic.refusalOutcome(declined = true))
        assertEquals("a dispatch that could not happen still fails", TaskState.Failed, AgentLogic.refusalOutcome(declined = false))

        // The row the bubble used to be: nothing publishes an assistant row on a refusal path.
        val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val refuse = bodyOf(source, "private fun refuseRun(")
        assertFalse("no assistant row from a refusal", "assistantRow" in refuse)
        assertFalse("and no publishAssistant", "publishAssistant" in refuse)
        assertTrue("it is a notice with the owner's own reason", "SessionNoticeKind.DECLINED" in refuse)

        // The green dot: a stopped task has no step under way.
        val stopped = AgentLogic.steps(listOf("open"), TaskState.Stopped, current = 0, waiting = false, doneCount = 0)
        assertFalse("no step is still running: $stopped", stopped.any { it.state == StepState.Current })
    }

    @Test
    fun theDeclinePathNeverNamesTheEngine() {
        // The exact sentence that leaked: "引擎没有响应；请确认无障碍服务和引擎已开启" for a person who had just said no.
        val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val fallback = bodyOf(source, "private suspend fun fellBackToOwnerScreen(")
        assertFalse("the decline branch does not mention the engine", "EngineUnreachable" in fallback)
        assertTrue("it refuses with the owner's own key", "VirtualFallbackDeclined" in fallback)
        assertTrue("and marks it as a decline", "declined = true" in fallback)
    }
}
