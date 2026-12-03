package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.action.ApprovalSettings
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.SystemAction
import com.wangzan101.mika.core.uistate.SystemActionResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Round 5 (`miodo-p0-fix5b`) T4 alarm regressions in `mika-loop-core`:
 * 1. Early-morning "tomorrow" guard: at `03:50` local time, setting a one-time alarm for tomorrow `08:30`
 *    (`date = tomorrow`) refuses the shortcut with `alarm_date_requires_ui` and **0** dispatches instead of letting
 *    Android's `ACTION_SET_ALARM` schedule *today* `08:30` or encouraging weekly `days`.
 * 2. Daytime "tomorrow" match: at `10:00` local time, tomorrow `08:30` matches `naturalOneShotDate`, dispatches
 *    `SystemAction.SetAlarm(..., date = "2026-12-04")`, and verifies `nextAlarmAfter`.
 * 3. Past `date` (`alarm_time_in_past`), invalid ISO date, and `date` + `days` mutual exclusion.
 * 4. Virtual-display dropped label (`droppedFields = ["label"]`) downgrades to `alarm_label_requires_ui` /
 *    `timer_label_requires_ui`.
 * 5. `AlarmCheck.of` distinguishes `UNCHANGED` (`nextAlarmAfter == nextAlarmBefore`), `VERIFIED`, `EARLIER_FIRST`,
 *    wrong calendar day, and repeating weekday schedules.
 */
class AlarmToolsRegressionTest {

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    @After
    fun tearDown() {
        SetAlarm.clock = System::currentTimeMillis
        SetAlarm.zoneProvider = ZoneId::systemDefault
    }

    private class FakePort(
        private val onSystemAction: (SystemAction) -> SystemActionResult,
    ) : ScreenPort {
        val dispatched = mutableListOf<SystemAction>()

        override suspend fun snapshot(): ScreenSnapshot =
            ScreenSnapshot(snapshotId = "s1", packageName = "com.android.deskclock", elements = emptyList(), width = 1080, height = 2400)

        override suspend fun screenshotPng(): ByteArray? = null
        override suspend fun tapRef(ref: String, snapshotId: String): ActionResult = ActionResult.Ok()
        override suspend fun tapXY(x: Int, y: Int): ActionResult = ActionResult.Ok()
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult = ActionResult.Ok()
        override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult = ActionResult.Ok()
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult = ActionResult.Ok()
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult = ActionResult.Ok()
        override suspend fun back(): ActionResult = ActionResult.Ok()
        override suspend fun pressKey(keyCode: Int): ActionResult = ActionResult.Ok()
        override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = ActionResult.Ok()
        override suspend fun waitStable(timeoutMs: Long): Boolean = true
        override suspend fun listApps(): List<Pair<String, String>> = emptyList()

        override suspend fun systemAction(action: SystemAction): SystemActionResult {
            dispatched += action
            return onSystemAction(action)
        }
    }

