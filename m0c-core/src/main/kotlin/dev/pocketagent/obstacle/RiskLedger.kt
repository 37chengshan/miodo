package dev.pocketagent.obstacle

import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.jsonArray
import dev.pocketagent.contracts.json.jsonObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/*
 * Portions derived from HKUDS/PhoneGo (MIT) — remembering which apps answered with a security check.
 *
 *   Source:   https://github.com/HKUDS/PhoneGo
 *   Commit:   c46fc0b (see third_party/phonego/LICENSE)
 *   Files:    phoneagent/risk.py
 *   Licence:  MIT, Copyright (c) 2024 xuyifan-0731, Copyright (c) 2025 yangqin-jiang
 *
 * Edits, each stated where it happens: the decay is a duration the caller passes (the class owns no clock);
 * "serious" (PhoneGo's SERIOUS_COUNT, a third challenge means it was not bad luck) is answered by [isSerious]
 * instead of being folded into [shouldAvoid]; and the JSON is written through this module's own tree, with the
 * same temp-file + fsync + atomic replace the rest of this module uses.
 *
 * Why a cooldown at all: an app that has answered automation with a captcha is exactly the app where repeating
 * the same taps in the same rhythm is the thing being objected to. Being asked for a person is not a failure of
 * the task — it is a fact about that app for a while, and the next attempt should go to the owner immediately
 * instead of spending a run on the same wall.
 */

/**
 * What one package's record says.
 *
 * [count] is how many times a challenge was seen, [lastAtMs] when it was last seen, and [untilMs] when the record
 * stops meaning anything. [permanent] is a mark the owner made by hand, which never expires: they know the app
 * better than a timer does.
 */
data class RiskRecord(
    val packageName: String,
    val count: Int = 0,
    val lastAtMs: Long = 0L,
    val untilMs: Long = 0L,
    val permanent: Boolean = false,
    val note: String? = null,
)

/** Where the records live; a test passes an in-memory one. */
interface RiskStore {
    fun load(): List<RiskRecord>
    fun save(records: List<RiskRecord>)
}

/** In-memory store: the default dependency, and what a preview or a test uses. */
class MemoryRiskStore(initial: List<RiskRecord> = emptyList()) : RiskStore {
    private var records = initial.toList()

    @Synchronized override fun load(): List<RiskRecord> = records

    @Synchronized override fun save(records: List<RiskRecord>) {
        this.records = records.toList()
    }
}

/**
 * The records in one file, replaced atomically. A file that cannot be read is set aside as `.corrupt` and
 * treated as empty: losing a cooldown is cheap, and overwriting a file somebody may still want is not.
 */
class FileRiskStore(private val file: File) : RiskStore {

