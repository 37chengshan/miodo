package dev.pocketagent.m0c

import dev.pocketagent.sysintent.IntentCommand
import dev.pocketagent.sysintent.SettingsPage
import dev.pocketagent.sysintent.SystemIntent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * FIX3: an intent on a virtual display goes through the shell, and nothing a model wrote reaches the command.
 *
 * A launch onto another display cannot come from this process — `setLaunchDisplayId` throws and `am start` from here
 * is refused — so the lease's shell is the only channel. That makes the command string a place where a model-supplied
 * label would be arbitrary command execution as the shell user, which is what the injection cases below are about.
 */
class IntentCommandTest {

    @Test
    fun anAlarmCarriesItsNumbersAndNOBODYsText() {
        val cmd = IntentCommand.forDisplay(
            SystemIntent.SetAlarm(hour = 7, minute = 30, label = "晨跑", vibrate = true),
            displayId = 33,
        )!!
        val line = cmd.command
        assertTrue(line.startsWith("am start --display 33"), line)
        assertTrue(line.contains("-a android.intent.action.SET_ALARM"), line)
        assertTrue(line.contains("--ei android.intent.extra.alarm.HOUR 7"), line)
        assertTrue(line.contains("--ei android.intent.extra.alarm.MINUTES 30"), line)
        assertTrue(line.contains("--ez android.intent.extra.alarm.SKIP_UI true"), line)
        assertTrue(line.contains("--ez android.intent.extra.alarm.VIBRATE true"), line)
        // The label is model text, so it is not in the command — and the caller is told it was dropped.
        assertFalse(line.contains("晨跑"), "a model-written label must never reach the shell: $line")
        assertEquals(listOf("label"), cmd.droppedText)
    }

    @Test
    fun aShellMetacharacterLabelCannotExecuteAnything() {
        // The case that makes this a security question rather than a formatting one. If any of these reached the
        // command line, the shell would run them as the shell user.
        val hostile = listOf(
            "x'; rm -rf /data/local/tmp/pa-helper.jar; '",
            "x; reboot",
            "x\$(id)",
            "x`id`",
            "x\nrm -rf /sdcard",
            "x && am force-stop com.tencent.mm",
        )
        hostile.forEach { label ->
            val cmd = IntentCommand.forDisplay(
                SystemIntent.SetAlarm(hour = 7, minute = 30, label = label),
                displayId = 33,
            )!!
            val line = cmd.command
            listOf(";", "&&", "\$(", "`", "\n").forEach { meta ->
                assertFalse(line.contains(meta), "a hostile label put $meta into the command: $line")
            }
            assertEquals(listOf("label"), cmd.droppedText, "the drop must be reported for: $label")
        }
    }

    @Test
    fun aTimerDropsItsLabelTheSameWay() {
        val cmd = IntentCommand.forDisplay(SystemIntent.SetTimer(seconds = 300, label = "泡茶"), displayId = 33)!!
        assertTrue(cmd.command.contains("--ei android.intent.extra.alarm.LENGTH 300"), cmd.command)
        assertFalse(cmd.command.contains("泡茶"))
        assertEquals(listOf("label"), cmd.droppedText)
    }

    @Test
    fun theDayListIsNumbersNotNames() {
        // `--eial` takes comma-separated ints; a day name would be a text argument in the same command.
        val cmd = IntentCommand.forDisplay(
            SystemIntent.SetAlarm(hour = 7, minute = 0, days = listOf(2, 3, 4)),
            displayId = 33,
        )!!
        assertTrue(cmd.command.contains("--eial android.intent.extra.alarm.DAYS 2,3,4"), cmd.command)
    }

    @Test
    fun anOutOfRangeValueIsClampedRatherThanSent() {
        // Defensive: the parser already rejects these, but a command line is not the place to trust that.
        val cmd = IntentCommand.forDisplay(SystemIntent.SetAlarm(hour = 99, minute = 99), displayId = 33)!!
        assertTrue(cmd.command.contains("HOUR 23"), cmd.command)
        assertTrue(cmd.command.contains("MINUTES 59"), cmd.command)
    }

