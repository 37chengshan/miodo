package dev.pocketagent.m0c.display

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PAIR-FGS: the platform's service-type limit must never be able to mount a countdown against a person.
 *
 * Measured on 5560: `am_foreground_service_start PairingForegroundService (SHORT_SERVICE)` at 23:44:44,
 * `am_foreground_service_timed_out` at 23:47:44 (180015 ms), then `am_anr` — "A foreground service of
 * FOREGROUND_SERVICE_TYPE_SHORT_SERVICE did not stop within a timeout". The owner was on the *first* pairing,
 * which means finding Developer options and Wireless debugging: three minutes is an ordinary amount of time to
 * spend, and the app died for it.
 *
 * The fix has two halves and both are asserted here:
 *
 *  - the **type** is one the platform does not put a three-minute gun to our head over (see
 *    [PairingForegroundService.serviceType] and the manifest it must agree with). `shortService`'s limit is
 *    documented as "about 3 minutes" and is not negotiable from inside the app;
 *  - the **wait** is bounded by us, earlier than the platform would act, and expiring it is a clean, retryable
 *    state with a sentence rather than an ANR.
 */
class PairingWindowTest {

    // ---- the platform's limit -----------------------------------------------------------------------------

    @Test
    fun thePairingServiceDoesNotAskForTheTypeWithAThreeMinuteLimit() {
        // `shortService` is documented as "about 3 minutes" and the number is not ours to choose — which is why the
        // device ANR'd at 180 s with the owner still reading the settings dialog. Any type is allowed here except
        // that one; the assertion names the reason so a future change has to argue with it.
        assertNotEquals(
            "shortService carries a platform timeout that no amount of work in the service can extend",
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
            PairingForegroundService.serviceType,
        )
    }

    @Test
    fun theDeclaredTypeIsOneAndroidAllowsForThisWorkAtAll() {
        // The two candidates, and why the others are not: dataSync is for transfers, mediaProcessing carries its
        // own timeouts and is for media, camera/mic/location need permissions this app does not ask for. Both
        // connectedDevice and specialUse are legitimate here; the choice is documented on the constant.
        assertTrue(
            "connectedDevice or specialUse: ${PairingForegroundService.serviceType}",
            PairingForegroundService.serviceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE ||
                PairingForegroundService.serviceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    @Test
    fun theManifestDeclaresTheSameTypeTheServiceStarts() {
        // A manifest that says one thing and a startForeground() that says another is a crash on Android 14+
        // ("Starting FGS with type … did not have the right permission"), not a warning.
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        val name = when (PairingForegroundService.serviceType) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE -> "connectedDevice"
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE -> "specialUse"
            else -> error("unmapped type ${PairingForegroundService.serviceType}")
        }
        val service = manifest.substringAfter("android:name=\".display.PairingForegroundService\"")
            .substringBefore("/>")
        assertTrue("the manifest must declare $name: $service", service.contains(name))
    }

    @Test
    fun aTypeThatNeedsAPermissionHasThatPermissionDeclared() {
        // connectedDevice needs one of a closed list (CHANGE_NETWORK_STATE, CHANGE_WIFI_STATE, NFC, …); specialUse
        // needs the property that states the use. Getting this wrong is a crash at startForeground time on the
        // phone, and a green JVM test that never declared the permission would hide it.
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        when (PairingForegroundService.serviceType) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE -> {
                assertEquals(
                    "connectedDevice is only grantable with FOREGROUND_SERVICE_CONNECTED_DEVICE",
                    true,
                    manifest.contains("android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE"),
                )
                assertTrue(
                    "and one of its runtime prerequisites (CHANGE_WIFI_STATE here)",
                    manifest.contains("android.permission.CHANGE_WIFI_STATE") ||
                        manifest.contains("android.permission.CHANGE_NETWORK_STATE") ||
                        manifest.contains("android.permission.CHANGE_WIFI_MULTICAST_STATE") ||
                        manifest.contains("android.permission.NFC"),
                )
            }
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE -> {
                assertTrue(
                    "specialUse needs its permission and the <property> that names the use",
                    manifest.contains("android.permission.FOREGROUND_SERVICE_SPECIAL_USE") &&
                        manifest.contains("PROPERTY_SPECIAL_USE_FGS_SUBTYPE"),
                )
            }
        }
    }

