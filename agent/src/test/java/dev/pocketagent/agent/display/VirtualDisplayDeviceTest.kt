package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.DebugConnectionState
import dev.pocketagent.m0c.display.DebugDisconnectReason
import dev.pocketagent.m0c.display.DisplayCreation
import dev.pocketagent.m0c.display.DisplayFailure
import dev.pocketagent.m0c.display.DisplayLaunch
import dev.pocketagent.m0c.display.DisplaySpec
import dev.pocketagent.m0c.display.FakeVirtualDisplayDevice
import dev.pocketagent.m0c.display.FakeWirelessDebugging
import dev.pocketagent.m0c.display.LaunchComponent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VirtualDisplayDeviceTest {
    private val debugging = FakeWirelessDebugging()
    private val spec = DisplaySpec(1080, 2400, 420)
    private val settings = LaunchComponent("com.android.settings", "com.android.settings.Settings")

    @Test
    fun reconnectReplacesTheLeaseEvenIfAndroidReusesTheDisplayId() = runBlocking {
        val device = FakeVirtualDisplayDevice(debugging)
        debugging.pair(37123, CharArray(6) { '1' })
        val connection = (debugging.state.value as DebugConnectionState.Ready).id
        val old = (device.create(connection, spec) as DisplayCreation.Created).lease
        assertEquals(DisplayLaunch.Visible, device.launch(old, settings))

        debugging.disconnect(DebugDisconnectReason.NETWORK_LOST)
        assertEquals(DisplayLaunch.Refused(DisplayFailure.DISCONNECTED), device.launch(old, settings))
        assertNull(device.capturePreviewPng(old))

        debugging.reconnect()
        val replacement = (debugging.state.value as DebugConnectionState.Ready).id
        val fresh = (device.create(replacement, spec) as DisplayCreation.Created).lease
        assertNotEquals(connection, replacement)
        assertEquals(old.displayId, fresh.displayId)
        assertNotEquals(old.leaseId, fresh.leaseId)
        device.close(old)
        assertEquals(DisplayLaunch.Visible, device.launch(fresh, settings))
        assertEquals(DisplayLaunch.Refused(DisplayFailure.DISCONNECTED), device.launch(old, settings))
    }

    @Test
    fun revokedAuthorizationDoesNotReconnect() = runBlocking {
        debugging.pair(37123, CharArray(6) { '1' })
        debugging.revokeAuthorization()
        debugging.reconnect()
        assertEquals(DebugConnectionState.AuthorizationRevoked, debugging.state.value)
        debugging.forget()
        assertEquals(DebugConnectionState.Unpaired, debugging.state.value)
    }

    @Test
    fun helperFailureProducesNoLeaseAndBlockedAppsNeverLaunch() = runBlocking {
        debugging.pair(37123, CharArray(6) { '1' })
        val connection = (debugging.state.value as DebugConnectionState.Ready).id
        assertEquals(
            DisplayCreation.Unavailable(DisplayFailure.HELPER_UNSUPPORTED),
            FakeVirtualDisplayDevice(debugging, helperAvailable = false).create(connection, spec),
        )

        val device = FakeVirtualDisplayDevice(debugging)
        val lease = (device.create(connection, spec) as DisplayCreation.Created).lease
        assertEquals(
            DisplayLaunch.Refused(DisplayFailure.BLOCKED_APP),
            device.launch(lease, LaunchComponent("com.icbc", "com.icbc.Main")),
        )
    }
}
