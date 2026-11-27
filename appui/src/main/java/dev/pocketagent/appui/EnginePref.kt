package dev.pocketagent.appui

import android.content.Context
import dev.pocketagent.agent.EngineChoice

/**
 * F5-B: which loop a **debug** build uses, and how to switch it from adb.
 *
 * Release is not a case here: [get] is only called with [debuggable] true, and the host passes
 * `{ EngineChoice.Old }` otherwise, so a shipped APK cannot reach Mika by any route — no preference, no Intent, no
 * system property. That is the plan's rule (§2 F7: the default flips only after the device gate passes), expressed as
 * code rather than as a promise.
 *
 * Two sources, in this order, both debug-only:
 *
 *  1. **This launch's Intent**: `--es engine mika`. `loop/f7/run-case.sh --engine mika` uses it, so one case can be
 *     run against either loop without leaving state behind for the next case. Add `--ez enginePersist true` and the
 *     value is *also* stored, which is how adb sets the preference for later launches without any second channel.
 *  2. **A stored preference** (`SharedPreferences "debug"`, key `engine`), written by the `enginePersist` above or by
 *     the app's own developer switch. It is what a person testing the debug build wants: it survives a restart.
 *
 * The Intent wins over the stored value because it is the more specific statement, and without `enginePersist` it is
 * never persisted — so one case's engine does not leak into the next case's run.
 *
 * ### Switching a debug build from adb
 *
 *     # one run only
 *     adb shell am start -n dev.pocketagent.appui.proto/.MainActivity --es engine mika --ez skipWelcome true --es draft "…"
 *     # and leave it set for later launches
 *     adb shell am start -n dev.pocketagent.appui.proto/.MainActivity --es engine mika --ez enginePersist true
 *     # back to the shipped loop
 *     adb shell am start -n dev.pocketagent.appui.proto/.MainActivity --es engine old --ez enginePersist true
 */
object EnginePref {
    private const val PREFS = "debug"
    private const val KEY = "engine"

    /** The stored preference; [EngineChoice.Old] when absent or unreadable (a typo must not pick a loop). */
    fun stored(context: Context): EngineChoice {
        val raw = runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        }.getOrNull() ?: return EngineChoice.Old
        return parse(raw) ?: EngineChoice.Old
    }

    /** Stores a choice for later launches (debug only; the caller checks). */
    fun store(context: Context, choice: EngineChoice) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, choice.name).apply()
    }

    /**
     * A wire value as an [EngineChoice], or null for anything that is not one.
     *
     * Case-insensitive on purpose: `--es engine mika` (the shell form `run-case.sh` and a person both use),
     * `--engine=mika`, and a stored `Mika` all mean the same thing, and the enum's own capitalisation is nobody's
     * business but Kotlin's. An unknown value is null, not a default — the caller decides what absence means.
     */
    private fun parse(raw: String): EngineChoice? =
        EngineChoice.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }

    /**
     * This launch's choice: the Intent extra when present and valid, otherwise the stored value.
     *
     * An unknown value in either place is [EngineChoice.Old] — a typo picks the shipped loop, never an experimental
     * one, which is the same fail-closed direction the release gate uses.
     */
    fun forLaunch(context: Context, extra: String?, persist: Boolean = false): EngineChoice {
        val fromExtra = extra?.let(::parse)
        if (fromExtra != null) {
            if (persist) store(context, fromExtra)
            return fromExtra
        }
        return stored(context)
    }
}
