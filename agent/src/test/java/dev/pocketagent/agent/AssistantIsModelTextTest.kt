package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ENGINE-1124 hard rule (tt 2026-11-23): **an assistant row is only ever text the model wrote.**
 *
 * The first version of this test scanned single source lines for `Row.Assistant(...` built from `texts.text(...)`.
 * The coordinator found the hole in it: `assistantRow(line)` with `line` rendered three lines above passes a
 * line-based scan. The rule is typed now — [assistantRow] and [publishAssistant] take [ModelText], which only
 * [ModelTexts] can mint — and this test pins the remaining edges a type cannot:
 *
 *  - the constructors are exactly the two that take a ModelText (a third, untyped one would reopen the hole);
 *  - `ModelTexts` has no entry point that takes app copy;
 *  - nothing in the session wraps `texts.text(...)` in a `ModelText`;
 *  - Stopping still writes no row at all.
 */
class AssistantIsModelTextTest {

    private fun read(rel: String): String = File(rel).readText()

    private val session: String = read("src/main/java/dev/pocketagent/agent/EngineSession.kt")
    private val modelText: String = read("src/main/java/dev/pocketagent/agent/ModelText.kt")

    private fun codeLines(text: String): List<String> = text.lines()
        .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }

    @Test
    fun theOnlyConstructorsTakeModelText() {
        val constructions = codeLines(session).filter { "Row.Assistant(" in it }
        val allowed = listOf(
            "private fun assistantRow(text: ModelText): Row.Assistant = Row.Assistant(++seq, text.value)",
            "private fun streamedAssistantRow(id: Long, text: ModelText): Row.Assistant = Row.Assistant(id, text.value)",
        )
        for (line in constructions) {
            assertTrue("an untyped assistant row: ${line.trim()}", line.trim() in allowed)
        }
        assertEquals("both constructors exist", 2, constructions.size)
    }

    @Test
    fun modelTextCanOnlyBeMintedFromAModelReply() {
        // The two entry points, and neither takes anything app-rendered. A second one would be the new hole.
        val entryPoints = codeLines(modelText).filter { "fun " in it && "ModelText(" in it }
            .map { it.trim() }.filter { it.startsWith("fun ") }
        assertEquals(
            "ModelTexts has exactly the two model-reply entry points: $entryPoints",
            listOf(
                "fun modelText(reply: String): ModelText = ModelText(reply)",
                "fun demoText(script: String): ModelText = ModelText(script)",
            ),
            entryPoints,
        )
    }

    @Test
    fun noAppCopyIsEverWrappedAsModelText() {
        // The one way left to break the rule with the types in place: wrap a rendered resource. Every call site
        // passes a variable the parser produced; none of them may take `texts.text(...)` directly.
        val offenders = codeLines(session).filter { "ModelTexts." in it && "texts.text(" in it }
        assertTrue("app copy wrapped as model text: $offenders", offenders.isEmpty())

        val sayWithAppCopy = codeLines(session).filter { Regex("""\bsay(Now)?\([^)]*texts\.text\(""").containsMatchIn(it) }
        assertTrue("say() called with app copy: $sayWithAppCopy", sayWithAppCopy.isEmpty())
    }

    @Test
    fun stoppingWritesNoAssistantRow() {
        val stop = session.substringAfter("override fun stop()").substringBefore("override fun restore(")
        assertFalse("Stop still speaks: $stop", "Row.Assistant(" in stop)
        assertFalse("Stop still speaks through say: $stop", Regex("""\bsay(Now)?\(""").containsMatchIn(stop))
        assertTrue("the unacknowledged stop keeps its one notice", "SessionNoticeKind.COMMAND_NOT_DELIVERED" in stop)
    }

    @Test
    fun theAppSpeakingGoesThroughNotices() {
        for (kind in listOf(
            "SessionNoticeKind.PLANNER_PARSE",
            "SessionNoticeKind.LAUNCH_REFUSED",
            "SessionNoticeKind.SCHEDULE_NOT_SAVED",
            "SessionNoticeKind.MUTE_NOT_WORKED",
            "SessionNoticeKind.COMMAND_NOT_DELIVERED",
            "SessionNoticeKind.RESULT_UNKNOWN",
        )) {
            assertTrue("$kind is never raised", kind in session)
        }
    }

    @Test
    fun theFixedPlanOpeningIsGone() {
        assertFalse("the plan opening is back", "TextKey.PlanReadyApp," in session)
        assertFalse("the plan opening is back", "TextKey.PlanReady, p.app" in session)
    }

    @Test
    fun onceIsReservedForTheMuteOnly() {
        // Review point 1: `once` used to be per kind and picked up TRIGGER_QUEUED, so a second queued plan said
        // nothing at all. Only a global, per-install condition may be once; everything else dedupes by object.
        val onceCalls = codeLines(session).filter { "once = true" in it }
        for (line in onceCalls) {
            assertTrue("`once` is only for the mute: ${line.trim()}", "MUTE_NOT_WORKED" in line || "ScheduleNotice" in line && false)
        }
        assertTrue("the queued trigger says so every time", "once = true" !in session.substringAfter("SessionNoticeKind.TRIGGER_QUEUED"))
    }

    @Test
    fun aReminderIsANoticeNotTheModelsLine() {
        // b10 item 3: the reminder body is the owner's own plan text or something the app composed. It used to be
        // published with `publishAssistant(ModelTexts.modelText(text))`, i.e. wrapped into model text by hand — the
        // exact hole the type cannot close on its own, because the wrap happens on a String the caller had.
        val reminder = session.substringAfter("override fun deliverReminder(").substringBefore("}\n    }")
        assertTrue("the reminder reaches the owner as a notice", "SessionNoticeKind.REMINDER" in reminder)
        assertFalse("and never as an assistant row", "publishAssistant" in reminder)
        assertFalse("nor by wrapping its text as model text", "ModelTexts.modelText" in reminder)
    }
}
