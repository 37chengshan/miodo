package dev.pocketagent.trigger

import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.asObject
import dev.pocketagent.contracts.json.get
import dev.pocketagent.contracts.json.jsonArray
import dev.pocketagent.contracts.json.jsonObject

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — how a plan and its ledger are written to disk.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/task/FileTriggerStore.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * The edit of substance: Mika kept the main file in an older schema and put the newer fields in a
 * `.conditions` sidecar chosen by the main file's hash, so an older release could still read the file.
 * There is no older release of this app, so a single file holds the whole plan and [VERSION] is the only
 * thing that would ever have to change. Encode/decode are the same rules otherwise, and a file that cannot
 * be read is set aside rather than overwritten (see [FileTriggerStore]).
 */

/**
 * Plans and their ledger as one JSON document:
 *
 * ```json
 * {"version":1,"triggers":[{...}],"windows":[{...}]}
 * ```
 *
 * A missing field means the Kotlin default, so a document written by an older build of this app still reads.
 */
object TriggerCodec {

    /** Bumped only when the format changes in a way older builds cannot read. */
    const val VERSION = 1

    fun encode(snapshot: TriggerSnapshot): String = Json.stringify(
        jsonObject(
            "version" to JsonValue.JsonNumber(VERSION.toDouble()),
            "triggers" to jsonArray(snapshot.triggers.map(::encodeTrigger)),
            "windows" to jsonArray(snapshot.windows.map(::encodeWindow)),
        ),
    )

    /** Null when the text is not this format at all; a document with a bad entry drops that entry, not the file. */
    fun decode(text: String): TriggerSnapshot? {
        val root = runCatching { Json.parse(text) as? JsonValue.JsonObject }.getOrNull() ?: return null
        val version = (root.fields["version"] as? JsonValue.JsonNumber)?.value?.toInt() ?: VERSION
        require(version <= VERSION) { "plans were written by a newer version: $version" }
        val triggers = (root.fields["triggers"] as? JsonValue.JsonArray)?.items.orEmpty()
            .mapNotNull { runCatching { decodeTrigger(it) }.getOrNull() }
        val windows = (root.fields["windows"] as? JsonValue.JsonArray)?.items.orEmpty()
            .mapNotNull { runCatching { decodeWindow(it) }.getOrNull() }
        return TriggerSnapshot(triggers, windows)
    }

    private fun encodeTrigger(t: TriggerDefinition): JsonValue = jsonObject(
        "id" to JsonValue.JsonString(t.id),
        "threadId" to JsonValue.JsonString(t.threadId),
        "goal" to JsonValue.JsonString(t.goal),
        "nextAtMs" to number(t.nextAtMs),
        "intervalMs" to t.intervalMs.orNull(),
        "conditionGoal" to t.conditionGoal.orNull(),
        "enabled" to JsonValue.JsonBoolean(t.enabled),
        "idleOnly" to JsonValue.JsonBoolean(t.idleOnly),
        "lastConditionMet" to t.lastConditionMet.orNull(),
        "reminderText" to t.reminderText.orNull(),
        "calendarTime" to t.calendarTime.orNull(),
        "calendarZone" to t.calendarZone.orNull(),
        "calendarDays" to jsonArray(t.calendarDays.map { JsonValue.JsonNumber(it.toDouble()) }),
        "notifyWhen" to JsonValue.JsonString(t.notifyWhen.wire),
        "cooldownMs" to t.cooldownMs.orNull(),
        "lastValue" to t.lastValue.orNull(),
        "baselineValue" to t.baselineValue.orNull(),
        "baselineAtMs" to t.baselineAtMs.orNull(),
        "lastFiredAtMs" to t.lastFiredAtMs.orNull(),
        "calendarTimes" to jsonArray(t.calendarTimes.map { JsonValue.JsonString(it) }),
        // Written only when set, so a document from a plan that has no app is byte-identical to what the previous
        // build wrote: an unchanged prefix is what makes "an upgrade changed nothing" checkable by diff.
        "targetPkg" to t.targetPkg.orNull(),
        "source" to JsonValue.JsonString(t.source.name),
    )

