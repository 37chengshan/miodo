package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.action.ApprovalSettings
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.SystemAction
import com.wangzan101.mika.core.uistate.SystemActionResult
import dev.pocketagent.agent.mika.capabilities.MikaSystemActions
import dev.pocketagent.agent.mika.capabilities.SystemActionScreenPort
import dev.pocketagent.sysintent.SystemIntent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking

/**
 * Lane C1: the Mika system-action tools must be backed by a real port and a real intent mapping.
 *
 * The defect: `GateScreenPort.supportsSystemActions` is false, so `PhoneCapability` never offers `phone_set_alarm`,
 * `phone_set_timer`, `phone_show_alarms` or `phone_add_calendar_event`; there is no adapter from Mika's
 * `SystemAction` to the host's `SystemIntent` either. This test drives the tools through the real Mika dispatcher,
 * a real loop and a scripted model, and asserts on the tool result the model actually receives — not on a
 * hand-built object.
 */
class MikaSystemActionsTest {
    @Test fun aVirtualCalendarShortcutIsRefusedBeforeItCanOpenTheOwnersScreen() = runBlocking {
        val w = world()
        val before = w.engine.journalEvents.size
        val result = port(w).systemAction(SystemAction.AddCalendarEvent(
            title = "Calendar test", beginMs = 1_800_000_000_000L, endMs = 1_800_003_600_000L,
        ))
        assertTrue(result.result is ActionResult.Failed)
        assertEquals("system_intent_requires_main_display", (result.result as ActionResult.Failed).reason)
        assertEquals(before, w.engine.journalEvents.size)
    }

    private val display = 7

