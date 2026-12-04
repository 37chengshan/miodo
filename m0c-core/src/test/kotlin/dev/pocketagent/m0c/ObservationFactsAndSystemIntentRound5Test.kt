package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.sysintent.IntentCommand
import dev.pocketagent.sysintent.SystemIntent
import dev.pocketagent.sysintent.SystemIntents
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Round 5 (`miodo-p0-fix5b`) unit regressions in `m0c-core`:
 * 1. Exact `dev.pocketagent.benchchat` (`ChatActivity.java`) pixel layout on a 2.75x density `1080x2400` emulator
 *    (`statusBar ≈ 66`, `back` at `dp(36..80)`, `"爸"` at `dp(45..71)`, non-scrollable dropped `ScrollView`, first
 *    chat bubble at `dp(110)` = `y=302` inside the old `0.14 * 2400 = 336` band): `ObservationFacts.recipient`
 *    resolves `"爸"` instead of failing closed as `null` (`effect_unobservable`).
 * 2. Dual-header / chat-list screens in WeChat still fail closed (`recipient == null`), and top-bar search screens
 *    never mistake a search caption for a chat recipient.
 * 3. `SystemIntents.invalid` validates ISO `targetDate` (`YYYY-MM-DD`) and rejects `targetDate` + `days` conflicts,
 *    while `IntentCommand.forDisplay` carries alarm labels without putting raw label text into the shell source.
 */
class ObservationFactsAndSystemIntentRound5Test {

