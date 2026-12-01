package dev.pocketagent.m0c.care

import dev.pocketagent.m0c.display.PairingScreenParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WriteSecureSelfHealAndPairingReaderTest {

    @Test
    fun `RecoveryPermissions enforces consent gate and issues pm grant plus deviceidle whitelist`() {
        val denied = RecoveryPermissions.ensureInitialPermissions(
            packageName = "dev.pocketagent.appui",
            alreadyGranted = false,
            consentAllowed = false,
            shell = null,
        )
        assertEquals(RecoveryPermissions.GrantOutcome.ConsentDenied, denied)

        val cmds = mutableListOf<String>()
        val fakeShell = object : ShellRunner {
            override fun exec(command: String): String {
                cmds += command
                return ""
            }
            override fun run(command: String): ShellOutput {
                cmds += command
                return ShellOutput("", 0)
            }
        }
        val granted = RecoveryPermissions.ensureInitialPermissions(
            packageName = "dev.pocketagent.appui",
            alreadyGranted = false,
            consentAllowed = true,
            shell = fakeShell,
            verifyGranted = { true },
        )
        assertEquals(RecoveryPermissions.GrantOutcome.Granted, granted)
        assertTrue(cmds.contains("pm grant dev.pocketagent.appui android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(cmds.contains("cmd deviceidle whitelist +dev.pocketagent.appui"))
    }

    @Test
    fun `WirelessDebuggingAutoOn waits 3s settle and detects platform turn-back`() {
        var now = 0L
        var current = "0"
        var writes = 0
        val ok = WirelessDebuggingAutoOn.ensureOn(
            consentAllowed = true,
            hasChannel = true,
            readSetting = { current },
            writeSetting = {
                writes++
                current = "1"
                true
            },
            sleepMs = { now += it },
            nowMs = { now },
        )
        assertEquals(SwitchResult.Done, ok)
        assertEquals(1, writes)
        assertTrue(now >= WirelessDebuggingAutoOn.SETTLE_MS)

        // Platform kicks adb_wifi_enabled back to 0 during settle window.
        now = 0L
        var kickedBackWrites = 0
        val turnedBack = WirelessDebuggingAutoOn.ensureOn(
            consentAllowed = true,
            hasChannel = true,
            readSetting = { "0" },
            writeSetting = {
                kickedBackWrites++
                true
            },
            sleepMs = { now += it },
            nowMs = { now },
        )
        assertEquals(WirelessDebuggingAutoOn.MAX_WRITES, kickedBackWrites)
        assertEquals(SwitchResult.TurnedBack("0"), turnedBack)
    }

    @Test
    fun `PairingScreenParser extracts 6-digit code and IPv4 or IPv6 port without ambiguity`() {
        val reading = PairingScreenParser.read(
            listOf(
                "Pair device with pairing code",
                "Wi-Fi pairing code",
                " 482 910 ",
                "IP address & Port",
                "192.168.1.42:37891",
            ),
        )
        assertEquals("482910", reading.code)
        assertEquals(37891, reading.port)

        val v6 = PairingScreenParser.read(
            listOf("123456", "[fe80::1ff:fe23:4567:890a%wlan0]:41235"),
        )
        assertEquals("123456", v6.code)
        assertEquals(41235, v6.port)

        val tried = mutableSetOf("482910")
        assertNull(
            PairingScreenParser.attempt(
                reading = reading,
                portFound = true,
                pairingActive = true,
                tried = tried,
                autoReadEnabled = true,
            ),
        )
        assertNull(
            PairingScreenParser.attempt(
                reading = v6,
                portFound = true,
                pairingActive = true,
                tried = emptySet(),
                autoReadEnabled = false,
            ),
        )
    }
}
