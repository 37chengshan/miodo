package dev.pocketagent.trigger

import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The file-backed store and its codec. Mika's own tests covered the same rules through `FileTriggerStore`
 * with a `.conditions` sidecar; the assertions here are rewritten for one file, and the rules they pin are
 * unchanged: a claim reaches the disk before it is returned, a corrupt file is set aside, and a save that
 * fails does not leave memory claiming more than the disk holds.
 */
class FileTriggerStoreTest {

    private fun withTempDir(body: (java.io.File) -> Unit) {
        val dir = Files.createTempDirectory("pocket-triggers").toFile()
        try {
            body(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun plan(id: String = "plan", at: Long = 1_000) =
        TriggerDefinition(id, "thread", "do the thing", at)

    @Test
    fun roundTripsEveryStoredField() = withTempDir { dir ->
        val file = dir.resolve("triggers.json")
        val full = TriggerDefinition(
            "full", "thread", "check the price", 5_000,
            intervalMs = 60_000,
            conditionGoal = "below 620",
            enabled = false,
            idleOnly = true,
            lastConditionMet = true,
            notifyWhen = ConditionNotify.EachTimeMet,
            cooldownMs = 3_600_000,
            lastValue = "640",
            baselineValue = "700",
            baselineAtMs = 4_000,
            lastFiredAtMs = 3_000,
            source = TriggerSource.External,
        )
        val calendar = TriggerDefinition(
            "calendar", "thread", "weekly", 9_000,
            calendarTime = "08:00", calendarTimes = listOf("08:00", "20:00"),
            calendarZone = "Asia/Shanghai", calendarDays = listOf(1, 5),
            source = TriggerSource.User,
        )
        FileTriggerStore(file).also {
            it.upsert(full)
            it.upsert(calendar)
        }
        val reopened = FileTriggerStore(file)
        assertEquals(full, reopened.get("full"))
        assertEquals(calendar, reopened.get("calendar"))
        assertEquals(listOf("full", "calendar"), reopened.all().map { it.id })

        // A claim, then a reopen: the window and the advanced next time both survive. (`full` is paused, so the
        // claim belongs to an enabled plan.)
        reopened.upsert(plan("due", at = 5_000))
        val claimed = reopened.claimDue(5_000).single()
        assertEquals(claimed, FileTriggerStore(file).windows().single())
        assertEquals("due:5000", claimed.key)
    }

    @Test
    fun theLedgerStatesSurviveAReopen() = withTempDir { dir ->
        val file = dir.resolve("triggers.json")
        val store = FileTriggerStore(file)
        store.upsert(plan())
        store.claimDue(1_000)
        store.mark("plan:1000", TriggerWindowState.Skipped, CONDITION_NOT_MET)
        val window = FileTriggerStore(file).windows().single()
        assertEquals(TriggerWindowState.Skipped, window.state)
        assertEquals(CONDITION_NOT_MET, window.reason)
    }

    @Test
    fun aClaimIsOnDiskBeforeItIsReturned() = withTempDir { dir ->
        val file = dir.resolve("triggers.json")
        val store = FileTriggerStore(file)
        store.upsert(plan())
        val window = store.claimDue(1_000).single()
        // Nothing was marked yet; a fresh reader must still see the claim, or a restart would run the slot again.
        assertEquals(TriggerWindowState.Claimed, FileTriggerStore(file).windows().single().state)
        assertEquals(window.key, FileTriggerStore(file).windows().single().key)
        // And the same slot cannot be claimed twice.
        assertTrue(store.claimDue(1_000).isEmpty())
    }

    @Test
    fun aCorruptFileIsSetAsideAndTheNextSaveStillWorks() = withTempDir { dir ->
        val file = dir.resolve("triggers.json")
        file.writeText("not json")
        val store = FileTriggerStore(file)
        assertTrue(store.all().isEmpty())
        assertTrue(store.windows().isEmpty())
        // The unreadable file is kept, not overwritten by the empty queue.
        assertTrue(dir.listFiles().orEmpty().any { it.name == "triggers.json.corrupt" })
        store.upsert(plan())
        assertEquals(listOf("plan"), FileTriggerStore(file).all().map { it.id })
    }

    @Test
    fun oneBadEntryDoesNotLoseTheRestOfTheFile() = withTempDir { dir ->
        val file = dir.resolve("triggers.json")
        file.writeText(
            """
            {"version":1,"triggers":[
              {"id":"good","threadId":"t","goal":"g","nextAtMs":100},
              {"id":"","threadId":"t","goal":"g","nextAtMs":100}
            ],"windows":[]}
            """.trimIndent(),
        )
        assertEquals(listOf("good"), FileTriggerStore(file).all().map { it.id })
    }

    @Test
    fun aFileFromANewerVersionIsRefusedRatherThanMisread() = withTempDir { dir ->
        val file = dir.resolve("triggers.json")
        file.writeText("""{"version":99,"triggers":[],"windows":[]}""")
        val store = FileTriggerStore(file)
        assertTrue(store.all().isEmpty())
        assertTrue(dir.listFiles().orEmpty().any { it.name == "triggers.json.corrupt" })
    }

    @Test
    fun aFailedSaveRollsMemoryBackSoNothingIsClaimedThatIsNotOnDisk() = withTempDir { dir ->
        // The file's parent is a regular file, so every write fails for a reason no file system can avoid.
        dir.resolve("no-such-dir").writeText("occupied")
        val file = dir.resolve("no-such-dir/triggers.json")
        val store = FileTriggerStore(file)
        assertFailsWith<Exception> { store.upsert(plan()) }
        assertNull(store.get("plan"))
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun deliveredOneShotsAreRetiredAndTheirLedgerWithThem() = withTempDir { dir ->
        val file = dir.resolve("triggers.json")
        val store = FileTriggerStore(file)
        store.upsert(plan())
        store.claimDue(1_000)
        store.mark("plan:1000", TriggerWindowState.Delivered)
        store.retireDeliveredOneShots()
        assertNull(store.get("plan"))
        assertTrue(store.windows().isEmpty())
        assertTrue(FileTriggerStore(file).all().isEmpty())
    }

    @Test
    fun encodeDecodeKeepsOrderAndDefaults() {
        val snapshot = TriggerSnapshot(listOf(plan("a"), plan("b", 2_000)), emptyList())
        val decoded = TriggerCodec.decode(TriggerCodec.encode(snapshot))!!
        assertEquals(snapshot, decoded)
        // A minimal document takes the defaults rather than failing.
        val minimal = TriggerCodec.decode("""{"version":1,"triggers":[{"id":"x","threadId":"t","goal":"g","nextAtMs":1}],"windows":[]}""")!!
        assertEquals(TriggerSource.Model, minimal.triggers.single().source)
        assertEquals(ConditionNotify.BecomesMet, minimal.triggers.single().notifyWhen)
        assertTrue(minimal.triggers.single().enabled)
        assertNull(TriggerCodec.decode("not json"))
    }

    @Test
    fun aOneShotThatRunsStaysUntilItsResultIsDelivered() = withTempDir { dir ->
        val file = dir.resolve("triggers.json")
        val store = FileTriggerStore(file)
        store.upsert(plan())
        store.claimDue(1_000)
        store.mark("plan:1000", TriggerWindowState.Failed, "only part done")
        store.retireDeliveredOneShots()
        // A failed one-shot is still in the file: its failure is something the owner can read on the plan page.
        assertTrue(store.get("plan") != null)
        assertFalse(store.get("plan")!!.enabled)
    }

    @Test
    fun aFileWithoutAVersionIsTheDocumentAnOlderBuildWrote() = withTempDir { dir ->
        // The codec's `version` key was added after the first writers: a file from before it has no key at all, and
        // the decoder treats a missing version as the current shape (a *newer* version is refused, above).
        val file = dir.resolve("triggers.json")
        FileTriggerStore(file).upsert(plan("older"))
        val current = Json.parse(file.readText()) as JsonValue.JsonObject
        file.writeText(Json.stringify(JsonValue.JsonObject(current.fields - "version")))
        val reopened = FileTriggerStore(file)
        assertEquals("older", reopened.all().single().id)
    }
}
