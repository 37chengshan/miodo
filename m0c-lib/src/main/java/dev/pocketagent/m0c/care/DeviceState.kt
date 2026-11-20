/*
 * Portions derived from wangzan101/mika (Apache-2.0) — the locked-device reading and its polling rule.
 *
 *   Source:   https://github.com/wangzan101/mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/task/DeviceStateWatcher.kt (LockState, LockState.Reading)
 *   Licence:  Apache-2.0 — full text at third_party/mika/LICENSE, see also NOTICE.
 *
 * The rules kept, and why (Mika measured these on HyperOS and vivo):
 *   - **`isDeviceLocked`, not `isKeyguardLocked`.** Several ROMs keep reporting a locked keyguard after the
 *     phone is unlocked, which strands a task "waiting for you to unlock" forever.
 *   - **Poll while the last reading says locked.** `SCREEN_ON` / `USER_PRESENT` go missing on some ROMs, so a
 *     broadcast-only watcher can miss the unlock and never read again.
 *   - **Broadcasts are only a cue to re-read.** The state itself is always asked of the platform.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.pocketagent.m0c.care

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** One reading of the phone, as the platform reports it. */
data class DeviceReading(
    /** False when the panel is off: injected touches are dropped, so an off screen counts as locked. */
    val interactive: Boolean,
    /** Whether the keyguard is up. Only used to decide whether to keep polling; never the locked verdict. */
    val keyguardLocked: Boolean,
    /** Whether the device is locked with a credential (PIN, pattern, password, biometric). */
    val deviceLocked: Boolean,
) {
    /** The phone cannot be used by the agent: dark, or locked. A swipe-only keyguard is not "locked". */
    val locked: Boolean get() = !interactive || deviceLocked

    companion object {
        /** A phone someone is holding, unlocked. */
        val USABLE = DeviceReading(interactive = true, keyguardLocked = false, deviceLocked = false)
    }
}

/**
 * The locked verdict, re-read on demand.
 *
 * [read] is the platform (`PowerManager.isInteractive`, `KeyguardManager.isDeviceLocked`). Kept behind a
 * function so the whole rule is testable off-device: every case in `DeviceStateTest` is a reading a real ROM
 * produced.
 */
class LockState(private val read: () -> DeviceReading) {

    @Volatile
    private var last: DeviceReading = read()

    private val _locked = MutableStateFlow(last.locked)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    /** The preceding verdict, so a caller can tell "became usable" from "was always usable". */
    private val _wasLocked = MutableStateFlow(last.locked)

    /** Re-reads the platform and publishes. Returns the fresh verdict. */
    @Synchronized
    fun refresh(): Boolean {
        val before = last.locked
        last = read()
        _locked.value = last.locked
        if (before != last.locked) _wasLocked.value = before
        return last.locked
    }

    /** The last reading, without touching the platform. */
    fun reading(): DeviceReading = last

    /** Whether a watcher should keep polling: only while nobody has unlocked the phone yet. */
    fun needsPolling(): Boolean = last.locked

    /** True when the phone was unusable at some point and has been usable since (the run earned a resume). */
    fun recovered(): Boolean = _wasLocked.value && !last.locked
}

/**
 * Watches the phone's usable state, as a [StateFlow] the gate can suspend on.
 *
 * The broadcast receiver only calls [LockState.refresh]; the polling loop exists because some ROMs do not send
 * `SCREEN_ON` or `USER_PRESENT`, so after an unlock no event would ever arrive to clear the verdict.
 */
class DeviceStateWatcher(
    context: Context,
    /** How often to re-read while waiting on a locked phone. */
    private val pollMs: Long = POLL_MS,
) {
    private val app = context.applicationContext
    private val power = app.getSystemService(PowerManager::class.java)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)

    /** The platform reading, as a function so a test can build a watcher without a phone. */
    val read: () -> DeviceReading = {
        DeviceReading(
            interactive = power?.isInteractive ?: true,
            keyguardLocked = keyguard?.isKeyguardLocked ?: false,
            deviceLocked = keyguard?.isDeviceLocked ?: false,
        )
    }

    private val state = LockState(read)

    val locked: StateFlow<Boolean> = state.locked

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var poller: Job? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            state.refresh()
            ensurePolling()
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
        // A change can land between the last read and the registration.
        state.refresh()
        ensurePolling()
    }

    /** Re-reads now, without waiting for a broadcast (used right after this app's own action on the phone). */
    fun refresh(): Boolean = state.refresh()

    /** True once the phone was locked during this watcher's life and has since been unlocked. */
    fun recovered(): Boolean = state.recovered()

    /**
     * Starts the polling loop when the phone is locked.
     *
     * A no-op when a loop is already running, and it stops itself as soon as the phone is usable, so an
     * unlocked phone pays nothing.
     */
    @Synchronized
    fun ensurePolling() {
        if (poller?.isActive == true) return
        if (!state.needsPolling()) return
        poller = scope.launch {
            while (state.needsPolling()) {
                delay(pollMs)
                state.refresh()
            }
        }
    }

    /**
     * Suspends until the phone is usable, or returns at once when it already is.
     *
     * Returns true when it actually waited, which is what lets the caller report "waited for you to unlock"
     * instead of silently pausing.
     */
    suspend fun awaitUnlocked(): Boolean {
        state.refresh()
        if (!state.locked.value) return false
        ensurePolling()
        state.locked.first { !it }
        return true
    }

    fun close() {
        runCatching { app.unregisterReceiver(receiver) }
        scope.cancel()
    }

    companion object {
        /** Half a second: long enough not to spin, short enough that an unlock resumes the task at once. */
        const val POLL_MS = 500L
    }
}
