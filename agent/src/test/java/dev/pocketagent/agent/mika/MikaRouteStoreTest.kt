package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.replay.Anchors
import com.wangzan101.mika.core.replay.Route
import com.wangzan101.mika.core.replay.RouteStep
import dev.pocketagent.agent.mika.capabilities.MikaRouteStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Lane C5: routes persist across a new store instance, replace the same template, and never treat a route id as a
 * path.
 */
class MikaRouteStoreTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun route(id: String = "r1", template: String = "给张三发消息", successes: Int = 0) = Route(
        id = id,
        template = template,
        slots = 0,
        packages = listOf("com.tencent.mm"),
        appVersions = emptyMap(),
        steps = listOf(
            RouteStep(
                tool = "phone_tap",
                argsJson = """{"ref":"@e1"}""",
                target = null,
                before = Anchors("com.tencent.mm", listOf("聊天")),
                after = Anchors("com.tencent.mm", listOf("已发送")),
            ),
        ),
        successes = successes,
        lastUsedMs = 1_000,
    )

    @Test
    fun aRouteSurvivesANewStoreInstance() {
        val dir = temp.newFolder("routes")
        val first = MikaRouteStore(dir)
        first.put(route())
        val restarted = MikaRouteStore(dir)
        val all = restarted.all()
        assertEquals(1, all.size)
        assertEquals("r1", all.single().id)
        assertEquals("给张三发消息", all.single().template)
        assertEquals(1, restarted.count())
    }

    @Test
    fun aReRecordedTemplateReplacesTheOldRoute() {
        val dir = temp.newFolder("routes")
        val store = MikaRouteStore(dir)
        store.put(route(id = "old", successes = 3))
        store.putReplacing(route(id = "new"))
        val all = store.all()
        assertEquals("one template, one route", 1, all.size)
        assertEquals("new", all.single().id)
        assertEquals("the old path's successes survive a re-record", 3, all.single().successes)
    }

    @Test
    fun updateReadsWritesAndTheChangeIsVisibleOnRestart() {
        val dir = temp.newFolder("routes")
        val store = MikaRouteStore(dir)
        store.put(route())
        store.update("r1") { it.copy(successes = it.successes + 2) }
        assertEquals(2, MikaRouteStore(dir).all().single().successes)
    }

    @Test
    fun removeAndClearAreRealDeletes() {
        val dir = temp.newFolder("routes")
        val store = MikaRouteStore(dir)
        store.put(route(id = "one"))
        store.put(route(id = "two", template = "给李四发消息"))
        store.remove("one")
        assertEquals(1, store.count())
        store.clear()
        assertEquals(0, store.count())
        assertTrue("no route file is left", dir.listFiles()!!.none { it.name.endsWith(".json") })
    }

    @Test
    fun aCorruptRouteIsNotReturnedAndIsKept() {
        val dir = temp.newFolder("routes")
        val store = MikaRouteStore(dir)
        store.put(route())
        dir.listFiles()!!.filter { it.name.endsWith(".json") }.forEach { it.writeText("{not a route") }
        assertTrue("the corrupt file is not offered", store.all().isEmpty())
        assertTrue("and it is kept for the owner", dir.listFiles()!!.any { it.name.endsWith(".json") })
    }

    @Test
    fun theRouteIdCannotEscapeTheDirectory() {
        val dir = temp.newFolder("routes")
        val store = MikaRouteStore(dir)
        store.put(route(id = "../../escape"))
        val file = dir.listFiles()!!.single { it.name.endsWith(".json") }
        assertTrue("hashed file name", '/' !in file.name && '\\' !in file.name)
        assertEquals("still found by the original id", 1, store.all().count { it.id == "../../escape" })
    }

    @Test
    fun aRouteFileThatDoesNotParseIsNotInTheCount() {
        val dir = temp.newFolder("routes")
        dir.resolve("not-a-route.json").writeText("nope")
        assertEquals(0, MikaRouteStore(dir).count())
        assertTrue("the file was not deleted", File(dir, "not-a-route.json").isFile)
    }
}
