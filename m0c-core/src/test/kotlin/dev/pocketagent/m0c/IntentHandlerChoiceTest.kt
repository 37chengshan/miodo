package dev.pocketagent.m0c

import dev.pocketagent.sysintent.IntentCommand
import dev.pocketagent.sysintent.IntentHandler
import dev.pocketagent.sysintent.Refusal
import dev.pocketagent.sysintent.SettingsPage
import dev.pocketagent.sysintent.SystemIntent
import dev.pocketagent.sysintent.SystemIntents
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * V-28: a system intent chooses the system's own handler when a duplicate exists, and the launch is pinned to it.
 *
 * OriginOS can otherwise show a chooser or open a vivo duplicate clock/contacts/settings app. The phone's own
 * default is only the tie-break among system handlers; a third-party default loses to a preinstalled one.
 */
class IntentHandlerChoiceTest {

    private fun handler(pkg: String, system: Boolean, profile: Boolean = true) =
        IntentHandler(packageName = pkg, className = "$pkg.Main", system = system, currentProfile = profile)

    @Test
    fun aSystemHandlerBeatsAThirdPartyDefault() {
        val vivo = handler("com.vivo.deskclock", system = false)
        val aosp = handler("com.android.deskclock", system = true)
        assertEquals(aosp, SystemIntents.chooseHandler(listOf(vivo, aosp), defaultPackage = vivo.packageName))
    }

    @Test
    fun theDefaultBreaksATieBetweenTwoSystemHandlers() {
        val first = handler("com.android.deskclock", system = true)
        val second = handler("com.oem.deskclock", system = true)
        assertEquals(second, SystemIntents.chooseHandler(listOf(first, second), defaultPackage = second.packageName))
    }

    @Test
    fun aThirdPartyDefaultWinsOnlyWhenThereIsNoSystemHandlerAndIsThenRefusedByPolicy() {
        val thirdParty = handler("com.example.clock", system = false)
        assertEquals(thirdParty, SystemIntents.chooseHandler(listOf(thirdParty), defaultPackage = thirdParty.packageName))
        assertEquals(
            Refusal.ThirdPartyHandler,
            SystemIntents.handlerRefusal(dev.pocketagent.sysintent.IntentHandlerAnswer.Found(thirdParty)),
        )
    }

    @Test
    fun aWorkProfileCopyIsNotPreferredOverTheCurrentProfile() {
        val work = handler("com.android.deskclock", system = true, profile = false)
        val current = handler("com.example.clock", system = false, profile = true)
        assertEquals(current, SystemIntents.chooseHandler(listOf(work, current)))
        assertNull(SystemIntents.chooseHandler(emptyList()), "nobody accepts nothing")
    }

    @Test
    fun theShellCommandCarriesTheResolvedComponent() {
        val clock = handler("com.android.deskclock", system = true)
        val cmd = IntentCommand.forDisplay(
            SystemIntent.SetAlarm(hour = 7, minute = 30),
            displayId = 33,
            handler = clock,
        )!!
        assertTrue(
            cmd.command.startsWith("am start --display 33 -n com.android.deskclock/com.android.deskclock.Main"),
            "the resolved component pins the launch: ${cmd.command}",
        )
        assertFalse(" -p " in cmd.command, "a chooser cannot be opened by a pinned intent")
    }

    @Test
    fun aHandlerWithoutAClassFallsBackToAPackagePin() {
        val settings = IntentHandler(packageName = "com.android.settings", className = null, system = true)
        val cmd = IntentCommand.forDisplay(SystemIntent.OpenSettings(SettingsPage.WIFI), 12, handler = settings)!!
        assertTrue(cmd.command.contains(" -p com.android.settings"), cmd.command)
    }
}
