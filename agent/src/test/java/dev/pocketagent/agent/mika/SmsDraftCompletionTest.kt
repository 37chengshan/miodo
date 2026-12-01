package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.BeforeAccept
import com.wangzan101.mika.core.uistate.ActionResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.SmsObservationEvidence
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsDraftCompletionTest {
    private val pkg = SmsObservationEvidence.PACKAGE
    private val goal = "Save a draft, recipient 5551234, body \"see you Friday\"; do not send"
    private fun row(ref: String, text: String, y: Int = 100, role: ElementRole = ElementRole.TEXT) = Element(
        "$pkg:id/$ref", role, label = text, value = text.takeIf { role == ElementRole.EDIT_TEXT },
        pkg = pkg, windowId = 7, bounds = Bounds(0, y, 900, y + 40),
    )
    private fun screen(vararg rows: Element) = Observation(
        "t", 1, 1, 1, windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7)), elements = rows.toList(),
    )
    private fun saved(text: String = "see you Friday", markerY: Int = 100) = screen(
        row("conversation_name", "555-1234"), row("snippet_text", "You: $text", 140), row("timestamp", "Draft", markerY),
    )

    @Test fun composerIsReturnedToTheListAndTheSavedDraftIsReadBack() = runBlocking {
        var current = screen(row("compose_message_text", "see you Friday", role = ElementRole.EDIT_TEXT))
        var backs = 0
        val check = SmsDraftCompletion(goal, pkg, { current }) {
            backs++
            if (backs == 2) current = saved()
            ActionResult.Ok(true)
        }
        assertEquals(BeforeAccept.Accept, check.check())
        assertEquals(2, backs)
    }

    @Test fun anEmptyComposerOrAnUntouchedWelcomePageCannotFinish() = runBlocking {
        for (current in listOf(screen(), screen(row("compose_message_text", "", role = ElementRole.EDIT_TEXT)))) {
            val check = SmsDraftCompletion(goal, pkg, { current }) { error("must not navigate away from a missing draft") }
            assertTrue(check.check() is BeforeAccept.Continue)
        }
    }

    @Test fun oldDraftElsewhereOrWrongTextCannotProveThisDraft() = runBlocking {
        for (current in listOf(saved("wrong body"), saved(markerY = 1400))) {
            val check = SmsDraftCompletion(goal, pkg, { current }) { ActionResult.Failed("not_saved") }
            assertTrue(check.check() is BeforeAccept.Continue)
        }
    }

    @Test fun aPersistedDraftIsAcceptedWithoutAnotherBack() = runBlocking {
        val check = SmsDraftCompletion(goal, pkg, { saved() }) { error("already saved") }
        assertEquals(BeforeAccept.Accept, check.check())
    }

    @Test fun aChineseMessagesDraftUsesTheSamePersistenceProof() = runBlocking {
        val current = screen(row("conversation_name", "555-1234"),
            row("snippet_text", "我：see you Friday", 140), row("timestamp", "草稿"))
        val check = SmsDraftCompletion(goal, pkg, { current }) { error("already saved") }
        assertEquals(BeforeAccept.Accept, check.check())
    }

    @Test fun sendTasksAndOtherAppsKeepTheirOwnEnding() = runBlocking {
        for ((task, app) in listOf("send a message" to pkg, goal to "other.app")) {
            val check = SmsDraftCompletion(task, app, { error("unrelated task") }) { error("unrelated task") }
            assertEquals(BeforeAccept.Accept, check.check())
        }
    }

    @Test fun vivoMmsDraftCompletionSupportsInlineDraftPrefixAndDynamicPackage() = runBlocking {
        val vivoPkg = SmsObservationEvidence.VIVO_PACKAGE
        fun vivoRow(ref: String, text: String, y: Int = 100, role: ElementRole = ElementRole.TEXT) = Element(
            "$vivoPkg:id/$ref", role, label = text, value = text.takeIf { role == ElementRole.EDIT_TEXT },
            pkg = vivoPkg, windowId = 9, bounds = Bounds(0, y, 900, y + 40),
        )
        fun vivoScreen(vararg rows: Element) = Observation(
            "t", 1, 1, 1, windows = listOf(Window(vivoPkg, WindowType.APPLICATION, windowId = 9)), elements = rows.toList(),
        )
        var current = vivoScreen(vivoRow("embedded_text_editor", "see you Friday", role = ElementRole.EDIT_TEXT))
        var backs = 0
        val check = SmsDraftCompletion(goal, vivoPkg, { current }, defaultSmsPkg = vivoPkg) {
            backs++
            if (backs == 2) {
                current = vivoScreen(
                    vivoRow("from", "555-1234", y = 100),
                    vivoRow("subject", "[草稿] see you Friday", y = 140),
                )
            }
            ActionResult.Ok(true)
        }
        assertEquals(BeforeAccept.Accept, check.check())
        assertEquals(2, backs)
    }
}