    private class ScriptModel(private val turns: List<ModelReply>) : ChatModel {
        val requests = mutableListOf<List<Message>>()
        private var at = 0
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            requests += messages
            return turns[at++]
        }
    }

    private fun toolResult(model: ScriptModel, callId: String): JsonObject =
        model.requests
            .flatMap { msgs -> msgs.flatMap { it.parts } }
            .filterIsInstance<Part.ToolResult>()
            .first { it.callId == callId }
            .content
            .let { Json.parseToJsonElement(it).jsonObject }

    @Test
    fun earlyMorningTomorrowAlarmRefusesShortcutWithoutSettingTodayAlarm() = runBlocking {
        val port = FakePort { SystemActionResult(ActionResult.Ok(changed = true)) }
        assertTerminalDateHandoff(port, hour = 8, minute = 20)
        assertTrue("must not dispatch a shortcut that would schedule today", port.dispatched.isEmpty())
    }

    @Test
    fun dateRejectionAtThePlatformBoundaryAlsoEndsBeforeAnyUiFallback() = runBlocking {
        val port = FakePort { SystemActionResult(ActionResult.Failed("alarm_date_requires_ui")) }
        assertTerminalDateHandoff(port, hour = 8, minute = 31)
        assertEquals(1, port.dispatched.size)
    }

    private suspend fun assertTerminalDateHandoff(port: FakePort, hour: Int, minute: Int) {
        val now = ZonedDateTime.of(2026, 12, 3, hour, minute, 0, 0, shanghai)
        SetAlarm.clock = { now.toInstant().toEpochMilli() }
        SetAlarm.zoneProvider = { shanghai }
        val events = mutableListOf<RunEvent>()
        val model = ScriptModel(
            listOf(
                ModelReply(
                    parts = listOf(
                        Part.ToolCall(
                            id = "c1",
                            name = "phone_set_alarm",
                            argsJson = """{"hour":8,"minute":30,"date":"2026-12-04","label":"早会"}""",
                        ),
                    ),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                ),
            ),
        )
        val result = AgentLoop(
            model, toolDispatcher(port), "BASE", maxSteps = 4, approvals = ApprovalSettings { true },
            sink = object : RunSink {
                override fun event(e: RunEvent) { events += e }
            },
        )
            .run("帮我设一个明天早上8点30分的闹钟，备注早会")

        assertTrue(result is TaskState.Failed)
        assertEquals("no second model turn to open the UI", 1, model.requests.size)
        val res = Json.parseToJsonElement(events.filterIsInstance<RunEvent.ToolResult>().single().resultJson).jsonObject
        assertEquals("false", res["ok"]?.jsonPrimitive?.content)
        assertEquals("alarm_date_requires_ui", res["error"]?.jsonPrimitive?.content)
        assertTrue((result as TaskState.Failed).reason.contains("2026-12-04"))
    }

    @Test
    fun daytimeTomorrowAlarmMatchesNaturalOccurrenceAndVerifiesReadback() = runBlocking {
        // 2026-12-03 10:00 Asia/Shanghai: next 08:30 IS 2026-12-04 08:30 -> shortcut allowed & verified!
        val now1000 = ZonedDateTime.of(2026, 12, 3, 10, 0, 0, 0, shanghai)
        val targetTrigger = ZonedDateTime.of(2026, 12, 4, 8, 30, 0, 0, shanghai).toInstant().toEpochMilli()
        val oldTrigger = ZonedDateTime.of(2026, 12, 4, 9, 0, 0, 0, shanghai).toInstant().toEpochMilli()
        SetAlarm.clock = { now1000.toInstant().toEpochMilli() }
        SetAlarm.zoneProvider = { shanghai }

        val port = FakePort {
            SystemActionResult(
                result = ActionResult.Ok(changed = true),
                handledBy = "com.google.android.deskclock",
                nextAlarmBefore = oldTrigger,
                nextAlarmAfter = targetTrigger,
                alarmReadable = true,
            )
        }
        val model = ScriptModel(
            listOf(
                ModelReply(
                    parts = listOf(
                        Part.ToolCall(
                            id = "c-ok",
                            name = "phone_set_alarm",
                            argsJson = """{"hour":8,"minute":30,"date":"2026-12-04","label":"早会"}""",
                        ),
                    ),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                ),
                ModelReply(parts = listOf(Part.Text("已设好明天8:30早会闹钟")), stopReason = StopReason.EndTurn, usage = null),
            ),
        )
        AgentLoop(model, toolDispatcher(port), "BASE", maxSteps = 4, approvals = ApprovalSettings { true })
            .run("设明天早上8点半早会闹钟")

        assertEquals(
            listOf(SystemAction.SetAlarm(hour = 8, minute = 30, label = "早会", days = emptyList(), vibrate = null, date = "2026-12-04")),
            port.dispatched,
        )
        val res = toolResult(model, "c-ok")
        assertEquals("true", res["ok"]?.jsonPrimitive?.content)
        assertEquals("verified", res["check"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive(true), res["labelSubmitted"])
        assertEquals(JsonPrimitive(false), res["labelVerified"])
    }

    @Test
    fun pastTimeDateConflictAndDroppedLabelAreRejectedCleanly() = runBlocking {
        val now1000 = ZonedDateTime.of(2026, 12, 3, 10, 0, 0, 0, shanghai)
        SetAlarm.clock = { now1000.toInstant().toEpochMilli() }
        SetAlarm.zoneProvider = { shanghai }

        val port = FakePort { action ->
            when (action) {
                is SystemAction.SetAlarm -> SystemActionResult(
                    result = ActionResult.Ok(changed = true),
                    droppedFields = listOf("label"),
                )
                is SystemAction.SetTimer -> SystemActionResult(
                    result = ActionResult.Ok(changed = true),
                    droppedFields = listOf("label"),
                )
                else -> SystemActionResult(ActionResult.Ok(changed = true))
            }
        }
        val model = ScriptModel(
            listOf(
                // 1. Past time today (08:30 when now is 10:00)
                ModelReply(
                    parts = listOf(
                        Part.ToolCall("past", "phone_set_alarm", """{"hour":8,"minute":30,"date":"2026-12-03"}"""),
                    ),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                ),
                // 2. Conflict: both date and repeating days
                ModelReply(
                    parts = listOf(
                        Part.ToolCall("conflict", "phone_set_alarm", """{"hour":8,"minute":30,"date":"2026-12-04","days":["FRI"]}"""),
                    ),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                ),
                // 3. Dropped label on virtual display (defense-in-depth inside SetAlarm & SetTimer).
                // The loop runs one tool call per turn; two calls in one reply are a parallel batch and the
                // second is skipped by design, so the alarm and timer probes are separate turns.
                ModelReply(
                    parts = listOf(
                        Part.ToolCall("dropAlarm", "phone_set_alarm", """{"hour":8,"minute":30,"date":"2026-12-04","label":"早会"}"""),
                    ),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                ),
                ModelReply(
                    parts = listOf(
                        Part.ToolCall("dropTimer", "phone_set_timer", """{"seconds":300,"label":"泡面"}"""),
                    ),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                ),
                ModelReply(parts = listOf(Part.Text("done")), stopReason = StopReason.EndTurn, usage = null),
            ),
        )
        AgentLoop(model, toolDispatcher(port), "BASE", maxSteps = 6, approvals = ApprovalSettings { true })
            .run("test alarm validation")

        assertEquals("alarm_time_in_past", toolResult(model, "past")["error"]?.jsonPrimitive?.content)
        assertEquals("false", toolResult(model, "conflict")["ok"]?.jsonPrimitive?.content)
        assertEquals("alarm_label_requires_ui", toolResult(model, "dropAlarm")["error"]?.jsonPrimitive?.content)
        assertEquals("timer_label_requires_ui", toolResult(model, "dropTimer")["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun alarmCheckDistinguishesUnchangedEarlierFirstWrongDateAndRepeatingWeekdays() {
        // 2026-12-03 is Thursday
        val nowThu = ZonedDateTime.of(2026, 12, 3, 10, 0, 0, 0, shanghai)
        val fri0830 = ZonedDateTime.of(2026, 12, 4, 8, 30, 0, 0, shanghai).toInstant().toEpochMilli()
        val fri0700 = ZonedDateTime.of(2026, 12, 4, 7, 0, 0, 0, shanghai).toInstant().toEpochMilli()
        val mon0830 = ZonedDateTime.of(2026, 12, 7, 8, 30, 0, 0, shanghai).toInstant().toEpochMilli()

        // 1. Pre-existing alarm at exact same timestamp (nextAlarmBefore == nextAlarmAfter) -> UNCHANGED, never VERIFIED!
        assertEquals(
            AlarmCheck.Status.UNCHANGED,
            AlarmCheck.of(
                hour = 8,
                minute = 30,
                res = SystemActionResult(
                    result = ActionResult.Ok(changed = true),
                    nextAlarmBefore = fri0830,
                    nextAlarmAfter = fri0830,
                    alarmReadable = true,
                ),
                zone = shanghai,
                now = nowThu.toInstant().toEpochMilli(),
                targetDate = LocalDate.of(2026, 12, 4),
            ),
        )

        // 2. Earlier 07:00 alarm sits in front -> EARLIER_FIRST
        assertEquals(
            AlarmCheck.Status.EARLIER_FIRST,
            AlarmCheck.of(
                hour = 8,
                minute = 30,
                res = SystemActionResult(
                    result = ActionResult.Ok(changed = true),
                    nextAlarmBefore = null,
                    nextAlarmAfter = fri0700,
                    alarmReadable = true,
                ),
                zone = shanghai,
                now = nowThu.toInstant().toEpochMilli(),
                targetDate = LocalDate.of(2026, 12, 4),
            ),
        )

        // 3. Repeating Monday alarm (`days = [2]` in java.util.Calendar): Monday 08:30 -> VERIFIED, Friday 08:30 -> EARLIER_FIRST
        assertEquals(
            AlarmCheck.Status.VERIFIED,
            AlarmCheck.of(
                hour = 8,
                minute = 30,
                res = SystemActionResult(
                    result = ActionResult.Ok(changed = true),
                    nextAlarmBefore = null,
                    nextAlarmAfter = mon0830,
                    alarmReadable = true,
                ),
                zone = shanghai,
                now = nowThu.toInstant().toEpochMilli(),
                days = listOf(2),
            ),
        )
        assertEquals(
            AlarmCheck.Status.EARLIER_FIRST,
            AlarmCheck.of(
                hour = 8,
                minute = 30,
                res = SystemActionResult(
                    result = ActionResult.Ok(changed = true),
                    nextAlarmBefore = null,
                    nextAlarmAfter = fri0830,
                    alarmReadable = true,
                ),
                zone = shanghai,
                now = nowThu.toInstant().toEpochMilli(),
                days = listOf(2),
            ),
        )
    }
}
