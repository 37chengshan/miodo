package dev.pocketagent.m0c.display

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidPairingEnvironmentTest {

    @Test
    fun `WifiLossGuard suppresses onLost during AP roaming when another wifi network stays active`() {
        assertFalse(WifiLossGuard.shouldNotifyLost(otherActiveWifiPresent = true))
        assertTrue(WifiLossGuard.shouldNotifyLost(otherActiveWifiPresent = false))
    }
}