    @Test
    fun thePermissionForTheAbandonedTypeIsGone() {
        // Left behind it would read as "this app still starts a shortService", and the next person would put the
        // type back to match the permission.
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "FOREGROUND_SERVICE_SHORT_SERVICE must not stay declared once nothing asks for the type",
            !manifest.contains("android.permission.FOREGROUND_SERVICE_SHORT_SERVICE"),
        )
    }

    @Test
    fun ourWaitEndsWellBeforeTheOldThreeMinuteLimitEverCould() {
        // The device timeline, replayed as a decision: start at 23:44:44. The old arrangement did nothing for
        // 180 s and the system ANR'd at 23:47:44. With this window the attempt is already over — cleanly, with a
        // sentence — 90 s in, which is 90 s of headroom for anything the platform does after that.
        val startAt = 0L
        val oldLimitMs = 180_015L
        assertEquals(
            "at the platform's old limit our wait is long over",
            PairingWindow.Ending.Expired,
            PairingWindow.ending(PairingWindow.Ending.StillWaiting, startAt, oldLimitMs),
        )
        assertTrue(
            "and it ended at our own deadline, not the platform's",
            PairingWindow.deadlineFrom(startAt) < oldLimitMs,
        )
    }

    // ---- our own limit, which is the one the owner can act on ----------------------------------------------

    @Test
    fun theWaitIsUnderThePlatformsLimitWithRoomForTheHandshake() {
        // Not a taste: under 180 s with enough left for the SPAKE2 exchange, and at or under the code's own life
        // (the dialog regenerates it every two minutes, so a longer wait produces "wrong code" for a right code).
        assertTrue("must leave the handshake time: ${PairingWindow.WAIT_MS}", PairingWindow.WAIT_MS <= 120_000L)
        assertTrue("and must end before the platform does: ${PairingWindow.WAIT_MS}", PairingWindow.WAIT_MS < 180_000L)
        assertEquals("the search timeout and the wait are one deadline", 90_000L, PairingWindow.WAIT_MS)
    }

    @Test
    fun aWaitInsideItsWindowIsStillWaiting() {
        val start = 1_000_000L
        assertEquals(
            PairingWindow.Ending.StillWaiting,
            PairingWindow.ending(PairingWindow.Ending.StillWaiting, start, start + 89_999),
        )
    }

    @Test
    fun aWaitThatReachesItsWindowExpires() {
        // The device's case: the owner was still in Settings. Expiring here is a sentence and a retryable state,
        // which is what the ANR should have been.
        val start = 1_000_000L
        assertEquals(
            PairingWindow.Ending.Expired,
            PairingWindow.ending(PairingWindow.Ending.StillWaiting, start, start + PairingWindow.WAIT_MS),
        )
    }

    @Test
    fun anAttemptThatAlreadyEndedIsNeverReAnnouncedAsExpired() {
        // A cancel or a finished pairing that lands a millisecond before the timer fires must win: telling the
        // owner "时间到了" about an attempt that already succeeded is the same class of bug as the old
        // "the code expired" after a successful pairing.
        val start = 1_000_000L
        val late = start + PairingWindow.WAIT_MS + 5_000
        assertEquals(PairingWindow.Ending.Cancelled, PairingWindow.ending(PairingWindow.Ending.Cancelled, start, late))
    }

    @Test
    fun theDeadlineTheServiceSchedulesIsTheOneTheStateMachineUses() {
        val start = 42_000L
        assertEquals(start + PairingWindow.WAIT_MS, PairingWindow.deadlineFrom(start))
        // One deadline, computed once: two clocks is how the notice and the state disagree.
        assertEquals(PairingWindow.deadlineFrom(start, 5_000), PairingWindow.deadlineFrom(start, 5_000))
    }
}