    @Test
    fun benchChatEmulatorGeometryResolvesDadRecipientAboveFirstBubble() {
        // Red before: first chat bubble at y=302 (< 0.14 * 2400 = 336) entered topBandTitleCandidates alongside
        // "爸" (y=190..261), causing singleOrNull() == null -> effect_unobservable on every Send tap in benchchat.
        val pkg = "dev.pocketagent.benchchat"
        val obs = Observation(
            taskId = "t5-bench",
            epoch = 1L,
            capturedAt = 1_700_000_000_000L,
            generation = 3L,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 21, bounds = Bounds(0, 0, 1080, 2400))),
            elements = listOf(
                Element(
                    ref = "path:21:0.0",
                    role = ElementRole.OTHER,
                    label = "返回",
                    pkg = pkg,
                    windowId = 21,
                    bounds = Bounds(22, 165, 143, 286),
                    actionable = true,
                ),
                Element(
                    ref = "path:21:0.1",
                    role = ElementRole.TEXT,
                    label = "爸",
                    pkg = pkg,
                    windowId = 21,
                    bounds = Bounds(143, 190, 1036, 261),
                ),
                Element(
                    ref = "path:21:1.0.0",
                    role = ElementRole.TEXT,
                    label = "爸：最近工作忙不忙，注意身体",
                    pkg = pkg,
                    windowId = 21,
                    bounds = Bounds(44, 302, 740, 396),
                ),
                Element(
                    ref = "path:21:1.0.1",
                    role = ElementRole.TEXT,
                    label = "爸：周末回不回来吃饭？",
                    pkg = pkg,
                    windowId = 21,
                    bounds = Bounds(44, 418, 660, 512),
                ),
                Element(
                    ref = "path:21:2.0",
                    role = ElementRole.EDIT_TEXT,
                    label = "爸，我挺好的，周末回家吃饭",
                    value = "爸，我挺好的，周末回家吃饭",
                    hint = "输入消息",
                    pkg = pkg,
                    windowId = 21,
                    bounds = Bounds(33, 2170, 860, 2295),
                    actionable = true,
                    focused = true,
                ),
                Element(
                    ref = "path:21:2.1",
                    role = ElementRole.OTHER,
                    label = "发送",
                    pkg = pkg,
                    windowId = 21,
                    bounds = Bounds(882, 2170, 1047, 2295),
                    actionable = true,
                ),
            ),
        )

        assertEquals("爸", ObservationFacts.recipient(obs, pkg, "$pkg:id/title"))
        assertEquals("path:21:0.1", ObservationFacts.resolvedRecipientRef(obs, pkg, "$pkg:id/title"))
        assertEquals("爸，我挺好的，周末回家吃饭", ObservationFacts.body(obs, pkg))
    }

    @Test
    fun ambiguousDualHeaderAndTopSearchScreensFailClosedForRecipient() {
        val pkg = "com.tencent.mm"
        val dualHeader = Observation(
            taskId = "wx-dual",
            epoch = 1L,
            capturedAt = 1_700_000_000_000L,
            generation = 1L,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 31, bounds = Bounds(0, 0, 1080, 2400))),
            elements = listOf(
                Element("com.tencent.mm:id/up", ElementRole.BUTTON, label = "返回", pkg = pkg, windowId = 31, bounds = Bounds(16, 96, 120, 220), actionable = true),
                Element("com.tencent.mm:id/t1", ElementRole.TEXT, label = "爸", pkg = pkg, windowId = 31, bounds = Bounds(220, 108, 860, 168)),
                Element("com.tencent.mm:id/t2", ElementRole.TEXT, label = "家庭群", pkg = pkg, windowId = 31, bounds = Bounds(220, 170, 860, 214)),
                Element("path:31:2.0", ElementRole.EDIT_TEXT, pkg = pkg, windowId = 31, bounds = Bounds(40, 2150, 900, 2250)),
            ),
        )
        assertNull(ObservationFacts.recipient(dualHeader, pkg, "ocr:title"))
        // Either no candidate (the stricter geometry) or both candidates is a fail-closed answer; one is the bug.
        assertTrue(
            ObservationFacts.topBandTitleCandidates(dualHeader, pkg).size != 1,
            "ambiguous dual header must never resolve exactly one title",
        )

        // Top search-bar page must not mistake a search header text for a chat recipient, and body() must pick the
        // bottom composer rather than a top search field when both exist.
        val searchScreen = Observation(
            taskId = "search-top",
            epoch = 1L,
            capturedAt = 1_700_000_000_000L,
            generation = 1L,
            windows = listOf(Window("com.example.chat", WindowType.APPLICATION, windowId = 41, bounds = Bounds(0, 0, 1080, 2400))),
            elements = listOf(
                Element("path:41:0.0", ElementRole.BUTTON, label = "返回", pkg = "com.example.chat", windowId = 41, bounds = Bounds(20, 90, 120, 190), actionable = true),
                Element("path:41:0.1", ElementRole.EDIT_TEXT, label = "搜索联系人", value = "爸", pkg = "com.example.chat", windowId = 41, bounds = Bounds(140, 95, 900, 185), actionable = true, searchField = true),
                Element("path:41:0.2", ElementRole.TEXT, label = "联系人搜索", pkg = "com.example.chat", windowId = 41, bounds = Bounds(200, 110, 700, 170)),
            ),
        )
        assertNull(ObservationFacts.recipient(searchScreen, "com.example.chat", "com.example.chat:id/title"))
        assertNull(ObservationFacts.body(searchScreen, "com.example.chat"))
    }

    @Test
    fun systemIntentValidatesTargetDateAndVirtualDisplayKeepsZeroShellTextSplicing() {
        assertNull(
            SystemIntents.invalid(
                SystemIntent.SetAlarm(hour = 8, minute = 30, label = "早会", targetDate = "2026-12-04"),
            ),
        )
        assertEquals(
            "alarm_date",
            SystemIntents.invalid(
                SystemIntent.SetAlarm(hour = 8, minute = 30, targetDate = "2026/12/04"),
            )?.wire,
        )
        assertEquals(
            "alarm_date_with_days",
            SystemIntents.invalid(
                SystemIntent.SetAlarm(hour = 8, minute = 30, days = listOf(2), targetDate = "2026-12-04"),
            )?.wire,
        )

        val cmd = IntentCommand.forDisplay(
            intent = SystemIntent.SetAlarm(hour = 8, minute = 30, label = "早会; rm -rf /", targetDate = "2026-12-04"),
            displayId = 7,
            ownPackage = "dev.pocketagent.appui.proto",
        )
        assertNotNull(cmd)
        assertEquals(emptyList<String>(), cmd!!.droppedText)
        // "rm" alone matches the literal "alarm" in the action/extras; the injection marker is the whole shell word.
        assertFalse(cmd!!.command.contains("早会") || cmd.command.contains("rm -rf"), "shell command must never splice user/model label text")
    }

    @Test
    fun explicitAlarmDateIsRecheckedAgainstLocalTimeAtDispatch() {
        val alarm = SystemIntent.SetAlarm(hour = 8, minute = 30, targetDate = "2026-12-04")
        val evening = java.time.ZonedDateTime.parse("2026-12-03T17:00:00+08:00[Asia/Shanghai]")
        assertNull(SystemIntents.alarmDateRefusal(alarm, evening))
        assertEquals("alarm_date_requires_ui", SystemIntents.alarmDateRefusal(alarm, evening.minusHours(12))?.wire)
        assertEquals("alarm_time_in_past", SystemIntents.alarmDateRefusal(alarm, evening.plusHours(16))?.wire)
        val dst = java.time.ZonedDateTime.parse("2026-03-07T22:00:00-05:00[America/New_York]")
        assertEquals("alarm_date_requires_ui", SystemIntents.alarmDateRefusal(
            alarm.copy(hour = 2, targetDate = "2026-03-08"), dst,
        )?.wire)
    }

    @Test
    fun integralSliderExposesOneBasedLevelAndRejectsFractionalValues() {
        val range = dev.pocketagent.contracts.DiscreteRange.fromPlatform(2f, 6f, 4f)!!
        assertEquals(3L, range.level)
        assertEquals(5L, range.levels)
        assertNull(dev.pocketagent.contracts.DiscreteRange.fromPlatform(0f, 1f, 0.45f))
        assertNull(dev.pocketagent.contracts.DiscreteRange.fromPlatform(0f, 10f, 11f))
    }
}
