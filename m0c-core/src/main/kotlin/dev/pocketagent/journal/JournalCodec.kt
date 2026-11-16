package dev.pocketagent.journal

import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.asLong
import dev.pocketagent.contracts.json.asObject
import dev.pocketagent.contracts.json.asString
import dev.pocketagent.contracts.json.get
import dev.pocketagent.contracts.json.jsonObject
import dev.pocketagent.contracts.json.objectOrEmpty
import dev.pocketagent.contracts.json.stringOrNull

/** One JSONL line per [JournalEvent]. */
object JournalCodec {
    fun encode(event: JournalEvent): String =
        Json.stringify(
            jsonObject(
                "at" to JsonValue.JsonNumber(event.at.toDouble()),
                "taskId" to JsonValue.JsonString(event.taskId),
                "actionId" to (event.actionId?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                "stage" to JsonValue.JsonString(event.stage.wire),
                "detail" to JsonValue.JsonObject(
                    event.detail.entries.associateTo(linkedMapOf()) { (key, value) ->
                        key to JsonValue.JsonString(value)
                    },
                ),
            ),
        )

    fun decode(line: String): JournalEvent {
        val value = Json.parse(line)
        val detail = value.objectOrEmpty("detail").mapValues { (_, child) -> child.asString() }
        return JournalEvent(
            at = value["at"]?.asLong() ?: throw IllegalArgumentException("journal line missing 'at'"),
            taskId = value["taskId"]?.asString() ?: throw IllegalArgumentException("journal line missing 'taskId'"),
            actionId = value.stringOrNull("actionId"),
            stage = Stage.fromWire(
                value["stage"]?.asString() ?: throw IllegalArgumentException("journal line missing 'stage'"),
            ),
            detail = detail,
        )
    }

    /** Parses a map of string values only; used for compact test assertions. */
    fun decodeObject(line: String): Map<String, JsonValue> = Json.parse(line).asObject()
}
