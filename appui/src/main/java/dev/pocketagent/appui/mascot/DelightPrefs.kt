package dev.pocketagent.appui.mascot

import dev.pocketagent.secrets.KeyValueStore
import java.time.ZoneId
import java.util.UUID

/**
 * M13a: what the cat remembers between runs.
 *
 * Four kinds of state, each for a rule the table names:
 *  - **the switch** (`delight.enabled`, also a M04 setting, so the owner can turn it off by saying so);
 *  - **cooldowns** — the global 30 s and each trigger's own interval, stored as the moment the next one is allowed;
 *  - **the daily count** of *indirect* delights, with the date it belongs to (midnight resets it, a changed zone
 *    resets it to the local day, and neither needs a timer);
 *  - **one-shot markers** — which window (install, night, day, session) each windowed trigger was last used in.
 *
 * [decide] is the one call a screen needs: snapshot → [MascotDelightPolicy.choose] → record. Doing the recording
 * there, rather than leaving it to each caller, is what keeps "it fired, but the cooldown was never written" from
 * being a bug someone finds on a device.
 */
class DelightPrefs(private val store: KeyValueStore) {

    /** The owner's switch. On by default: the little answers existed before this file did. */
    var enabled: Boolean
        get() = store.get(KEY_ENABLED)?.toBooleanStrictOrNull() ?: true
        set(value) {
            store.put(KEY_ENABLED, value.toString())
        }

    /**
     * This install's identity, made once and kept.
     *
     * "First time ever" is per install, not per process: re-installing the app is a new arrival, and a killed
     * process is not.
     */
    val installId: String
        get() = store.get(KEY_INSTALL)?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().also {
            store.put(KEY_INSTALL, it)
        }

    /** A snapshot for [MascotDelightPolicy.choose], from the store and the phone facts the caller supplied. */
    fun options(gates: DelightGates, now: Long, zone: ZoneId = ZoneId.systemDefault()): DelightOptions =
        DelightOptions(
            enabled = enabled,
            foreground = gates.foreground,
            taskRunning = gates.taskRunning,
            waitingForOwner = gates.waitingForOwner,
            inCall = gates.inCall,
            reduceMotion = gates.reduceMotion,
            lowBattery = gates.lowBattery,
            zone = zone,
            installId = installId,
            sessionId = gates.sessionId,
            globalNextAt = store.get(KEY_NEXT_GLOBAL)?.toLongOrNull() ?: 0L,
            nextAt = DelightTrigger.entries.associateWith { trigger ->
                store.get(nextKey(trigger))?.toLongOrNull() ?: 0L
            },
            shownToday = store.get(KEY_SHOWN_COUNT)?.toIntOrNull() ?: 0,
            shownDay = store.get(KEY_SHOWN_DAY).orEmpty(),
            usedIn = DelightTrigger.entries.mapNotNull { trigger ->
                store.get(usedKey(trigger))?.let { trigger to it }
            }.toMap(),
        )

    /**
     * The whole flow, in the order it has to happen.
     *
     * The snapshot is read first, so a decision is one consistent view; the record is written only when something
     * was actually shown. Returns the delight so the caller can play it.
     */
    fun decide(
        event: DelightEvent,
        gates: DelightGates,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Delight? {
        val delight = MascotDelightPolicy.choose(event, options(gates, now, zone), now)
        if (delight != null) record(event.trigger, now, zone)
        return delight
    }

    /** Writes what a shown delight leaves behind: the global cooldown, the trigger's interval, the count, the marker. */
    fun record(trigger: DelightTrigger, now: Long, zone: ZoneId = ZoneId.systemDefault()) {
        store.put(KEY_NEXT_GLOBAL, (now + MascotDelightPolicy.GLOBAL_COOLDOWN_MS).toString())
        if (trigger.intervalMs > 0) store.put(nextKey(trigger), (now + trigger.intervalMs).toString())
        if (!trigger.direct) {
            val day = MascotDelightPolicy.dayKey(now, zone)
            val shown = if (store.get(KEY_SHOWN_DAY) == day) {
                store.get(KEY_SHOWN_COUNT)?.toIntOrNull() ?: 0
            } else {
                0
            }
            store.put(KEY_SHOWN_DAY, day)
            store.put(KEY_SHOWN_COUNT, (shown + 1).toString())
        }
        trigger.window?.let { window ->
            val options = options(DelightGates(sessionId = store.get(KEY_SESSION).orEmpty()), now, zone)
            store.put(usedKey(trigger), MascotDelightPolicy.windowKey(window, now, options))
        }
    }

    /** Forgets everything except the switch and the install identity: the page's "reset" and the tests. */
    fun reset() {
        DelightTrigger.entries.forEach { trigger ->
            store.remove(nextKey(trigger))
            store.remove(usedKey(trigger))
        }
        store.remove(KEY_NEXT_GLOBAL)
        store.remove(KEY_SHOWN_DAY)
        store.remove(KEY_SHOWN_COUNT)
    }

    private fun nextKey(trigger: DelightTrigger) = "$KEY_NEXT_PREFIX${trigger.wire}"
    private fun usedKey(trigger: DelightTrigger) = "$KEY_USED_PREFIX${trigger.wire}"

    companion object {
        /** The file the app's switch and bookkeeping live in; the M04 port writes the same one. */
        const val PREFS = "mascot_delight"
        const val KEY_ENABLED = "enabled"

        private const val KEY_INSTALL = "install_id"
        private const val KEY_SESSION = "session_id"
        private const val KEY_NEXT_GLOBAL = "next.global"
        private const val KEY_NEXT_PREFIX = "next."
        private const val KEY_USED_PREFIX = "used."
        private const val KEY_SHOWN_DAY = "shown.day"
        private const val KEY_SHOWN_COUNT = "shown.count"
    }
}

/**
 * The phone's state, as the caller reads it once per attempted delight.
 *
 * A data class rather than a lambda set because it is a snapshot: mid-decision nothing should be able to change
 * under the policy, and the tests pass exactly what a device would.
 */
data class DelightGates(
    val foreground: Boolean = true,
    val taskRunning: Boolean = false,
    val waitingForOwner: Boolean = false,
    val inCall: Boolean = false,
    val reduceMotion: Boolean = false,
    val lowBattery: Boolean = false,
    /** This session's identity, so "once per session" starts over with a new conversation. */
    val sessionId: String = "",
)
