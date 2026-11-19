package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.BuildConfig

/**
 * Whether the device layer may drive adbd through the host's adb instead of our own pairing.
 *
 * This exists for exactly one reason: M-B has to prove the virtual-screen path on an emulator before
 * the phone-to-itself pairing can be tested on real hardware. Running a virtual display needs a shell
 * uid, and on an emulator the host's `adb` already is that shell.
 *
 * It must never be a way into the product:
 *  - [enabled] is false in every release build, decided by `BuildConfig.DEBUG`, not by a setting the
 *    owner could flip;
 *  - even in a debug build the switch starts off and must be turned on by a test;
 *  - turning it off forgets the endpoint, so a later run cannot continue on the host bridge by
 *    accident.
 *
 * The point of a switch rather than a constructor flag is that the refusal has to be *observable*:
 * [requireUsable] throws in a release build, so a caller that forgot which channel it was holding
 * fails loudly instead of silently using the host.
 */
object HostAdbInjection {

    @Volatile
    private var armed = false

    /** True when a debug build has been told to use the host bridge. */
    val enabled: Boolean get() = BuildConfig.DEBUG && armed

    /** True in a release build no matter what was called. */
    val permanentlyRefused: Boolean get() = !BuildConfig.DEBUG

    /**
     * Arms (or disarms) the host bridge. Refused in a release build.
     *
     * Returns the state afterwards, so a test asserts on reality rather than on its own request.
     */
    fun setEnabled(value: Boolean): Boolean {
        if (!BuildConfig.DEBUG) {
            armed = false
            return false
        }
        armed = value
        if (!value) LocalAdbEndpoints.forget()
        return armed
    }

    /**
     * Guard for any call site that is about to use the host bridge.
     *
     * Throws in a release build and when the bridge was never armed, which is what keeps a stray
     * production call from silently taking the short path.
     */
    fun requireUsable() {
        if (!BuildConfig.DEBUG) {
            throw IllegalStateException("host adb injection is test-only and unavailable in release")
        }
        if (!armed) {
            throw IllegalStateException("host adb injection is not enabled")
        }
    }
}
