package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which announcement a plan gets.
 *
 * The bug: a real model asked to "open Settings and see which Wi-Fi is connected" filled `to` with
 * `"Wi-Fi settings screen showing the currently connected network"`, because the schema demanded a
 * recipient for every task. The session then announced "Opening Settings and sending this message to
 * 'Wi-Fi settings screen…'" — a lookup described as a message.
 *
 * The rule is now the plan's own shape: a recipient exists only on a send task, and the parse layer is
 * what decides that, not the model's willingness to leave a field empty.
 */
class PlanAnnouncementTest {

    private fun plan(text: String): AgentPlan = PlannerJson.parse(
        text,
        dev.pocketagent.llm.StopReason.EndTurn,
        PlanContext(language = "en") { },
    )

    @Test
    fun anAppTaskFromTheModelIsNeverAnnouncedAsAMessage() {
        // A recipient the model invented to satisfy the old schema. With `to` optional the plan has none, so
        // the app task says "Opening X and working through what is on screen" instead of naming a sender.
        val p = plan(
            """{"title":"Check Wi-Fi","app":"Settings","pkg":"com.android.settings",""" +
                """"to":"Wi-Fi settings screen showing the currently connected network",""" +
                """"body":"","steps":["open Settings","look at Wi-Fi"]}""",
        )
        assertFalse("an app task has no recipient", p.sendsMessage)
        assertEquals(
            "Opening Settings and working through what is on screen.",
            FixedTexts.text(TextKey.PlanReadyApp, p.app),
        )
        // And the model's invented recipient is gone from the plan entirely, so no later line can name it.
        assertEquals("", p.to)
        assertEquals("", p.body)
    }

    @Test
    fun aSendTaskKeepsItsRecipient() {
        // The other direction: a real send must still name the person it is for, or the announcement loses
        // the one fact that matters about it.
        val p = plan(
            """{"title":"Message mum","app":"M0 Inbox","pkg":"dev.pocketagent.m0target",""" +
                """"to":"妈妈","body":"我今晚七点到家","steps":["open Inbox","type","send"]}""",
        )
        assertTrue("a send task has a recipient", p.sendsMessage)
        assertEquals("妈妈", p.to)
        assertEquals(
            "Opening M0 Inbox and sending this message to “妈妈”.",
            FixedTexts.text(TextKey.PlanReady, p.app, p.to),
        )
    }

    @Test
    fun aMissingRecipientFieldIsAnAppTaskNotAFailure() {
        // The field is simply absent: a model that read the new schema and left it out must not be refused.
        val p = plan(
            """{"title":"Check Wi-Fi","app":"Settings","pkg":"com.android.settings",""" +
                """"steps":["open Settings"]}""",
        )
        assertFalse(p.sendsMessage)
        assertEquals("", p.to)
    }

    @Test
    fun aWhitespaceRecipientIsTheSameAsNone() {
        val p = plan(
            """{"title":"Check Wi-Fi","app":"Settings","pkg":"com.android.settings",""" +
                """"to":"   ","body":"  ","steps":["open Settings"]}""",
        )
        assertFalse("blank is not a recipient", p.sendsMessage)
        assertEquals("", p.to)
        assertEquals("", p.body)
    }

    @Test
    fun theSchemaStillRequiresTheFieldsATaskAlwaysHas() {
        // Optionality was only extended to `to`/`body`: a plan with no app or no steps is still unreadable.
        listOf(
            """{"app":"Settings","pkg":"p","steps":["a"]}""",
            """{"title":"t","pkg":"p","steps":["a"]}""",
            """{"title":"t","app":"a","pkg":"p","steps":[]}""",
        ).forEach { broken ->
            val threw = runCatching { plan(broken) }.exceptionOrNull()
            assertTrue("must refuse: $broken -> $threw", threw is PlannerUnavailable)
        }
    }

    @Test
    fun thePromptTellsTheModelWhereTheRecipientBelongsTo() {
        // The schema is what produced the invented recipient; it has to say that `to` is a send-only field.
        val en = ModelPrompts.plannerSystem("en")
        assertTrue(en.contains("`to` and `body` are for a task that sends a message"))
        assertTrue("and it must say what to do instead", en.contains("leave both as empty strings"))
        val zh = ModelPrompts.plannerSystem("zh")
        assertTrue(zh.contains("to / body 只有「替用户把一条消息发出去」的任务才填"))
    }
}
