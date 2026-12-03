package dev.pocketagent.agent.mika

import dev.pocketagent.agent.LoopOutcome
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.history.ChatCodec
import dev.pocketagent.agent.history.StoredChat
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.display.LoopResult
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * U6, 11-29 22:00 walk: "重启后恢复的卡片：3 步变 1 步，思考 69 秒变 75 秒".
 *
 * The card the owner reads while a Mika run works is folded in [dev.pocketagent.agent.runui.TaskRunLedger], which
 * lives in the process; history saves the conversation rows. The row was written once at plan time — the plan's
 * first step, current — and never moved, so a restart rebuilt a finished three-step task as one step. These tests
 * pin the row fold and the history round trip that reproduces the walk, plus the single ending instant that keeps
 * the shown thinking time from changing on restart.
 */
class MikaCardRowsTest {

    private val plan = listOf("打开设置", "搜索无线网络", "读出已连接的网络")
    private val rowId = 7L

    private fun taskRow() = Row.Task(
        id = rowId,
        title = "查看 WiFi",
        app = "设置",
        pkg = "com.android.settings",
        steps = listOf(Step(plan.first(), StepState.Current)),
        upcoming = plan.drop(1),
        state = TaskState.Running,
        startedAt = 1_000L,
        planSteps = plan,
    )

    /** The plan laid out first (what `MikaRun.runLoop` starts with), then the real step the loop is on. */
    private fun published(rows: List<Row>, index: Int, state: StepUiState) =
        MikaCardRows.step(rows, rowId, index, state)

    @Test
    fun aFinishedThreeStepRunComesBackAsThreeSteps() {
        // Mika publishes the current step first, then marks everything before it done (RunEvent.ModelReply).
        var rows: List<Row> = listOf(taskRow())
        rows = published(rows, 2, StepUiState.Current)
        rows = published(rows, 0, StepUiState.Done)
        rows = published(rows, 1, StepUiState.Done)
        // The loop's own ending closes the step it is on, exactly as EngineSession's finishRun does.
        val ended = LoopOutcome.finish(
            dev.pocketagent.agent.AgentUiState(rows = rows),
            LoopResult.Done(answer = "已连上"),
            now = 5_000L,
            handbackReason = null,
        ).rows
        val task = ended.single() as Row.Task
        assertEquals("the live card and the row are one list", 3, task.steps.size)
        assertEquals(plan, task.steps.map { it.text })

        // What history keeps, decoded the way the next start reads it: `restore` clears `upcoming` (history has
        // nothing to come), and the card is drawn from `steps` alone.
        val decoded = ChatCodec.decode(ChatCodec.encode(listOf(StoredChat(1L, "查看 WiFi", 5_000L, ended))))
        val restored = decoded.single().rows.single() as Row.Task
        val restoredSteps = restored.copy(upcoming = emptyList(), state = TaskState.Done)
        assertEquals("3 步变 1 步 was this count", 3, restoredSteps.steps.count { it.state == StepState.Done })
    }

    @Test
    fun aRunThatNeverAdvancesKeepsItsOneStep() {
        // `runLoop` lays the whole plan out as Pending before the first turn; that is a plan, not progress.
        var rows: List<Row> = listOf(taskRow())
        plan.indices.forEach { rows = published(rows, it, StepUiState.Pending) }
        val task = rows.single() as Row.Task
        assertEquals(1, task.steps.size)
        assertEquals(StepState.Current, task.steps.single().state)
        assertEquals(plan.drop(1), task.upcoming)
    }

    @Test
    fun aFailedStepIsKeptAsTheStepItFailedOn() {
        var rows: List<Row> = listOf(taskRow())
        rows = published(rows, 1, StepUiState.Current)
        rows = published(rows, 0, StepUiState.Done)
        rows = published(rows, 1, StepUiState.Failed)
        val task = rows.single() as Row.Task
        assertEquals(listOf(StepState.Done, StepState.Failed), task.steps.map { it.state })
        assertEquals(3, task.planSteps.size)
    }

    /**
     * U6's second half: 69 秒 before a restart, 75 秒 after. The card's `Ended` and the row's `endedAt` are two
     * stamps of one ending; the row's was read after the teardown (releasing the engine, the export journal), so
     * history kept a later instant than the card showed. Wiring, so a source assertion — there is no behaviour to
     * observe without a device run, and the failure is exactly a second clock read creeping back in.
     */
    @Test
    fun theCardAndItsRowEndAtTheSameInstant() {
        val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val body = bodyOf(source, "private fun finishRun(")
        assertEquals("finishRun must read the clock once", 1, Regex("""val endedAt = clock\(\)""").findAll(body).count())
        val stamp = body.indexOf("val endedAt = clock()")
        val card = body.indexOf("carded?.finish(")
        org.junit.Assert.assertTrue("the ending is stamped before the card is closed", stamp in 0 until card)
        org.junit.Assert.assertTrue(
            "the card's Ended uses the one stamp, not a second clock read",
            "val carded = mikaTimelines.remove(runId)" in body && "carded?.finish(" in body && "endedAt, reason =" in body,
        )
        org.junit.Assert.assertTrue(
            "the row is stamped with the same value",
            Regex("""LoopOutcome\.finish\(\s*it,\s*result,\s*endedAt,\s*cardReason\s*[,)]""").containsMatchIn(body),
        )
    }

    /** One Kotlin function's source, by brace matching (the pattern the repo's wiring tests use). */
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
}
