package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import com.wangzan101.mika.core.uistate.SystemAction
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.DisplayBinding
import dev.pocketagent.contracts.DisplayBindings
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import dev.pocketagent.sysintent.SystemIntent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Round5ReadOnlyAndAlarmRegressionTest {

    private val now = 1_764_750_000_000L
    private val screenW = 1080
    private val screenH = 2400

    private fun fixedClock(at: () -> Long = { now }): Clock = object : Clock {
        override fun now(): Long = at()
        override fun elapsedRealtime(): Long = at()
    }

    @Test
    fun t3AndT1ReadOnlyFirstTapGateBlocksSwitchesAndSlidersWhileAllowingSettingsNavigation() = runBlocking {
        assertTrue(ReadOnlyTaskPolicy.isReadOnlyInspection("看看系统设置里的自动旋转屏幕现在是开还是关，只查看不要改"))
        assertTrue(ReadOnlyTaskPolicy.isReadOnlyInspection("查看手机设置里的字体大小现在是第几档，不要修改"))
        assertTrue(ReadOnlyTaskPolicy.isReadOnlyInspection("蓝牙现在是开还是关？"))
        assertFalse(ReadOnlyTaskPolicy.isReadOnlyInspection("把系统设置里的自动旋转屏幕打开"))
        assertFalse(ReadOnlyTaskPolicy.isReadOnlyInspection("看看自动旋转开没开，如果没开就打开"))
        assertFalse(ReadOnlyTaskPolicy.isReadOnlyInspection("把字体大小调大一档，显示大小不要改"))
        assertTrue(ReadOnlyTaskPolicy.isAutoRotateOnly("系统设置里的自动旋转是否开启？"))
        assertFalse(ReadOnlyTaskPolicy.isAutoRotateOnly("看看自动旋转开没开，如果没开就打开"))
        assertFalse(ReadOnlyTaskPolicy.isAutoRotateOnly("看看自动旋转是开还是关，并告诉我系统版本"))

        val pkg = "com.android.settings"
        val settingsScreen = Observation(
            taskId = "t3-ro",
            epoch = 1L,
            capturedAt = now,
            generation = 1L,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 15, bounds = Bounds(0, 0, screenW, screenH))),
            elements = listOf(
                Element("com.android.settings:id/search_src_text", ElementRole.EDIT_TEXT, label = "搜索设置项", value = "", hint = "搜索设置项", pkg = pkg, windowId = 15, bounds = Bounds(40, 100, 1040, 200), actionable = true, searchField = true),
                Element("path:15:0.1", ElementRole.LIST_ITEM, label = "显示和亮度", pkg = pkg, windowId = 15, bounds = Bounds(0, 240, 1080, 380), actionable = true),
                Element("path:15:0.2", ElementRole.LIST_ITEM, label = "蓝牙（已开启）", pkg = pkg, windowId = 15, bounds = Bounds(0, 390, 1080, 530), actionable = true),
                Element("path:15:0.3", ElementRole.CHECKBOX, label = "深色主题", pkg = pkg, windowId = 15, bounds = Bounds(0, 540, 1080, 680), actionable = true, checkable = true, checked = false),
                Element("path:15:0.4", ElementRole.LIST_ITEM, label = "自动旋转屏幕", pkg = pkg, windowId = 15, bounds = Bounds(0, 700, 1080, 860), actionable = true),
                Element("path:15:0.4.1", ElementRole.CHECKBOX, label = "自动旋转", pkg = pkg, windowId = 15, bounds = Bounds(900, 730, 1040, 830), actionable = false, checkable = true, checked = false),
                Element("path:15:0.5", ElementRole.LIST_ITEM, label = "WLAN", pkg = pkg, windowId = 15, bounds = Bounds(0, 880, 1080, 1040), actionable = true),
                Element("path:15:0.5.1", ElementRole.CHECKBOX, label = "WLAN 开关", pkg = pkg, windowId = 15, bounds = Bounds(880, 900, 1040, 1020), actionable = true, checkable = true, checked = true),
                Element("com.android.settings:id/seek_bar", ElementRole.OTHER, label = "默认 (2/7, 1-based)", stateDescription = "默认 (2/7, 1-based)", pkg = pkg, windowId = 15, bounds = Bounds(140, 1200, 940, 1320), actionable = true, rangeControl = true),
                Element("com.android.settings:id/smaller", ElementRole.BUTTON, label = "减小", pkg = pkg, windowId = 15, bounds = Bounds(20, 1200, 130, 1320), actionable = true),
                Element("path:15:0.6.2", ElementRole.BUTTON, label = "第 3 档", pkg = pkg, windowId = 15, bounds = Bounds(480, 1170, 560, 1205), actionable = true),
                Element("com.android.settings:id/device_name_edit", ElementRole.EDIT_TEXT, label = "设备名称", value = "Pixel", hint = "设备名称", pkg = pkg, windowId = 15, bounds = Bounds(40, 1400, 1040, 1520), actionable = true),
                Element("path:15:0", ElementRole.OTHER, label = null, pkg = pkg, windowId = 15, bounds = Bounds(0, 220, 1080, 2200), actionable = false, scrollable = true),
            ),
        )

        val prepared = mutableListOf<ActionRequest>()
        var liveObs = settingsScreen
        val engine = ApprovalEngine(
            config = EngineConfig(taskId = "t3-ro", ownPackage = "dev.pocketagent.appui.proto", targetPackage = pkg, recipientRef = "$pkg:id/title", epoch = 1L),
            observationBackend = object : ObservationBackend { override fun observe(taskId: String, epoch: Long): Observation = liveObs },
            inputBackend = object : InputBackend {
                override fun prepare(request: ActionRequest, sensitive: Boolean, policy: InputPolicy, cancelled: () -> Boolean): InputPreparationResult {
                    prepared += request
                    return InputPreparationResult.Ready(object : InputPreparation { override val description: String = request.actionId })
                }
                override fun commit(preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        liveObs = liveObs.copy(generation = liveObs.generation + 1, contentVersion = liveObs.contentVersion + 1)
                        return ActionResult(ActionStatus.COMPLETED, "ok")
                    }
                }
            },
            authenticator = object : Authenticator { override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )

        val roPort = GateScreenPort(
            engine = engine, displayId = MAIN_DISPLAY_ID, packageName = pkg, runId = "t3-ro",
            clock = { now }, observe = { liveObs }, latestStamp = { liveObs.stamp() },
            waiter = ScreenQuietWaiter(contentVersion = { null }, sleep = {}),
            readOnlyTask = true,
        )
        val snap = roPort.snapshot()
        fun aliasOf(name: String): String = snap.elements.first { it.name.startsWith(name) }.ref

        assertEquals(ReadOnlyTaskPolicy.CODE_TOGGLE_REFUSED, (roPort.tapRef(aliasOf("深色主题"), snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_TOGGLE_REFUSED, (roPort.tapXY(500, 600) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_TOGGLE_REFUSED, (roPort.doubleTapRef(aliasOf("深色主题"), snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_TOGGLE_REFUSED, (roPort.doubleTapXY(500, 600) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_TOGGLE_REFUSED, (roPort.tapRef(aliasOf("自动旋转屏幕"), snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_TOGGLE_REFUSED, (roPort.tapRef(aliasOf("自动旋转"), snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_TOGGLE_REFUSED, (roPort.tapXY(200, 780) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_TOGGLE_REFUSED, (roPort.tapRef(aliasOf("WLAN 开关"), snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_TOGGLE_REFUSED, (roPort.tapXY(960, 960) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_SLIDER_REFUSED, (roPort.tapRef(aliasOf("默认"), snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_SLIDER_REFUSED, (roPort.tapRef(aliasOf("减小"), snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_SLIDER_REFUSED, (roPort.tapRef(aliasOf("第 3 档"), snap.snapshotId) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_SLIDER_REFUSED, (roPort.swipe(300, 1260, 700, 1260, 300L) as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_MUTATION_REFUSED, (roPort.typeText(aliasOf("设备名称"), snap.snapshotId, "NewName") as MikaActionResult.Failed).reason)
        assertEquals(ReadOnlyTaskPolicy.CODE_MUTATION_REFUSED, (roPort.systemAction(SystemAction.SetAlarm(8, 30, "早会")).result as MikaActionResult.Failed).reason)
        assertEquals("Read-only gate MUST block before prepare/commit (0 dispatches)", 0, prepared.size)

        assertTrue(roPort.tapRef(aliasOf("显示和亮度"), snap.snapshotId) is MikaActionResult.Ok)
        val snap2 = roPort.snapshot()
        assertTrue(roPort.tapRef(snap2.elements.first { it.name == "蓝牙（已开启）" }.ref, snap2.snapshotId) is MikaActionResult.Ok)
        roPort.snapshot()
        assertTrue(roPort.tapXY(220, 960) is MikaActionResult.Ok)
        val snap4 = roPort.snapshot()
        val searchAlias = snap4.elements.first { it.searchField }.ref
        assertTrue(roPort.typeText(searchAlias, snap4.snapshotId, "自动旋转") is MikaActionResult.Ok)
        assertTrue(roPort.scroll(null, snap4.snapshotId, down = true) is MikaActionResult.Ok)
        assertTrue(roPort.systemAction(SystemAction.ShowAlarms).result is MikaActionResult.Ok)
        assertTrue(prepared.size >= 5)
    }

    @Test
    fun t4BothDisplaysPreserveAlarmLabelAndUnrepresentableLabelNeverDispatches() = runBlocking {
        val vd = 7
        val deskClock = "com.google.android.deskclock"
        val vdObs = Observation(
            taskId = "t4-vd", epoch = 1L, capturedAt = now, generation = 1L, displayId = vd,
            windows = listOf(Window(deskClock, WindowType.APPLICATION, windowId = 71, displayId = vd, bounds = Bounds(0, 0, screenW, screenH))),
            elements = listOf(Element("path:71:0.0", ElementRole.TEXT, label = "闹钟", pkg = deskClock, windowId = 71, bounds = Bounds(40, 100, 300, 180), displayId = vd)),
        )
        val submittedVd = mutableListOf<ActionRequest>()
        val vdEngine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t4-vd", ownPackage = "dev.pocketagent.appui.proto", targetPackage = deskClock,
                recipientRef = "$deskClock:id/title", epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-vd", "lease-vd") },
            ),
            observationBackend = object : ObservationBackend { override fun observe(taskId: String, epoch: Long): Observation = vdObs },
            inputBackend = object : InputBackend {
                override fun prepare(request: ActionRequest, sensitive: Boolean, policy: InputPolicy, cancelled: () -> Boolean): InputPreparationResult {
                    submittedVd += request
                    return InputPreparationResult.Ready(object : InputPreparation { override val description: String = "vd-sys" })
                }
                override fun commit(preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult = ActionResult(ActionStatus.COMPLETED, "vd_intent")
                }
            },
            authenticator = object : Authenticator { override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        val vdPort = GateScreenPort(engine = vdEngine, displayId = vd, packageName = deskClock, runId = "t4-vd", clock = { now }, observe = { vdObs }, latestStamp = { vdObs.stamp() })

        val labeledVd = vdPort.systemAction(SystemAction.SetAlarm(hour = 8, minute = 30, label = "早会"))
        assertTrue(labeledVd.result is MikaActionResult.Ok)
        assertTrue(labeledVd.droppedFields.isEmpty())
        val submittedAlarm = (submittedVd.single().params as ActionParams.System).intent as SystemIntent.SetAlarm
        assertEquals("早会", submittedAlarm.label)
        assertEquals(vd, submittedVd.single().target.displayId)

        val unsupportedLabel = vdPort.systemAction(SystemAction.SetAlarm(hour = 8, minute = 30, label = "早\u0000会"))
        assertEquals("alarm_label_requires_ui", (unsupportedLabel.result as MikaActionResult.Failed).reason)
        assertEquals(listOf("label"), unsupportedLabel.droppedFields)
        assertEquals(1, submittedVd.size)

        val unlabeledVd = vdPort.systemAction(SystemAction.SetAlarm(hour = 8, minute = 30, label = null))
        assertTrue(unlabeledVd.result is MikaActionResult.Ok)
        assertEquals(2, submittedVd.size)

        val mainObs = vdObs.copy(
            displayId = MAIN_DISPLAY_ID,
            windows = listOf(Window(deskClock, WindowType.APPLICATION, windowId = 71, displayId = MAIN_DISPLAY_ID, bounds = Bounds(0, 0, screenW, screenH))),
            elements = listOf(Element("path:71:0.0", ElementRole.TEXT, label = "闹钟", pkg = deskClock, windowId = 71, displayId = MAIN_DISPLAY_ID, bounds = Bounds(40, 100, 300, 180))),
        )
        val mainEngine = ApprovalEngine(
            config = EngineConfig(taskId = "t4-vd", ownPackage = "dev.pocketagent.appui.proto", targetPackage = deskClock, recipientRef = "$deskClock:id/title", epoch = 1L),
            observationBackend = object : ObservationBackend { override fun observe(taskId: String, epoch: Long): Observation = mainObs },
            inputBackend = object : InputBackend {
                override fun prepare(request: ActionRequest, sensitive: Boolean, policy: InputPolicy, cancelled: () -> Boolean): InputPreparationResult =
                    InputPreparationResult.Ready(object : InputPreparation { override val description: String = "main-sys" })
                override fun commit(preparation: InputPreparation, policy: InputPolicy, guard: () -> Boolean): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult = ActionResult(ActionStatus.COMPLETED, "intent_dispatched")
                }
            },
            authenticator = object : Authenticator { override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        var alarmReads = 0
        val waits = mutableListOf<Long>()
        val afterAlarmMs = java.time.LocalDate.parse("2026-12-04").atTime(8, 30)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val beforeAlarmMs = afterAlarmMs - 7_200_000L
        val earlierAlarmMs = afterAlarmMs - 3_600_000L
        val mainPort = GateScreenPort(
            engine = mainEngine, displayId = MAIN_DISPLAY_ID, packageName = deskClock, runId = "t4-main",
            clock = { now }, observe = { mainObs }, latestStamp = { mainObs.stamp() },
            waiter = ScreenQuietWaiter(contentVersion = { null }, sleep = { waits += it }),
            readNextAlarm = {
                alarmReads++
                when {
                    alarmReads == 1 -> beforeAlarmMs
                    waits.sum() < 2_500L -> earlierAlarmMs
                    else -> afterAlarmMs
                }
            },
        )
        val mainRes = mainPort.systemAction(SystemAction.SetAlarm(hour = 8, minute = 30, label = "早会", date = "2026-12-04"))
        assertTrue(mainRes.result is MikaActionResult.Ok)
        assertTrue(mainRes.alarmReadable)
        assertEquals(beforeAlarmMs, mainRes.nextAlarmBefore)
        assertEquals(afterAlarmMs, mainRes.nextAlarmAfter)
        assertEquals(listOf(250L, 500L, 1_000L, 1_150L), waits)
        assertTrue(waits.sum() < 3_000L)

        val repoRoot = generateSequence(File(System.getProperty("user.dir") ?: ".").canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "m0c-lib/src/main/AndroidManifest.xml").isFile }
        assertNotNull("could not locate repo root from user.dir", repoRoot)
        for (rel in listOf("m0c-lib/src/main/AndroidManifest.xml", "appui/src/main/AndroidManifest.xml")) {
            val xml = File(repoRoot!!, rel).readText()
            assertTrue("$rel must declare SET_ALARM permission", xml.contains("com.android.alarm.permission.SET_ALARM"))
            assertTrue("$rel must declare SET_ALARM query", xml.contains("android.intent.action.SET_ALARM"))
            assertTrue("$rel must declare SHOW_ALARMS query", xml.contains("android.intent.action.SHOW_ALARMS"))
            assertTrue("$rel must declare SET_TIMER query", xml.contains("android.intent.action.SET_TIMER"))
        }
    }
}
