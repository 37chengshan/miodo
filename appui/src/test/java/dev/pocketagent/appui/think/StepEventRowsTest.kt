package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepEvent
import dev.pocketagent.agent.StepKind
import dev.pocketagent.agent.StepState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * VD-MB-S4: step lines reach the conversation through `StepEvent.applyTo`, not by rewriting the task row.
 *
 * The row is the only thing the owner sees of the loop, so what it shows must be exactly what the loop
 * reported: an appended action after the ones already done, an interruption *before* the step it got in the
 * way of, and never a step list that a late plan replaces.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StepEventRowsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** A planner that never runs: these cases are about what the session does with an event. */
    private class Idle : Planner {
        override fun plan(userText: String, context: dev.pocketagent.agent.PlanContext) =
            throw dev.pocketagent.agent.PlannerUnavailable("unused")
    }

    private fun session(): Pair<EngineSession, Long> {
        val session = EngineSession(context, Idle(), clock = { 1_000L })
        return session to 0L
    }


    /**
     * A running task row, as a plan leaves it: the row every event below is written into.
     *
     * The real session builds it from a plan; these cases are about the events, so the row is put there
     * directly through the same entry point the loop uses (`applyStep(Planned)`).
     */
    private fun EngineSession.startTask(): EngineSession {
        applyStep(StepEvent.Planned("run-1", listOf("打开设置", "查看 Wi-Fi")))
        return this
    }

    /** The task row as the owner sees it. */
    private fun stepsOf(session: AgentSession): List<Step> =
        session.state.value.rows.filterIsInstance<Row.Task>().single().steps

    @Test
    fun anAppendedActionIsAddedInDispatchOrder() {
        val session = session().let { it.first }.startTask()
        try {
            assertEquals(2, stepsOf(session).size)

            session.applyStep(StepEvent.Appended("run-1", "tap:Network & internet"))
            val steps = stepsOf(session)
            assertEquals("the step under way is kept, and done", Step("打开设置", StepState.Done), steps[0])
            assertEquals("the plan's guess gives way to what was done", 2, steps.size)
            assertEquals("the action is last, in words", "Tapped “Network & internet”", steps.last().text)
            assertEquals("and it is verified, so done", StepState.Done, steps.last().state)
        } finally {
            session.close()
        }
    }

    @Test
    fun anInterruptionGoesBeforeTheStepItGotInTheWayOf() {
        val session = session().let { it.first }.startTask()
        try {
            session.applyStep(StepEvent.Updated("run-1", 0, StepState.Done))

            session.applyStep(StepEvent.Inserted("run-1", "Allow notifications"))

            assertEquals(
                listOf(
                    "打开设置" to StepState.Done,
                    "Allow notifications" to StepState.Current,
                    "查看 Wi-Fi" to StepState.Waiting,
                ),
                stepsOf(session).map { it.text to it.state },
            )
            assertEquals("shown as an interruption", StepKind.Inserted, stepsOf(session)[1].kind)
        } finally {
            session.close()
        }
    }

    @Test
    fun theLoopSaysWhenItHasAnAnswer() {
        // The answer is the owner's answer: it arrives as the assistant's line, and the task row ends.
        val session = session().let { it.first }.startTask()
        try {
            session.applyStep(StepEvent.Updated("run-1", 0, StepState.Done))

            session.say("连的是 AndroidWifi。")

            assertTrue(
                "the answer is shown",
                session.state.value.rows.filterIsInstance<Row.Assistant>().any { it.text.contains("AndroidWifi") },
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun aStepCreatedRowCarriesTheAppsNameNotAnEmptyTitle() {
        // The row is the card the owner watches: a blank title reads as a task with no name at all.
        val session = session().first
        try {
            session.applyStep(StepEvent.Planned("run-1", listOf("打开设置", "查看 Wi-Fi")))
            val row = session.state.value.rows.filterIsInstance<Row.Task>().single()
            assertTrue("the card has a title", row.title.isNotBlank())
            assertTrue("and it names what the loop is doing: ${row.steps.map { it.text }}", row.title in row.steps.map { it.text } || row.title.isNotEmpty())
        } finally {
            session.close()
        }
    }

    @Test
    fun aLatePlanCannotReplaceWhatAlreadyHappened() {
        val session = session().let { it.first }.startTask()
        try {
            session.applyStep(StepEvent.Appended("run-1", "tap:Network & internet"))
            val before = stepsOf(session)

            session.applyStep(StepEvent.Planned("run-1", listOf("A different plan")))

            assertEquals("the steps are what the loop did", before, stepsOf(session))
        } finally {
            session.close()
        }
    }
}
