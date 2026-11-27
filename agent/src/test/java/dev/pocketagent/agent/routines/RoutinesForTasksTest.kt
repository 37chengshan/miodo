package dev.pocketagent.agent.routines

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.m0c.routines.RoutineRecorderHook
import dev.pocketagent.m0c.routines.RoutineRepository
import dev.pocketagent.m0c.routines.RoutineSettings
import dev.pocketagent.routines.RoutineStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * W4b: the three wiring points, tested without a loop, a model or a device.
 *
 * What is being proved here is not the route format (that is `m0c-core`'s tests) but the wiring's own rule: only a
 * **completed** run is recorded, only when the owner turned recording on, and a route is never assembled from two runs.
 */
class RoutinesForTasksTest {

    private lateinit var root: File
    private lateinit var repo: RoutineRepository
    private lateinit var store: RoutineStore

    @Before
    fun setUp() {
        root = Files.createTempDirectory("routines-test").toFile()
        repo = RoutineRepository(root) { NOW }
        store = RoutineStore(root) { NOW }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun wiring(record: Boolean = true, replay: Boolean = true) = RoutinesForTasks(
        repository = repo,
        recorder = RoutineRecorderHook(store) { NOW },
        settings = { RoutineSettings(replayEnabled = replay, recordEnabled = record) },
    )

    private fun plan(to: String = "妈妈", body: String = "今晚回家吃饭") = AgentPlan(
        title = "给妈妈发消息",
        app = "微信",
        pkg = "com.tencent.mm",
        to = to,
        body = body,
        steps = listOf("打开聊天", "输入消息", "发送"),
    )

    @Test
    fun `a completed run is saved as a route with the plan's fields as parameters`() {
        val routines = wiring()
        routines.runStarted()
        routines.stepVerified("tap:搜索")
        routines.stepVerified("type:收件人")
        routines.stepVerified("tap:发送")

        val saved = routines.runFinished(LoopResult.Done("已发送"), plan())
        assertNotNull(saved)
        assertEquals("query was not recorded from a title sentence", listOf("recipient"), saved!!.params)
        assertEquals(3, saved.steps.size)
        assertFalse("the name is redacted, so the value is not on disk", saved.name.contains("妈妈"))
    }

    /** A question or a handback is a run that did not do what the task said; recording one would replay half a task. */
    @Test
    fun `a run that ended in a question is not saved`() {
        val routines = wiring()
        routines.runStarted()
        routines.stepVerified("tap:发送")
        assertNull(routines.runFinished(LoopResult.Ask("发给谁？"), plan()))
        assertNull(routines.runFinished(LoopResult.HandedBack(LoopHandback.TURNS), plan()))
    }

    @Test
    fun `with recording off nothing is collected and nothing is written`() {
        val routines = wiring(record = false)
        routines.runStarted()
        routines.stepVerified("tap:发送")
        assertNull(routines.runFinished(LoopResult.Done("好了"), plan()))
        assertTrue(store.all().isEmpty())
    }

    /** The log is per run: a route must never be the second half of one run plus the first half of the next. */
    @Test
    fun `a new run clears the previous run's steps`() {
        val routines = wiring()
        routines.runStarted()
        routines.stepVerified("tap:旧步骤")
        routines.runStarted()
        routines.stepVerified("tap:新步骤")

        val saved = routines.runFinished(LoopResult.Done("好了"), plan())
        assertEquals(listOf("新步骤"), saved!!.steps.map { it.target?.label })
    }

    @Test
    fun `a run that only waited is not saved`() {
        val routines = wiring()
        routines.runStarted()
        routines.stepVerified("wait")
        routines.stepVerified("wait")
        assertNull(routines.runFinished(LoopResult.Done("好了"), plan()))
    }

    @Test
    fun `a proposal is offered only when replay is on and the app matches`() {
        val routines = wiring()
        routines.runStarted()
        routines.stepVerified("tap:收件人")
        routines.stepVerified("type:收件人")
        routines.stepVerified("tap:发送")
        routines.runFinished(LoopResult.Done("已发送"), plan())

        assertNotNull(routines.proposal("给妈妈发消息", "com.tencent.mm"))

        val replayOff = wiring(replay = false)
        assertNull(replayOff.proposal("给妈妈发消息", "com.tencent.mm"))

        assertNull("another app is another route", routines.proposal("给妈妈发消息", "com.taobao.taobao"))
    }

    /**
     * F6b/ROUTE01: a recorded route carries a guard written from the page the run **started** on.
     *
     * The screen is read at `runStarted` and not at save time: by the time a run is done it has left the page it opened
     * on, and a guard taken from the last screen would describe a page the route never starts from.
     */
    @Test
    fun `a recorded route gets a guard from the page the run started on`() {
        val guards = RouteGuardStore(Files.createTempDirectory("guards").toFile())
        val started = RouteLiveScreen(
            appPackage = "com.tencent.mm",
            appVersion = "8.0.49",
            activity = "com.tencent.mm.ui.LauncherUI",
            labels = setOf("搜索", "通讯录", "发现"),
        )
        // What the phone shows *now*, which by the end of the run is a different page — the chat the task typed into.
        // A guard taken at save time would describe that page, so this fixture tells the two readings apart.
        var current = started
        val routines = RoutinesForTasks(
            repository = repo,
            recorder = RoutineRecorderHook(store) { NOW },
            settings = { RoutineSettings(replayEnabled = true, recordEnabled = true) },
            guards = guards,
            startScreen = { current },
        )
        routines.runStarted()
        current = RouteLiveScreen(
            appPackage = "com.tencent.mm",
            appVersion = "8.0.49",
            activity = "com.tencent.mm.ui.chatting.ChattingUI",
            labels = setOf("发送", "表情", "语音"),
        )
        routines.stepVerified("tap:收件人")
        routines.stepVerified("type:收件人")
        routines.stepVerified("tap:发送")
        val saved = routines.runFinished(LoopResult.Done("已发送"), plan())
        assertNotNull(saved)

        val read = guards.load(saved!!.id)
        assertNotNull("a guard was written", read)
        assertEquals("com.tencent.mm", read!!.appPackage)
        assertEquals("8.0.49", read.appVersion)
        assertEquals("the page the run started on, not the one it ended on", "com.tencent.mm.ui.LauncherUI", read.activity)
        assertEquals(listOf("搜索", "通讯录", "发现"), read.anchors)
        assertEquals(read, routines.guardFor(saved))
    }

    /** A route saved before guards existed still runs, with the package check only. */
    @Test
    fun `a route with no guard file falls back to its package`() {
        val guards = RouteGuardStore(Files.createTempDirectory("guards").toFile())
        val routines = RoutinesForTasks(
            repository = repo,
            recorder = RoutineRecorderHook(store) { NOW },
            settings = { RoutineSettings(replayEnabled = true, recordEnabled = true) },
            guards = guards,
            startScreen = { null },
        )
        routines.runStarted()
        routines.stepVerified("tap:发送")
        val saved = routines.runFinished(LoopResult.Done("好了"), plan())
        assertNotNull(saved)
        val guard = routines.guardFor(saved!!)
        assertEquals("com.tencent.mm", guard.appPackage)
        assertTrue("nothing about the page", guard.anchors.isEmpty())
        assertNull("and no file was invented", guards.load(saved.id))
    }

    @Test
    fun `the plan mapping puts to and body in, and leaves query out`() {
        val params = PlanParameters.of(plan(to = "小王", body = "在吗"))
        assertEquals("小王", params.recipient)
        assertEquals("在吗", params.message)
        assertNull(params.query)

        val blank = PlanParameters.of(plan(to = "", body = ""))
        assertTrue("an empty plan adds no parameters", blank.isEmpty)
    }

    @Test
    fun `the step log is capped so a runaway loop cannot make an endless route`() {
        val log = RunStepLog()
        repeat(RunStepLog.MAX_STEPS + 20) { log.add("tap:$it") }
        assertEquals(RunStepLog.MAX_STEPS, log.snapshot().size)
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
