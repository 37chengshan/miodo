package dev.pocketagent.m0c

import dev.pocketagent.routines.Routine
import dev.pocketagent.routines.RoutineParameters
import dev.pocketagent.routines.RoutineRecorder
import dev.pocketagent.routines.RoutineStep
import dev.pocketagent.routines.RoutineStopReason
import dev.pocketagent.routines.RoutineStore
import dev.pocketagent.routines.RoutineTarget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * W4b: the route files.
 *
 * The two properties worth a test are the ones a crash and a corrupt file expose: a half-written file must never read
 * as a route, and a file that cannot be read must be kept rather than destroyed.
 */
class RoutineStoreTest {

    @TempDir
    lateinit var root: File

    private fun route(
        id: String = "r1",
        app: String = "com.tencent.mm",
        failStreak: Int = 0,
    ) = Routine(
        id = id,
        name = "给妈妈发消息",
        appPackage = app,
        targetTitle = "给妈妈发消息",
        steps = listOf(
            RoutineStep("tap", RoutineTarget("", "搜索", null)),
            RoutineStep("type", RoutineTarget("", "收件人", null), text = "{{recipient}}"),
            RoutineStep("tap", RoutineTarget("", "发送", null)),
        ),
        params = listOf("recipient"),
        failuresInARow = failStreak,
        createdAt = 1L,
        updatedAt = 1L,
    )

    @Test
    fun `a saved route reads back the same`() {
        val store = RoutineStore(root) { 10L }
        assertTrue(store.save(route()))
        val back = store.inApp("com.tencent.mm").single()
        assertEquals("r1", back.id)
        assertEquals(listOf("搜索", "收件人", "发送"), back.steps.map { it.target?.label })
        assertEquals("{{recipient}}", back.steps[1].text)
        assertEquals(listOf("recipient"), back.params)
    }

    /**
     * The task and the report both say a value never reaches disk; this is the test that keeps it true, end to end:
     * a real recording with a real recipient, written to a real file.
     */
    @Test
    fun `a recorded route writes no parameter value to the file`() {
        val recorded = RoutineRecorder.record(
            stepLines = listOf("tap:收件人", "type:收件人", "tap:发送"),
            name = "给妈妈发消息",
            appPackage = "com.tencent.mm",
            targetTitle = "给妈妈发消息：今晚回家吃饭",
            params = RoutineParameters(recipient = "妈妈", message = "今晚回家吃饭"),
            nowMs = 1L,
            id = "r1",
        )!!
        val store = RoutineStore(root)
        assertTrue(store.save(recorded))

        val text = File(root, "com.tencent.mm/r1.json").readText()
        assertTrue(text.contains("recipient"), "the name is stored, so the route can ask for it")
        assertFalse(text.contains("妈妈"), "not in a step, and not in the route's name either")
        assertFalse(text.contains("今晚回家吃饭"), "the message body is not on disk")
        assertTrue(recorded.name.contains("{{recipient}}"), "the name says what the route will ask for")
    }

    @Test
    fun `routes are per app and a different app cannot see them`() {
        val store = RoutineStore(root)
        store.save(route(id = "a", app = "com.tencent.mm"))
        store.save(route(id = "b", app = "com.taobao.taobao"))
        assertEquals(listOf("a"), store.inApp("com.tencent.mm").map { it.id })
        assertEquals(listOf("b"), store.inApp("com.taobao.taobao").map { it.id })
        assertEquals(2, store.all().size)
    }

    /**
     * A route file that does not parse is renamed aside, not deleted: it is the only copy the owner has, and the reason
     * it broke is the thing worth keeping.
     */
    @Test
    fun `a corrupt file is moved aside and the others still load`() {
        val store = RoutineStore(root) { 99L }
        store.save(route(id = "good"))
        File(root, "com.tencent.mm/broken.json").writeText("{not json")

        assertEquals(listOf("good"), store.all().map { it.id }, "one bad file does not hide the good ones")

        val bad = File(root, "com.tencent.mm").listFiles()!!.filter { it.name.contains(".bad") }
        assertEquals(1, bad.size, "the corrupt file was kept, under a name the app does not read")
        assertFalse(File(root, "com.tencent.mm/broken.json").exists())
    }

    @Test
    fun `a file written by a newer version is set aside rather than guessed at`() {
        val store = RoutineStore(root) { 7L }
        File(root, "com.tencent.mm").mkdirs()
        File(root, "com.tencent.mm/new.json").writeText("""{"version":99,"id":"new","steps":[{"action":"tap"}]}""")
        assertTrue(store.all().isEmpty())
        assertTrue(File(root, "com.tencent.mm").listFiles()!!.any { it.name.contains(".bad") })
    }

    @Test
    fun `a route with no readable steps is not offered`() {
        val store = RoutineStore(root) { 7L }
        File(root, "com.tencent.mm").mkdirs()
        File(root, "com.tencent.mm/empty.json").writeText("""{"version":1,"id":"empty","steps":[]}""")
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun `the file is replaced, not appended to`() {
        val store = RoutineStore(root)
        store.save(route())
        store.save(route().copy(name = "改过的名字"))
        assertEquals("改过的名字", store.inApp("com.tencent.mm").single().name)
        // A temporary file left behind would be a second copy of the route; the write must have consumed it.
        assertTrue(
            File(root, "com.tencent.mm").listFiles()!!.none { it.name.endsWith(".tmp") },
            "the temporary file is renamed away, not left",
        )
    }

    @Test
    fun `recording a run charges the ledger and two stops make it stale`() {
        val store = RoutineStore(root) { 50L }
        store.save(route())

        store.recordRun("com.tencent.mm", "r1", succeeded = false, step = 1, reason = RoutineStopReason.EXPECTATION_MISSING)
        val once = store.find("r1")!!
        assertEquals(1, once.runs)
        assertFalse(once.stale)

        store.recordRun("com.tencent.mm", "r1", succeeded = false, step = 1, reason = RoutineStopReason.TARGET_MISSING)
        assertTrue(store.find("r1")!!.stale, "two in a row and the route is no longer offered")

        store.recordRun("com.tencent.mm", "r1", succeeded = true, step = null, reason = null)
        assertFalse(store.find("r1")!!.stale)
    }

    @Test
    fun `recording a run against a deleted route does not resurrect it`() {
        val store = RoutineStore(root)
        store.save(route())
        store.delete("com.tencent.mm", "r1")
        assertNull(store.recordRun("com.tencent.mm", "r1", succeeded = true, step = null, reason = null))
        assertNull(store.find("r1"), "a run that finished after the delete must not bring the route back")
    }

    @Test
    fun `a long label and a place survive the round trip`() {
        val store = RoutineStore(root)
        val withPlace = route().copy(
            steps = listOf(
                RoutineStep(
                    "tap",
                    RoutineTarget("button", "确认并发送", "com.app:id/send", 0.8125, 0.9375),
                ),
            ),
        )
        store.save(withPlace)
        val back = store.inApp("com.tencent.mm").single().steps.single().target!!
        assertEquals("button", back.role)
        assertEquals("com.app:id/send", back.identifier)
        assertEquals(0.8125, back.xFraction)
        assertTrue(back.hasPlace)
    }

    @Test
    fun `an empty directory is no routes, not a failure`() {
        val store = RoutineStore(File(root, "never-created"))
        assertTrue(store.all().isEmpty())
        assertNull(store.find("nope"))
        assertNotNull(store)
    }
}
