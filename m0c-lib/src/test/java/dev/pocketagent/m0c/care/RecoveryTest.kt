package dev.pocketagent.m0c.care

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6a: Mika's two post-pairing repairs on this repository's shell seam.
 *
 * Mika turns both on by default and does them silently (docs/setup-guide.md:83, :188–:194). This port keeps the
 * *actions* — write the accessibility list, write `adb_wifi_enabled` — and keeps this repository's rule: the owner's
 * stored switch decides, and the read-back decides whether to report success.
 */
class RecoveryTest {
    /** A plain in-memory `SharedPreferences`: this module's tests are JVM-only, and the prefs are a stored boolean. */
    private class FakePrefs : SharedPreferences {
        private val values = HashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = values
        override fun getString(key: String, def: String?) = values[key] as String? ?: def
        override fun getStringSet(key: String, def: MutableSet<String>?) = @Suppress("UNCHECKED_CAST") (values[key] as MutableSet<String>?) ?: def
        override fun getInt(key: String, def: Int) = values[key] as Int? ?: def
        override fun getLong(key: String, def: Long) = values[key] as Long? ?: def
        override fun getFloat(key: String, def: Float) = values[key] as Float? ?: def
        override fun getBoolean(key: String, def: Boolean) = values[key] as Boolean? ?: def
        override fun contains(key: String) = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removed = HashSet<String>()
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removed += key }
            override fun clear() = apply { values.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                removed.forEach { values.remove(it) }
                values.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

    /** A shell whose `settings` commands are a tiny model of the phone, with an optional "the system puts it back". */
    private class FakeShell(
        private var wireless: String? = "0",
        private var accessibility: String? = null,
        /** The system flips the switch back after our write, the way a network it has not been told to allow does. */
        private val flipsBack: Boolean = false,
        private val status: Int? = 0,
    ) : ShellRunner {
        val commands = mutableListOf<String>()
        override fun exec(command: String): String = when (command) {
            WirelessDebuggingSetting.READ -> wireless ?: "null"
            AccessibilityCommands.READ -> accessibility ?: "null"
            else -> ""
        }
        override fun run(command: String): ShellOutput {
            commands += command
            when {
                command.startsWith("settings put global ${WirelessDebuggingSetting.KEY}") -> {
                    wireless = if (flipsBack) "0" else "1"
                }
                command.startsWith("settings put secure enabled_accessibility_services") -> {
                    val quoted = command.substringAfter("enabled_accessibility_services ").trim().trim('\'')
                    accessibility = quoted.ifEmpty { null }
                }
                command.startsWith("settings delete secure enabled_accessibility_services") -> accessibility = null
                command.startsWith("settings put secure accessibility_enabled") -> Unit
            }
            return ShellOutput("", status)
        }
    }

    // --- wireless debugging ------------------------------------------------------------------------------------

    @Test
    fun turningWirelessDebuggingBackOnWritesThenProvesItStayed() {
        val shell = FakeShell(wireless = "0")
        assertEquals(SwitchResult.Done, WirelessDebuggingRepair({ shell }).turnOn())
        assertEquals(listOf("settings put global adb_wifi_enabled 1"), shell.commands)
    }

    @Test
    fun anAlreadyOnSwitchIsNotWrittenAgain() {
        val shell = FakeShell(wireless = "1")
        assertEquals(SwitchResult.AlreadyOn, WirelessDebuggingRepair({ shell }).turnOn())
        assertEquals(emptyList<String>(), shell.commands)
    }

    /** The case Mika's guide tells the owner about: a new Wi-Fi, so Android puts the switch straight back. */
    @Test
    fun aSwitchTheSystemPutsBackIsReportedAsSuchNotAsSuccess() {
        val shell = FakeShell(wireless = "0", flipsBack = true)
        val result = WirelessDebuggingRepair({ shell }).turnOn()
        assertTrue("got $result", result is SwitchResult.TurnedBack)
        assertEquals("0", (result as SwitchResult.TurnedBack).readBack)
    }

    @Test
    fun aRefusedWriteIsAFailureNamingTheCommand() {
        val shell = FakeShell(wireless = "0", status = 1)
        val result = WirelessDebuggingRepair({ shell }).turnOn()
        assertTrue("got $result", result is SwitchResult.Failed)
        assertTrue((result as SwitchResult.Failed).detail.contains("adb_wifi_enabled"))
    }

    /** A reply with no status is "unknown", never a success: that is the G4 bug in the other direction. */
    @Test
    fun aWriteWithNoStatusIsNotASuccess() {
        val shell = FakeShell(wireless = "0", status = null)
        assertTrue(WirelessDebuggingRepair({ shell }).turnOn() is SwitchResult.Failed)
    }

    @Test
    fun noChannelIsNotAFailureOfThePhone() {
        assertEquals(SwitchResult.NoChannel, WirelessDebuggingRepair({ null }).turnOn())
    }

    // --- the consent switch ------------------------------------------------------------------------------------

    @Test
    fun theWirelessSwitchIsOffUntilTheOwnerTurnsItOn() {
        val prefs = FakePrefs()
        val consent = WirelessDebuggingConsentPrefs(prefs)
        assertFalse("silent system writes are the pattern OEM cleaners flag", consent.allowed)
        assertFalse(consent.asked)
        consent.allowed = true
        consent.asked = true
        assertTrue(WirelessDebuggingConsentPrefs(prefs).allowed)
        assertTrue(WirelessDebuggingConsentPrefs(prefs).asked)
        // Read live: a second instance sees the change without a restart.
        consent.allowed = false
        assertFalse(WirelessDebuggingConsentPrefs(prefs).allowed)
    }

    @Test
    fun theAccessibilitySwitchIsStillOffByDefault() {
        val prefs = FakePrefs()
        val consent = AccessibilityConsentPrefs(prefs)
        assertEquals("AskFirst is the default of the existing port", RepairConsent.AskFirst, consent.consent)
        consent.consent = RepairConsent.Allowed
        assertEquals(RepairConsent.Allowed, AccessibilityConsentPrefs(prefs).consent)
    }

    // --- accessibility, through the same sequence the care page uses --------------------------------------------

    /** Listed but not bound: removed, then added back, so the platform rebinds it. */
    @Test
    fun aPausedServiceIsRemovedAndAddedBack() {
        val me = AccessibilityCommands.component("dev.pocketagent.appui.proto", "dev.pocketagent.m0c.M0cService")
        val other = "com.other/.Svc"
        val shell = FakeShell(accessibility = "$me:$other")
        val repair = AccessibilityRepair(runner = { shell }, component = me, sleep = {})
        val result = repair.run(gapMs = 0, observation = AccessibilityObservation(listed = true, connected = false))
        assertEquals(RepairResult.Repaired, result)
        val writes = shell.commands.filter { it.startsWith("settings put secure enabled_accessibility_services") }
        assertEquals("one write removing, one adding back", 2, writes.size)
        assertEquals("the removal keeps every other service and drops only ours", "settings put secure enabled_accessibility_services '$other'", writes[0])
        assertEquals("the add-back puts ours back with the rest", "settings put secure enabled_accessibility_services '$other:$me'", writes[1])
    }

    /** Not listed at all (a force-stop, a cleaner): one write, no removal, no gap. */
    @Test
    fun aRemovedServiceIsJustAdded() {
        val me = AccessibilityCommands.component("dev.pocketagent.appui.proto", "dev.pocketagent.m0c.M0cService")
        val shell = FakeShell(accessibility = null)
        val result = AccessibilityRepair(runner = { shell }, component = me, sleep = {}).run(
            gapMs = 5_000, observation = AccessibilityObservation(listed = false, connected = false),
        )
        assertEquals(RepairResult.Repaired, result)
        assertEquals(1, shell.commands.count { it.startsWith("settings put secure enabled_accessibility_services") })
        assertTrue(shell.commands.none { it.contains("delete secure") })
    }

    @Test
    fun noShellMeansNothingWasAttempted() {
        val me = AccessibilityCommands.component("dev.pocketagent.appui.proto", "dev.pocketagent.m0c.M0cService")
        assertEquals(
            RepairResult.NoChannel,
            AccessibilityRepair(runner = { null }, component = me).run(0, AccessibilityObservation(listed = true, connected = false)),
        )
    }

    // --- the setting's own parsing ----------------------------------------------------------------------------

    @Test
    fun theSwitchIsOnOnlyWhenItReadsOne() {
        assertTrue(WirelessDebuggingSetting.isOn("1"))
        assertFalse(WirelessDebuggingSetting.isOn("0"))
        assertFalse("an unset key is off, not on", WirelessDebuggingSetting.isOn("null"))
        assertFalse(WirelessDebuggingSetting.isOn(null))
    }
}