    @Test
    fun aSettingsPageUsesAConstantActionAndOnlyAppDetailsNeedsData() {
        val wifi = IntentCommand.forDisplay(SystemIntent.OpenSettings(SettingsPage.WIFI), displayId = 33)!!
        assertEquals("am start --display 33 -a android.settings.WIFI_SETTINGS", wifi.command)

        val details = IntentCommand.forDisplay(
            SystemIntent.OpenSettings(SettingsPage.APP_DETAILS),
            displayId = 33,
            ownPackage = "dev.pocketagent.appui.proto",
        )!!
        assertTrue(details.command.contains("-d package:dev.pocketagent.appui.proto"), details.command)
    }

    @Test
    fun ourOwnPackageNameIsSanitisedBeforeItReachesTheCommand() {
        // Not model input, but a command line is the wrong place to rely on that.
        val cmd = IntentCommand.forDisplay(
            SystemIntent.OpenSettings(SettingsPage.APP_DETAILS),
            displayId = 33,
            ownPackage = "a;rm -rf /b",
        )!!
        assertFalse(cmd.command.contains(";"), cmd.command)
        // The id itself must not smuggle a second argument: only "armrfb" survives, with nothing after it.
        assertTrue(cmd.command.endsWith("package:armrfb"), "the sanitised id must be the last argument: ${cmd.command}")
    }

    @Test
    fun theCalendarHasNoShellFormAtAll() {
        // Its editor belongs on the owner's screen through the app's own startActivity; a shell form would be a
        // misunderstanding of the design rather than a missing feature.
        assertNull(IntentCommand.forDisplay(SystemIntent.AddEvent("x", 1), displayId = 33))
    }

    @Test
    fun theMainDisplayIsNotTheShellsJob() {
        assertNull(IntentCommand.forDisplay(SystemIntent.SetAlarm(7, 30), displayId = 0))
    }

    @Test
    fun amsTwoFailureTextsAreToldApart() {
        // "Nobody accepts this" means go and do it on the screen; "the launch failed" means do not retry. `am`
        // prints both and exits 0, so the text is the only signal.
        assertTrue(
            IntentCommand.isUnresolved("Error: Activity not started, unable to resolve Intent { act=... }"),
        )
        assertTrue(IntentCommand.isFailure("Error: Activity not started, unable to resolve Intent"))
        // A genuine failure that is not "unresolved".
        assertTrue(IntentCommand.isFailure("Exception occurred while executing 'start'"))
        assertFalse(IntentCommand.isUnresolved("Exception occurred while executing 'start'"))
        // A success says neither.
        assertFalse(IntentCommand.isFailure("Starting: Intent { act=android.intent.action.SET_ALARM }"))
        assertFalse(IntentCommand.isUnresolved("Starting: Intent { act=android.intent.action.SET_ALARM }"))
    }

    @Test
    fun aSkipUiRequestIsAskedForNotAssumed() {
        // The clock app may ignore it; the command still asks, and the journal records what happened.
        val cmd = IntentCommand.forDisplay(SystemIntent.SetAlarm(7, 30, skipUi = true), displayId = 33)!!
        assertTrue(cmd.command.contains("SKIP_UI true"), cmd.command)
        val off = IntentCommand.forDisplay(SystemIntent.SetAlarm(7, 30, skipUi = false), displayId = 33)!!
        assertTrue(off.command.contains("SKIP_UI false"), off.command)
    }

    @Test
    fun aCommandIsAlwaysNonEmptyAndHasNoNewlines() {
        // A newline would be two shell commands regardless of how the rest was built.
        listOf(
            SystemIntent.SetAlarm(7, 30),
            SystemIntent.SetTimer(60),
            SystemIntent.OpenSettings(SettingsPage.SOUND),
        ).forEach { intent ->
            val line = IntentCommand.forDisplay(intent, displayId = 12)!!.command
            assertTrue(line.isNotBlank())
            assertFalse(line.contains("\n"), line)
            assertFalse(line.contains("\r"), line)
        }
    }
}
