/*
 * W4b: where routes live.
 *
 * One file per app directory, written the way every other record in this repository is written: to a temporary file,
 * then renamed, so a process killed mid-write never leaves a half-file that reads as a route with half its steps.
 *
 * The rules this file implements, each with the reason it exists:
 *  - **a route that does not parse is moved aside, not deleted.** It is renamed with `.bad`, which keeps it for the
 *    person who wants to know why, and keeps it out of the directory the app reads. Deleting it would destroy the only
 *    copy of a route the owner recorded by hand.
 *  - **no parameter values on disk**; see `Routines.kt`. That is why the format has `params` as names only, and why
 *    there is no field to put a value in.
 *  - **the file carries a version.** A format change that a later commit makes must not read a newer file as a valid
 *    old one.
 */
package dev.pocketagent.routines

import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.arrayOrEmpty
import dev.pocketagent.contracts.json.get
import dev.pocketagent.contracts.json.jsonArray
import dev.pocketagent.contracts.json.jsonObject
import dev.pocketagent.contracts.json.stringOrNull
import java.io.File

/**
 * the owner's saved routes, one directory per app.
 */
class RoutineStore(
    private val root: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Every readable route, newest first. Unreadable ones are moved aside by [load], not returned. */
    fun all(): List<Routine> = appDirs().flatMap { load(it) }

    /** The routes in one app, newest first. */
    fun inApp(pkg: String): List<Routine> = load(dirFor(pkg))

    /** Saves (or replaces) one route. Returns false when the file could not be written at all. */
    fun save(routine: Routine): Boolean {
        val dir = dirFor(routine.appPackage)
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val file = File(dir, fileFor(routine))
        return try {
            writeAtomically(file, encode(routine))
            true
        } catch (e: java.io.IOException) {
            false
        }
    }

    /** Drops one route. Returns whether there was a file to drop. */
    fun delete(pkg: String, id: String): Boolean = File(dirFor(pkg), "$id.json").delete()

    /**
     * Records the outcome of one replay, which is what makes a route stale.
     *
     * Reads the route back first so a concurrent edit is not silently overwritten with a stale copy; when the file is
     * gone (the owner deleted it) this does nothing, because a run that finished after the delete should not
     * resurrect it.
     */
    fun recordRun(pkg: String, id: String, succeeded: Boolean, step: Int?, reason: RoutineStopReason?): Routine? {
        val current = loadOne(File(dirFor(pkg), "$id.json")) ?: return null
        val next = current.recordRun(succeeded, step, reason, nowMs = clock())
        return if (save(next)) next else null
    }

    /** The single route with [id] anywhere, or null. */
    fun find(id: String): Routine? = appDirs().firstNotNullOfOrNull { dir ->
        loadOne(File(dir, "$id.json"))
    }

    // ---------------------------------------------------------------- files

    private fun appDirs(): List<File> =
        root.listFiles { file -> file.isDirectory }?.toList().orEmpty()

    private fun dirFor(pkg: String): File = File(root, pkg.replace('/', '_'))

    /** [id] is already unique; the file name adds nothing and would only have to be kept in sync. */
    private fun fileFor(routine: Routine): String = "${routine.id}.json"

    private fun load(dir: File): List<Routine> {
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { loadOne(it) }.sortedByDescending { it.updatedAt }
    }

    /**
     * One file, or null when it is not a route.
     *
     * A file that does not decode is **moved aside**: renamed to `.bad` with a timestamp so a second corruption does
     * not overwrite the first. The move is best-effort — a file that cannot be renamed is simply not read, which is
     * the same outcome for the caller.
     */
    private fun loadOne(file: File): Routine? {
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (e: java.io.IOException) {
            return null
        }
        val decoded = try {
            decode(text)
        } catch (e: Exception) {
            null
        }
        if (decoded != null) return decoded
        // Unreadable for any reason - a truncated write, a newer format, a hand edit - is set aside. `decode` answers
        // null rather than throwing for a format it does not recognise, so both spellings of "not a route" end here.
        val aside = File(file.parentFile, "${file.nameWithoutExtension}.${clock()}.bad")
        file.renameTo(aside)
        return null
    }

    // ---------------------------------------------------------------- format

    /*
     * The JSON tree is this repository's own (`dev.pocketagent.contracts.json`), not a serialization library: it is
     * what every other record in this module uses, and it keeps the stored shape visible in one place instead of
     * spread across annotations.
     */

    private fun encode(routine: Routine): String = Json.stringify(
        jsonObject(
            "version" to number(VERSION),
            "id" to JsonValue.JsonString(routine.id),
            "name" to JsonValue.JsonString(routine.name),
            "app" to JsonValue.JsonString(routine.appPackage),
            "title" to JsonValue.JsonString(routine.targetTitle),
            "steps" to jsonArray(routine.steps.map(::encodeStep)),
            // Names only. A value here would be the recipient or the message body.
            "params" to jsonArray(routine.params.map { JsonValue.JsonString(it) }),
            "runs" to number(routine.runs),
            "failuresInARow" to number(routine.failuresInARow),
            "createdAt" to number(routine.createdAt),
            "updatedAt" to number(routine.updatedAt),
        ).let { base ->
            var obj = base
            routine.lastStopStep?.let { obj = obj.plus("lastStopStep", number(it)) }
            routine.lastStopReason?.let { obj = obj.plus("lastStopReason", JsonValue.JsonString(it)) }
            obj
        },
    )

    private fun encodeStep(step: RoutineStep): JsonValue = jsonObject(
        *buildList {
            add("action" to JsonValue.JsonString(step.action))
            step.target?.let { add("target" to encodeTarget(it)) }
            step.text?.let { add("text" to JsonValue.JsonString(it)) }
            if (step.expect.isNotEmpty()) add("expect" to jsonArray(step.expect.map { JsonValue.JsonString(it) }))
        }.toTypedArray(),
    )

    private fun encodeTarget(target: RoutineTarget): JsonValue = jsonObject(
        *buildList {
            add("role" to JsonValue.JsonString(target.role))
            target.label?.let { add("label" to JsonValue.JsonString(it)) }
            target.identifier?.let { add("identifier" to JsonValue.JsonString(it)) }
            if (target.hasPlace) {
                add("x" to number(target.xFraction))
                add("y" to number(target.yFraction))
            }
        }.toTypedArray(),
    )

    /** Null when the text is not a route this build can read; the caller sets the file aside. */
    fun decode(text: String): Routine? {
        val root = runCatching { Json.parse(text) }.getOrNull() ?: return null
        val version = (root["version"] as? JsonValue.JsonNumber)?.value?.toInt() ?: return null
        if (version != VERSION) return null
        val steps = root.arrayOrEmpty("steps").mapNotNull { element ->
            runCatching { decodeStep(element) }.getOrNull()
        }
        // A route whose steps all failed to read is not a route; the file is set aside rather than offered empty.
        if (steps.isEmpty()) return null
        return Routine(
            id = root.stringOrNull("id") ?: return null,
            name = root.stringOrNull("name").orEmpty(),
            appPackage = root.stringOrNull("app").orEmpty(),
            targetTitle = root.stringOrNull("title").orEmpty(),
            steps = steps,
            params = root.arrayOrEmpty("params").mapNotNull { (it as? JsonValue.JsonString)?.value },
            runs = (root["runs"] as? JsonValue.JsonNumber)?.value?.toInt() ?: 0,
            failuresInARow = (root["failuresInARow"] as? JsonValue.JsonNumber)?.value?.toInt() ?: 0,
            lastStopStep = (root["lastStopStep"] as? JsonValue.JsonNumber)?.value?.toInt(),
            lastStopReason = root.stringOrNull("lastStopReason"),
            createdAt = (root["createdAt"] as? JsonValue.JsonNumber)?.value?.toLong() ?: 0L,
            updatedAt = (root["updatedAt"] as? JsonValue.JsonNumber)?.value?.toLong() ?: 0L,
        )
    }

    private fun decodeStep(element: JsonValue): RoutineStep = RoutineStep(
        action = element.stringOrNull("action") ?: throw IllegalArgumentException("step has no action"),
        target = (element["target"] as? JsonValue.JsonObject)?.fields?.let { fields ->
            RoutineTarget(
                role = (fields["role"] as? JsonValue.JsonString)?.value.orEmpty(),
                label = (fields["label"] as? JsonValue.JsonString)?.value,
                identifier = (fields["identifier"] as? JsonValue.JsonString)?.value,
                xFraction = (fields["x"] as? JsonValue.JsonNumber)?.value ?: -1.0,
                yFraction = (fields["y"] as? JsonValue.JsonNumber)?.value ?: -1.0,
            )
        },
        text = element.stringOrNull("text"),
        expect = element.arrayOrEmpty("expect").mapNotNull { (it as? JsonValue.JsonString)?.value },
    )

    private fun number(value: Long): JsonValue.JsonNumber = JsonValue.JsonNumber(value.toDouble())

    private fun number(value: Int): JsonValue.JsonNumber = JsonValue.JsonNumber(value.toDouble())

    private fun number(value: Double): JsonValue.JsonNumber = JsonValue.JsonNumber(value)

    private fun JsonValue.JsonObject.plus(key: String, value: JsonValue): JsonValue.JsonObject =
        JsonValue.JsonObject(LinkedHashMap(fields).also { it[key] = value })

    companion object {
        const val VERSION = 1

        /**
         * Writes through a temporary file in the same directory, then renames over the target.
         *
         * Same directory so the rename is on one filesystem and therefore atomic. [File.renameTo] over an existing file
         * is a replace on POSIX; elsewhere the fallback deletes first, so the window is one syscall rather than the
         * length of a write.
         */
        fun writeAtomically(target: File, text: String) {
            val temp = File(target.parentFile, "${target.name}.tmp")
            temp.writeText(text)
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    temp.delete()
                    throw java.io.IOException("could not replace ${target.name}")
                }
            }
        }
    }
}
