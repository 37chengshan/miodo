package dev.pocketagent.m0c

import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.arrayOrEmpty
import dev.pocketagent.contracts.json.asArray
import dev.pocketagent.contracts.json.asInt
import dev.pocketagent.contracts.json.asString
import dev.pocketagent.contracts.json.get
import dev.pocketagent.contracts.json.stringOrNull
import dev.pocketagent.engine.Mutations
import java.io.File

/** Read-only access to the coordinator's oracle. */
object OracleSpec {
    private val loaded: JsonValue by lazy {
        val path = System.getProperty("t5.scenarios")
            ?: error("system property t5.scenarios is not set (run through Gradle)")
        Json.parse(File(path).readText())
    }

    fun root(): JsonValue = loaded

    fun scenarios(): List<JsonValue> =
        loaded["scenarios"]?.asArray() ?: error("oracle has no scenarios")

    fun scenario(id: String): JsonValue =
        scenarios().firstOrNull { it.stringOrNull("id") == id }
            ?: error("oracle has no scenario $id")

    fun mutationNames(): List<String> =
        (loaded["mutations"] as JsonValue.JsonObject).fields.keys.filter { it != "_doc" }

    fun mutationIds(name: String): List<String> =
        (loaded["mutations"]?.get(name) as? JsonValue.JsonArray)?.items?.map { it.asString() }
            ?: error("oracle has no mutation $name")

    fun mutationsFor(name: String): Mutations =
        when (name) {
            "skipRecheck" -> Mutations(skipRecheck = true)
            "skipTokenConsume" -> Mutations(skipTokenConsume = true)
            "skipStopCheck" -> Mutations(skipStopCheck = true)
            "skipEpochCheck" -> Mutations(skipEpochCheck = true)
            "skipSubtreeSensitivity" -> Mutations(skipSubtreeSensitivity = true)
            "skipEnqueueRevalidate" -> Mutations(skipEnqueueRevalidate = true)
            "allowReinjectOnMissingAck" -> Mutations(allowReinjectOnMissingAck = true)
            "lenientReconcile" -> Mutations(lenientReconcile = true)
            "wallClockExpiry" -> Mutations(wallClockExpiry = true)
            "unknownSemanticsAsSafe" -> Mutations(unknownSemanticsAsSafe = true)
            "validateBeforePreparation" -> Mutations(validateBeforePreparation = true)
            "editorActionAnyRole" -> Mutations(editorActionAnyRole = true)
            "nullRevalidateForSafe" -> Mutations(nullRevalidateForSafe = true)
            "anyHitLabelMakesSafe" -> Mutations(anyHitLabelMakesSafe = true)
            "capturedEpoch" -> Mutations(capturedEpoch = true)
            "cachedPrepCoordinates" -> Mutations(cachedPrepCoordinates = true)
            "waitUnderCommitLock" -> Mutations(waitUnderCommitLock = true)
            else -> error("unknown mutation $name")
        }

    fun requiredStages(spec: JsonValue): List<Stage> =
        spec.arrayOrEmpty("journal").map { Stage.fromWire(it.asString()) }

    fun forbiddenStages(spec: JsonValue): List<Stage> =
        spec.arrayOrEmpty("forbidden").map { Stage.fromWire(it.asString()) }
}
