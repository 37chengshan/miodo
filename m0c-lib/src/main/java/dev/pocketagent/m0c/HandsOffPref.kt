package dev.pocketagent.m0c

import android.content.Context

/**
 * 完全放手 / hands-off (tt 2026-11-19): when on, a sensitive action is approved by the engine instead of waiting
 * for the owner to confirm and unlock. Only the person is skipped — every check (target digest, display binding,
 * one-shot token, stop, enqueue revalidation) still runs, so "sent exactly once" still holds. Off by default.
 *
 * Same preferences file as the run mode; read live on every request, so switching it off takes effect at once.
 */
object HandsOffPref {
    private const val KEY = "hands_off"
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE)
    fun get(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY, false)
    fun set(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean(KEY, on).apply() }
}

/**
 * Whether this request may be approved by the engine itself.
 *
 * Read at request time and never cached: the switch must apply to the very next action, including one already
 * queued behind a long task. Pure, so the decision is testable without a service or an Activity — the
 * authenticator only supplies [HandsOffPref.get].
 */
fun handsOffApproves(enabled: Boolean): Boolean = enabled