    @Synchronized override fun load(): List<RiskRecord> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val root = Json.parse(file.readText()) as? JsonValue.JsonArray ?: error("risk file is not an array")
            root.items.mapNotNull { element ->
                val o = (element as? JsonValue.JsonObject)?.fields ?: return@mapNotNull null
                RiskRecord(
                    packageName = (o["package"] as? JsonValue.JsonString)?.value ?: return@mapNotNull null,
                    count = (o["count"] as? JsonValue.JsonNumber)?.value?.toInt() ?: 0,
                    lastAtMs = (o["lastAtMs"] as? JsonValue.JsonNumber)?.value?.toLong() ?: 0L,
                    untilMs = (o["untilMs"] as? JsonValue.JsonNumber)?.value?.toLong() ?: 0L,
                    permanent = (o["permanent"] as? JsonValue.JsonBoolean)?.value ?: false,
                    note = (o["note"] as? JsonValue.JsonString)?.value,
                )
            }.distinctBy { it.packageName }
        }.getOrElse {
            runCatching {
                file.copyTo(File(file.parentFile, file.name + ".corrupt"), overwrite = true)
            }
            emptyList()
        }
    }

    @Synchronized override fun save(records: List<RiskRecord>) {
        file.parentFile?.mkdirs()
        val text = Json.stringify(
            jsonArray(
                records.map { r ->
                    jsonObject(
                        "package" to JsonValue.JsonString(r.packageName),
                        "count" to JsonValue.JsonNumber(r.count.toDouble()),
                        "lastAtMs" to JsonValue.JsonNumber(r.lastAtMs.toDouble()),
                        "untilMs" to JsonValue.JsonNumber(r.untilMs.toDouble()),
                        "permanent" to JsonValue.JsonBoolean(r.permanent),
                        "note" to (r.note?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                    )
                },
            ),
        )
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        runCatching {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.getOrElse {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }
}

/**
 * Which apps have asked for a person, and what that means for the next task.
 *
 * A challenge is not an error: it is a fact about the app that decays. The rules are PhoneGo's, and they are
 * about honesty more than caution — telling the owner "this app will probably ask you to verify" is more useful
 * than running into the same wall again, and a record that outlives its evidence is worse than none.
 */
class RiskLedger(
    private val store: RiskStore,
    /** How long a challenge keeps an app on the list. Seven days: a challenge a month ago is not this app. */
    private val decayMs: Long = RISK_DAYS_MS,
) {
    /** Notes that [packageName] asked for a verification, and returns the new record. */
    @Synchronized
    fun record(packageName: String, nowMs: Long): RiskRecord? {
        if (packageName.isBlank()) return null
        val all = store.load()
        val previous = all.firstOrNull { it.packageName == packageName }
        val next = RiskRecord(
            packageName = packageName,
            count = (previous?.count ?: 0) + 1,
            lastAtMs = nowMs,
            untilMs = nowMs + decayMs,
            permanent = previous?.permanent ?: false,
            note = previous?.note,
        )
        store.save(all.filterNot { it.packageName == packageName } + next)
        return next
    }

    /** The owner put this app on the list by hand; that mark never expires. */
    @Synchronized
    fun mark(packageName: String, nowMs: Long, note: String? = null): RiskRecord? {
        if (packageName.isBlank()) return null
        val all = store.load()
        val next = RiskRecord(
            packageName = packageName,
            count = all.firstOrNull { it.packageName == packageName }?.count ?: 0,
            lastAtMs = nowMs,
            untilMs = Long.MAX_VALUE,
            permanent = true,
            note = note,
        )
        store.save(all.filterNot { it.packageName == packageName } + next)
        return next
    }

    /**
     * Whether the next task should hand this app over instead of trying it automatically.
     *
     * True for a hand mark at any time, and for a challenge inside [decayMs] — measured from the challenge, not
     * from the record's [RiskRecord.untilMs], so a clock that moved backwards cannot extend it.
     */
    @Synchronized
    fun shouldAvoid(packageName: String, nowMs: Long): Boolean {
        val record = store.load().firstOrNull { it.packageName == packageName } ?: return false
        if (record.permanent) return true
        // "Nothing recorded" is no count, not a zero timestamp: a caller may measure from any epoch (a test starts
        // at 0), and reading 0 as "never" would make the first challenge unrecordable.
        if (record.count <= 0) return false
        val last = record.lastAtMs
        // A record stamped in the future (the clock was set back) says nothing about now, and is not evidence.
        if (nowMs < last) return false
        return nowMs - last <= decayMs
    }

    /**
     * Whether this app has been challenged enough to stop being retried automatically for as long as the record
     * lasts. PhoneGo's SERIOUS_COUNT: the second challenge was not bad luck.
     */
    @Synchronized
    fun isSerious(packageName: String, nowMs: Long): Boolean {
        if (!shouldAvoid(packageName, nowMs)) return false
        val record = store.load().firstOrNull { it.packageName == packageName } ?: return false
        return record.permanent || record.count >= SERIOUS_COUNT
    }

    @Synchronized
    fun get(packageName: String): RiskRecord? = store.load().firstOrNull { it.packageName == packageName }

    /** Every current record (a settings page can offer to clear them), oldest challenge first. */
    @Synchronized
    fun all(nowMs: Long): List<RiskRecord> = store.load()
        .filter { it.permanent || (it.lastAtMs <= nowMs && nowMs - it.lastAtMs <= decayMs) }
        .sortedBy { it.lastAtMs }

    /** Forgets [packageName] — the owner's "try it again". */
    @Synchronized
    fun clear(packageName: String) {
        val all = store.load()
        if (all.none { it.packageName == packageName }) return
        store.save(all.filterNot { it.packageName == packageName })
    }

    companion object {
        const val RISK_DAYS_MS = 7L * 24 * 60 * 60 * 1000

        /** Challenged this many times, an app is not retried automatically until the record ages out. */
        const val SERIOUS_COUNT = 3
    }
}
