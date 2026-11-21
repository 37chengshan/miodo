package dev.pocketagent.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Whether the accessibility service can be believed yet, and what to do when it cannot.
 *
 * Device run (5560, 2026-11-21 02:19): the service had connected 75 seconds earlier (`connected=75815ms`) and
 * every read was `source=none windows= chosen=null flags=-1`. `serviceInfo` was null on that instance — which
 * means the *platform* had not handed the service its own configuration at the moment `onServiceConnected` ran,
 * and the code kept that null forever.
 *
 * The distinction this file draws: "the service is not connected" and "the service is connected but its
 * configuration has not arrived" are different states, and only the first one is a reason to report an
 * unreadable screen. The second one resolves itself within a moment and must be waited on, not reported.
 */
class ServiceReadinessTest {

    @Test
    fun `a connected service with no configuration yet is not ready, and not a failure`() {
        val state = ServiceReadiness.of(connected = true, hasServiceInfo = false)
        assertEquals(ServiceReadiness.State.WAITING_FOR_CONFIG, state, "a missing configuration is a wait")
        assertTrue(state != ServiceReadiness.State.UNREADABLE, "it is a wait, not a verdict")
    }

    @Test
    fun `a connected service with configuration is ready`() {
        assertEquals(
            ServiceReadiness.State.READY,
            ServiceReadiness.of(connected = true, hasServiceInfo = true),
        )
    }

    @Test
    fun `a service that never connected is unreadable`() {
        // The ordinary "accessibility is off" case: the owner has to turn it on, and saying so is the answer.
        assertEquals(
            ServiceReadiness.State.UNREADABLE,
            ServiceReadiness.of(connected = false, hasServiceInfo = false),
        )
    }

    @Test
    fun `a configuration with no connection is still unreadable`() {
        // Belt and braces: a stale `serviceInfo` on a disconnected instance cannot read a screen.
        assertEquals(
            ServiceReadiness.State.UNREADABLE,
            ServiceReadiness.of(connected = false, hasServiceInfo = true),
        )
    }

    @Test
    fun `the flags to report come from the configuration when there is one`() {
        assertEquals(83, ServiceReadiness.flags(hasServiceInfo = true, reported = 83))
    }

    @Test
    fun `a missing configuration reports as unknown rather than as zero`() {
        // -1 is "we do not know", which reads differently in a log from 0 ("the platform said no flags").
        assertEquals(-1, ServiceReadiness.flags(hasServiceInfo = false, reported = 0))
    }
}
