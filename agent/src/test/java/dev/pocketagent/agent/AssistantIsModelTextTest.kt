package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ENGINE-1124 hard rule (tt 2026-11-23): **an assistant row is only ever text the model wrote.**
 *
 * The trigger was Stop posting `LoopStopped` as an assistant message, so the app looked like it was talking. The
 * rule is mechanical, so it is pinned mechanically — a reviewer reading 40 call sites will miss one, a scan of the
 * file cannot:
 *
 *  - `Row.Assistant(...)` is constructed only inside the two helpers that own model text (`assistantRow`,
 *    `streamedAssistantRow`) and published through `publishAssistant`;
 *  - nothing that builds an assistant row may take a `texts.text(...)` / `TextKey` argument — that is the app
 *    speaking, and it belongs in a [SessionNotice] or on [Row.Task];
 *  - and the routine the owner actually reported (Stop) writes no assistant row at all.
 */
class AssistantIsModelTextTest {

    private val source: String = File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()

    /** Every `Row.Assistant(` after removing comments, so a doc mention does not count as a construction. */
    private fun constructions(): List<String> = source.lines()
        .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
        .filter { "Row.Assistant(" in it }

    @Test
    fun theOnlyConstructorsAreTheTwoModelTextHelpers() {
        val allowed = listOf(
            "private fun assistantRow(text: String): Row.Assistant = Row.Assistant(++seq, text)",
            "private fun streamedAssistantRow(id: Long, text: String): Row.Assistant = Row.Assistant(id, text)",
        )
        for (line in constructions()) {
            val trimmed = line.trim()
            assertTrue("an assistant row built outside the model-text helpers: $trimmed", trimmed in allowed)
        }
        assertEquals("both helpers exist, so the allow-list is not empty by accident", 2, constructions().size)
    }

    @Test
    fun noAssistantRowIsBuiltFromAppCopy() {
        // The app's own sentences all come from these two shapes. If one of them ever ends up as an argument to a
        // row construction (or to `say`, which is the older spelling of one), the build fails here.
        val offenders = constructions().filter { "texts.text(" in it || "TextKey." in it }
        assertTrue("app copy in an assistant row: $offenders", offenders.isEmpty())

        val sayWithAppCopy = source.lines()
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
            .filter { Regex("""\bsay(Now)?\([^)]*texts\.text\(""").containsMatchIn(it) }
        assertTrue("say() called with app copy: $sayWithAppCopy", sayWithAppCopy.isEmpty())
    }

    @Test
    fun stoppingWritesNoAssistantRow() {
        // The reported symptom. The stop path ends the task on its card and, when an approval never went out, raises
        // SEND_NOT_SENT — it publishes no model text at all.
        val stop = source.substringAfter("override fun stop()").substringBefore("override fun restore(")
        assertFalse("Stop still speaks: $stop", "Row.Assistant(" in stop)
        assertFalse("Stop still speaks through say: $stop", Regex("""\bsay(Now)?\(""").containsMatchIn(stop))
        assertTrue("the undelivered approval keeps its one notice", "SessionNoticeKind.SEND_NOT_SENT" in stop)
    }

    @Test
    fun theAppSpeakingGoesThroughNotices() {
        // Anything the app says about itself must be a notice now; a handful of kinds are enough evidence that the
        // migration happened where the audit said it would.
        for (kind in listOf(
            "SessionNoticeKind.PLANNER_PARSE",
            "SessionNoticeKind.LAUNCH_REFUSED",
            "SessionNoticeKind.SCHEDULE_NOT_SAVED",
            "SessionNoticeKind.MUTE_NOT_WORKED",
            "SessionNoticeKind.COMMAND_NOT_DELIVERED",
            "SessionNoticeKind.RESULT_UNKNOWN",
        )) {
            assertTrue("$kind is never raised", kind in source)
        }
    }

    @Test
    fun theFixedPlanOpeningIsGone() {
        // tt named this one: "好的，我打开 %1$s，看着屏幕一步步做。" is not the model's sentence, and the task card
        // above it already says what runs.
        assertFalse("the plan opening is back", "TextKey.PlanReadyApp," in source)
        assertFalse("the plan opening is back", "TextKey.PlanReady, p.app" in source)
    }
}