    private class Script(private val turns: List<ModelReply>) : ChatModel {
        val requests = mutableListOf<List<Message>>()
        private var at = 0

        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            requests += messages
            return turns[at].also { at++ }
        }
    }

    private fun reply(vararg parts: Part) = ModelReply(parts = parts.toList(), stopReason = StopReason.ToolUse, usage = null)

    private fun text(value: String) = ModelReply(parts = listOf(Part.Text(value)), stopReason = StopReason.EndTurn, usage = null)

    private fun call(id: String, name: String, args: String) = Part.ToolCall(id = id, name = name, argsJson = args)

    private fun world() = MikaCardLedgerTest().world()

    private fun port(world: MikaCardLedgerTest.World): GateScreenPort = GateScreenPort(
        engine = world.engine,
        displayId = display,
        packageName = "com.jingdong.app.mall",
        runId = "run-sys",
        clock = { world.wall },
        observe = { world.current!! },
        latestStamp = { null },
        launchApp = { _, _ -> false },
    )

    /** The paired tool result the model saw for [callId], in the request that followed it. */
    private fun result(model: Script, callId: String): JsonObject =
        model.requests
            .flatMap { messages -> messages.flatMap { it.parts } }
            .filterIsInstance<Part.ToolResult>()
            .first { it.callId == callId }
            .content
            .let { Json.parseToJsonElement(it).jsonObject }

    @Test
    fun aTimerKeepsItsLengthAndLabelAndAPhoneRefusalIsNotRetried() = runBlocking {
        var dispatched: SystemIntent? = null
        val actions = MikaSystemActions { intent ->
            dispatched = intent
            SystemActionResult(result = ActionResult.Failed("no_handler", "No clock app takes timers."))
        }
        val result = actions.run(SystemAction.SetTimer(seconds = 90, label = "泡茶"))
        assertEquals("the timer fields survive the mapping", SystemIntent.SetTimer(seconds = 90, label = "泡茶"), dispatched)
        assertEquals("the host's refusal code is the answer", "no_handler", (result.result as ActionResult.Failed).reason)
        assertTrue("nothing about that refusal was upgraded", result.result is ActionResult.Failed)
    }

    @Test
    fun theDecoratorIsWhatMakesTheSystemToolsOffered() {
        val world = world()
        val bare = port(world)
        // MSP V-28 gave GateScreenPort its own gated systemAction; the decorator must still advertise and back them.
        val adapter = MikaSystemActions { intent -> SystemActionResult(ActionResult.Failed("not_in_this_test")) }
        val decorated = SystemActionScreenPort(bare, adapter)
        assertTrue("the decorator advertises the tools it can now back", decorated.supportsSystemActions)
        val offered = toolDispatcher(decorated).offeredNow().map { it.name }
        assertTrue(
            "phone_add_calendar_event is an entry tool and must be visible once backed; offered=$offered",
            "phone_add_calendar_event" in offered,
        )
    }

    @Test
    fun aSetAlarmGoesThroughTheIntentMappingAndItsRealCheck() = runBlocking {
        val world = world()
        var dispatched: SystemIntent? = null
        val at = ZonedDateTime.now().plusMinutes(10)
        val nextAlarm = at.withSecond(0).withNano(0).toInstant().toEpochMilli()
        val actions = MikaSystemActions { intent ->
            dispatched = intent
            SystemActionResult(
                result = ActionResult.Ok(changed = true),
                handledBy = "com.android.deskclock",
                nextAlarmAfter = nextAlarm,
                alarmReadable = true,
            )
        }
        val decorated = SystemActionScreenPort(port(world), actions)
        val model = Script(
            listOf(
                reply(call("launch", "phone_launch_app", """{"package":"com.android.deskclock"}""")),
                reply(call("alarm", "phone_set_alarm", """{"hour":${at.hour},"minute":${at.minute},"label":"晨练"}""")),
                text("闹钟设好了"),
            ),
        )
        AgentLoop(model, toolDispatcher(decorated), "BASE", maxSteps = 6, approvals = ApprovalSettings { true })
            .run("明天早上七点半叫我")

        val intent = dispatched
        assertEquals(
            "Mika's action becomes the host's own intent, with every field",
            SystemIntent.SetAlarm(hour = at.hour, minute = at.minute, label = "晨练"),
            intent,
        )
        val seen = result(model, "alarm")
        assertEquals("the tool reports the real success", true, seen["ok"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(
            "and the system's next alarm is what confirms it, not 'intent accepted'",
            "verified", seen["check"]?.jsonPrimitive?.content,
        )
        assertEquals("the handler is named", "com.android.deskclock", seen["handledBy"]?.jsonPrimitive?.content)
    }

    @Test
    fun aCalendarEditorOnTheOwnerScreenIsNotSuccess() = runBlocking {
        val world = world()
        var dispatched: SystemIntent? = null
        val actions = MikaSystemActions { intent ->
            dispatched = intent
            SystemActionResult(
                result = ActionResult.Ok(changed = true),
                handledBy = "com.google.android.calendar",
                // The old host path opened the composer on the owner's display and called that done.
                showing = false,
            )
        }
        val decorated = SystemActionScreenPort(port(world), actions)
        val model = Script(
            listOf(
                reply(call("launch", "phone_launch_app", """{"package":"com.google.android.calendar"}""")),
                reply(call("event", "phone_add_calendar_event", """{"title":"站会","start":"2026-12-01T09:30"}""")),
                text("日程页已打开"),
            ),
        )
        AgentLoop(model, toolDispatcher(decorated), "BASE", maxSteps = 6, approvals = ApprovalSettings { true })
            .run("加一个站会日程")

        val intent = dispatched
        assertTrue("the adapter still asks the host for an AddEvent", intent is SystemIntent.AddEvent)
        assertEquals("站会", (intent as SystemIntent.AddEvent).title)
        val seen = result(model, "event")
        assertEquals("the tool result is not ok", false, seen["ok"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(
            "and the code says where the editor landed instead of claiming the event exists",
            "calendar_not_on_task_display", seen["error"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun aShowAlarmsIntentWithoutTheListOnTheTaskDisplayIsNotSuccess() = runBlocking {
        val world = world()
        val actions = MikaSystemActions {
            SystemActionResult(result = ActionResult.Ok(changed = true), handledBy = "com.android.deskclock", showing = false)
        }
        val decorated = SystemActionScreenPort(port(world), actions)
        val model = Script(
            listOf(
                reply(call("launch", "phone_launch_app", """{"package":"com.android.deskclock"}""")),
                reply(call("list", "phone_show_alarms", """{}""")),
                text("已打开"),
            ),
        )
        AgentLoop(model, toolDispatcher(decorated), "BASE", maxSteps = 6, approvals = ApprovalSettings { true })
            .run("看看我的闹钟")
        val seen = result(model, "list")
        assertEquals(false, seen["ok"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("alarm_list_not_shown", seen["error"]?.jsonPrimitive?.content)
    }
}
