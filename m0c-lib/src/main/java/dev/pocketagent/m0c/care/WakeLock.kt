/*
 * Portions derived from HKUDS/PhoneGo (MIT) — the partial wake lock held around an agent run.
 *
 *   Source:   https://github.com/HKUDS/PhoneGo
 *   Commit:   c46fc0b
 *   Files:    android-app/app/src/main/java/com/phoneagent/app/AgentService.kt
 *             (`PowerManager.PARTIAL_WAKE_LOCK`, `setReferenceCounted(false)`, `acquire(30 min)`)
 *   Licence:  MIT — full text at third_party/phonego/LICENSE, see also NOTICE.
 *
 * The *screen* lock is not here: Mika's `KeepAwake` was already ported for the scheduled-task work
 * (`agent/src/main/java/dev/pocketagent/agent/KeepAwake.kt`) and is the single copy. This file adds the one
 * thing that port does not hold — a bounded CPU lock — and the reason is PhoneGo's: a ROM that sleeps the phone
 * past a screen lock still has to keep this process runnable, and the foreground service alone is not a promise
 * on every OEM build.
 *
 * Kept bounded at thirty minutes on purpose: a task nobody is watching for half an hour should let the phone
 * doze rather than pin it awake. The lock is taken once per run and never renewed — when it expires, the screen
 * lock and the foreground service are what is left, which is exactly PhoneGo's arrangement.
 *
 * SPDX-License-Identifier: MIT
 */

package dev.pocketagent.m0c.care

import android.content.Context
import android.os.PowerManager

/**
 * The CPU lock: this process keeps running even if the panel sleeps.
 *
 * `setReferenceCounted(false)` means a repeated [acquire] re-arms the timeout rather than nesting, and [release]
 * is a single call — which is what a lease that may be released from two paths (a run ending, a service going
 * away) needs.
 */
class CpuWakeLock(context: Context) {
    private val lock = context.applicationContext.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pocketagent:task-cpu")
        .apply { setReferenceCounted(false) }

    fun acquire() = lock.acquire(MAX_HOLD_MS)

    fun release() {
        if (lock.isHeld) lock.release()
    }

    fun isHeld(): Boolean = lock.isHeld

    companion object {
        /** Thirty minutes, PhoneGo's number and its reason: see the header. */
        const val MAX_HOLD_MS = 30 * 60_000L
    }
}