    private fun decodeTrigger(value: JsonValue): TriggerDefinition {
        val o = value.asObject()
        return TriggerDefinition(
            id = o.string("id"),
            threadId = o.string("threadId"),
            goal = o.string("goal"),
            nextAtMs = o.long("nextAtMs"),
            intervalMs = o.longOrNull("intervalMs"),
            conditionGoal = o.stringOrNull("conditionGoal"),
            enabled = o.bool("enabled", true),
            idleOnly = o.bool("idleOnly", false),
            lastConditionMet = o.boolOrNull("lastConditionMet"),
            reminderText = o.stringOrNull("reminderText"),
            calendarTime = o.stringOrNull("calendarTime"),
            calendarZone = o.stringOrNull("calendarZone"),
            calendarDays = (o["calendarDays"] as? JsonValue.JsonArray)?.items.orEmpty()
                .mapNotNull { (it as? JsonValue.JsonNumber)?.value?.toInt() },
            notifyWhen = o.stringOrNull("notifyWhen")?.let(ConditionNotify::ofWire) ?: ConditionNotify.BecomesMet,
            cooldownMs = o.longOrNull("cooldownMs")?.takeIf { it > 0 },
            lastValue = o.stringOrNull("lastValue"),
            baselineValue = o.stringOrNull("baselineValue"),
            baselineAtMs = o.longOrNull("baselineAtMs"),
            lastFiredAtMs = o.longOrNull("lastFiredAtMs"),
            calendarTimes = (o["calendarTimes"] as? JsonValue.JsonArray)?.items.orEmpty()
                .mapNotNull { (it as? JsonValue.JsonString)?.value },
            // A missing key is "no app": every plan written before TOOLS-1124 has none, and dropping those plans on
            // upgrade would be the owner's schedules disappearing.
            targetPkg = o.stringOrNull("targetPkg"),
            source = TriggerSource.entries.firstOrNull { it.name == o.stringOrNull("source") } ?: TriggerSource.Model,
        )
    }

    private fun encodeWindow(w: TriggerWindow): JsonValue = jsonObject(
        "triggerId" to JsonValue.JsonString(w.triggerId),
        "dueAtMs" to number(w.dueAtMs),
        "claimedAtMs" to number(w.claimedAtMs),
        "missedIntervals" to number(w.missedIntervals),
        "state" to JsonValue.JsonString(w.state.name),
        "reason" to w.reason.orNull(),
    )

    private fun decodeWindow(value: JsonValue): TriggerWindow {
        val o = value.asObject()
        return TriggerWindow(
            triggerId = o.string("triggerId"),
            dueAtMs = o.long("dueAtMs"),
            claimedAtMs = o.long("claimedAtMs"),
            missedIntervals = o.longOrNull("missedIntervals") ?: 0L,
            state = TriggerWindowState.entries.firstOrNull { it.name == o.stringOrNull("state") }
                ?: TriggerWindowState.Unknown,
            reason = o.stringOrNull("reason"),
        )
    }

    private fun number(value: Long): JsonValue = JsonValue.JsonNumber(value.toDouble())

    private fun Long?.orNull(): JsonValue = this?.let(::number) ?: JsonValue.JsonNull

    private fun String?.orNull(): JsonValue = this?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull

    private fun Boolean?.orNull(): JsonValue = this?.let { JsonValue.JsonBoolean(it) } ?: JsonValue.JsonNull

    private fun Map<String, JsonValue>.string(key: String): String =
        stringOrNull(key) ?: throw IllegalArgumentException("plan field '$key' is missing")

    private fun Map<String, JsonValue>.stringOrNull(key: String): String? =
        (this[key] as? JsonValue.JsonString)?.value

    private fun Map<String, JsonValue>.long(key: String): Long =
        longOrNull(key) ?: throw IllegalArgumentException("plan field '$key' is missing")

    private fun Map<String, JsonValue>.longOrNull(key: String): Long? =
        (this[key] as? JsonValue.JsonNumber)?.value?.toLong()

    private fun Map<String, JsonValue>.bool(key: String, fallback: Boolean): Boolean =
        (this[key] as? JsonValue.JsonBoolean)?.value ?: fallback

    private fun Map<String, JsonValue>.boolOrNull(key: String): Boolean? =
        (this[key] as? JsonValue.JsonBoolean)?.value
}
