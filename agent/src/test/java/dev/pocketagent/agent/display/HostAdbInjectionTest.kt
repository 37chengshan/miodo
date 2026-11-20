package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.HostAdbInjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Host adb injection is a test bridge and must never become a product path.
 *
 * These run in the debug unit-test variant, which is also the only variant where the switch can be
 * armed; the release refusal is asserted through [HostAdbInjection.permanentlyRefused] and by
 * checking that the source has no other way around it.
 */
class HostAdbInjectionTest {

    @Test
    fun theBridgeStartsOff() {
        HostAdbInjection.setEnabled(false)
        assertFalse("a debug build must not begin with the host bridge armed", HostAdbInjection.enabled)
        try {
            HostAdbInjection.requireUsable()
            fail("using the bridge before arming it must be refused")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("not enabled"))
        }
    }

    @Test
    fun armingAndDisarmingIsExplicitAndObservable() {
        assertTrue(HostAdbInjection.setEnabled(true))
        assertTrue(HostAdbInjection.enabled)
        HostAdbInjection.requireUsable()
        assertFalse(HostAdbInjection.setEnabled(false))
        assertFalse(HostAdbInjection.enabled)
        try {
            HostAdbInjection.requireUsable()
            fail("a disarmed bridge must refuse")
        } catch (expected: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun disablingTheBridgeAlsoDropsEveryProvenPeer() {
        // A proof is what makes a TLS peer acceptable; disarming must not leave one behind, or a later
        // run would reuse a fact about a connection this process no longer has.
        HostAdbInjection.setEnabled(true)
        dev.pocketagent.m0c.display.LocalAdbEndpoints.markProven("ab".repeat(32))
        HostAdbInjection.setEnabled(false)
        assertEquals(0, dev.pocketagent.m0c.display.LocalAdbEndpoints.provenCount)
    }

    @Test
    fun theReleaseRefusalIsWiredToTheBuildTypeNotToASetting() {
        // The only way a release refuses is BuildConfig.DEBUG being false; if someone replaces that
        // with a stored preference, this assertion stops describing the product.
        assertFalse(
            "debug unit tests must not run in a release build",
            HostAdbInjection.permanentlyRefused,
        )
        // Gradle runs unit tests with the module directory as the working directory.
        val source = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/display/HostAdbInjection.kt")
            .takeIf { it.isFile }
            ?: java.io.File("src/main/java/dev/pocketagent/m0c/display/HostAdbInjection.kt")
        assertTrue("the switch source must be reachable from the test", source.isFile)
        val text = source.readText()
        assertTrue("release refusal must come from BuildConfig.DEBUG",
            text.contains("BuildConfig.DEBUG"))
        assertFalse("a stored preference must never arm the bridge",
            text.contains("SharedPreferences") || text.contains("getBoolean("))
        // The release refusal itself must consult the build type, not a stored value.
        assertTrue(
            "requireUsable must refuse on BuildConfig.DEBUG",
            text.contains("fun requireUsable()") &&
                text.substringAfter("fun requireUsable()").contains("!BuildConfig.DEBUG"),
        )
    }
}
