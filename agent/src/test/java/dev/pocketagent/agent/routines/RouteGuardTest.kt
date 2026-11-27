package dev.pocketagent.agent.routines

import dev.pocketagent.routines.ReplayHost
import dev.pocketagent.routines.ReplayNode
import dev.pocketagent.routines.Routine
import dev.pocketagent.routines.RoutineStep
import dev.pocketagent.routines.RoutineStopReason
import dev.pocketagent.routines.RoutineTarget
import dev.pocketagent.routines.Submitted
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * F6b / ROUTE01: a replay asserts the app, its version and the page it was recorded on — and the moment one of them
 * disagrees, it stops and hands back instead of improvising.
 *
 * The drift fixture is the "改版页": the same app, a newer version, and a page whose recorded words are gone. Its three
 * tests are the three claims in the acceptance sentence:
 *  - [aRedesignedPageStopsBeforeTheFirstAction] — the route never runs on the page it does not describe;
 *  - [driftAfterAWriteIsReportedAsUncertainAndNeverRetried] — the stop is *not* a retry: a dispatched write whose
 *    expectation was never confirmed is marked uncertain, which is what reconciliation keys on;
 *  - [theGuardedRunCompletesWhenNothingMoved] — the same fixture with the recording's page in place runs through, so
 *    the guard is not a refusal to replay at all.
 */
class RouteGuardTest {

    private fun node(label: String, x: Double = 0.5, y: Double = 0.5, id: String? = null) =
        ReplayNode(id, "button", label, "ref-$label", x, y)

    /** A host whose screen is whatever the test says; every submitted action is recorded. */
    private class FakeHost(
        private val screens: MutableList<List<ReplayNode>?>,
    ) : ReplayHost {
        val submitted = mutableListOf<Triple<String, String?, String?>>()
        val answers = ArrayDeque<Submitted>()
        var afterAction: List<ReplayNode>? = null

        override fun observe(): List<ReplayNode>? =
            if (screens.size > 1) screens.removeAt(0) else screens.first()

        override fun submit(node: ReplayNode?, action: String, text: String?, generation: Long): Submitted {
            submitted += Triple(action, text, node?.label)
            afterAction?.let { screens[0] = it }
            return answers.removeFirstOrNull() ?: Submitted.Done
        }
    }

    private fun route(vararg steps: RoutineStep, pkg: String = "com.jingdong.app.mall") = Routine(
        id = "r1",
        name = "查价格",
        appPackage = pkg,
        targetTitle = "查价格",
        steps = steps.toList(),
        params = emptyList(),
        createdAt = 1L,
        updatedAt = 1L,
    )

    private fun live(
        pkg: String = "com.jingdong.app.mall",
        version: String = "10.28.0",
        activity: String? = "com.jingdong.app.mall.MainFrameActivity",
        labels: Set<String> = setOf("搜索", "购物车", "我的"),
    ) = RouteLiveScreen(pkg, version, activity, labels)

    private val guard = RouteGuard(
        appPackage = "com.jingdong.app.mall",
        appVersion = "10.28.0",
        activity = "com.jingdong.app.mall.MainFrameActivity",
        anchors = listOf("搜索", "购物车", "我的"),
        needed = 2,
    )

    private fun guarded(host: FakeHost, g: RouteGuard = guard, screen: () -> RouteLiveScreen = { live() }) =
        GuardedRoute(
            routine = route(RoutineStep("tap", RoutineTarget("button", "搜索", null))),
            guard = g,
            values = emptyMap(),
            host = host,
            live = screen,
        )

    // --- the recording side ------------------------------------------------------------------------------------

    /** What a recording keeps: short, stable labels; numbers and amounts are never anchors. */
    @Test
    fun aGuardKeepsThreeStableLabelsAndDropsNumbers() {
        val recorded = RouteGuard.record(
            live(labels = setOf("搜索", "价格 ¥4599", "3 条消息", "购物车", "我的", "设置", "订单")),
        )
        assertEquals(listOf("搜索", "购物车", "我的"), recorded.anchors)
        assertEquals(2, recorded.needed)
        assertEquals("10.28.0", recorded.appVersion)
        assertEquals("com.jingdong.app.mall.MainFrameActivity", recorded.activity)
    }

    @Test
    fun aLabelTooLongToBeStableIsNotAnAnchor() {
        val long = "这是一段很长的说明文字，长得不像一个控件"
        val recorded = RouteGuard.record(live(labels = setOf(long, "搜索")))
        assertEquals(listOf("搜索"), recorded.anchors)
        assertEquals("with one anchor, one must be present", 1, recorded.needed)
    }

    @Test
    fun aPageWithNoLabelsRecordsAPackageOnlyGuard() {
        val recorded = RouteGuard.record(live(activity = null, labels = emptySet()))
        assertTrue(recorded.anchors.isEmpty())
        assertFalse("nothing about the page was recorded", recorded.pageKnown)
        assertEquals(0, recorded.needed)
    }

    /** An activity still counts as knowing the page, even when its labels were volatile. */
    @Test
    fun aPageKnownOnlyByItsActivityStillGuards() {
        val recorded = RouteGuard.record(live(labels = setOf("¥4599")))
        assertTrue(recorded.anchors.isEmpty())
        assertTrue(recorded.pageKnown)
        val drift = RouteDriftCheck.against(recorded, live(activity = "com.jingdong.app.mall.OtherActivity", labels = emptySet()))
        assertTrue("got $drift", drift is RouteDrift.WrongPage)
    }

    // --- the check ---------------------------------------------------------------------------------------------

    @Test
    fun nothingMovedMeansNoDrift() {
        assertNull(RouteDriftCheck.against(guard, live()))
    }

    @Test
    fun anotherAppInFrontIsTheFirstThingChecked() {
        val drift = RouteDriftCheck.against(guard, live(pkg = "com.taobao.taobao", labels = emptySet()))
        assertTrue("got $drift", drift is RouteDrift.WrongApp)
        assertEquals("com.jingdong.app.mall", (drift as RouteDrift.WrongApp).recorded)
    }

    /** Same app, another version: the page may have moved, and the route has no right to assume it did not. */
    @Test
    fun anotherVersionOfTheSameAppIsDrift() {
        val drift = RouteDriftCheck.against(guard, live(version = "11.0.0"))
        assertTrue("got $drift", drift is RouteDrift.VersionChanged)
    }

    /** A phone that cannot read a version must not make every route unusable: unknown is not "changed". */
    @Test
    fun anUnreadableVersionIsNotDrift() {
        assertNull(RouteDriftCheck.against(guard, live(version = "")))
        assertNull(RouteDriftCheck.against(guard.copy(appVersion = ""), live(version = "11.0.0")))
    }

    @Test
    fun anotherActivityOfTheSameAppIsDrift() {
        val drift = RouteDriftCheck.against(guard, live(activity = "com.jingdong.app.mall.SearchActivity"))
        assertTrue("got $drift", drift is RouteDrift.WrongPage)
    }

    /** One missing label may be a redesign of one control; two is another page. */
    @Test
    fun oneMissingAnchorIsToleratedAndTwoAreNot() {
        assertNull(RouteDriftCheck.against(guard, live(labels = setOf("搜索", "购物车", "促销"))))
        val drift = RouteDriftCheck.against(guard, live(labels = setOf("搜索", "推荐", "分类")))
        assertTrue("got $drift", drift is RouteDrift.AnchorsGone)
        assertEquals(RouteDrift.AnchorsGone(listOf("搜索", "购物车", "我的"), 1, 2), drift)
    }

    @Test
    fun everyDriftSaysWhatItSaw() {
        for (drift in listOf(
            RouteDrift.WrongApp("a", "b"),
            RouteDrift.VersionChanged("1", "2"),
            RouteDrift.WrongPage("x", "y"),
            RouteDrift.AnchorsGone(listOf("搜索"), 0, 1),
        )) {
            assertTrue("${drift::class.simpleName} has no sentence", drift.describe().isNotBlank())
        }
    }

    // --- the run -----------------------------------------------------------------------------------------------

    /**
     * The 改版页 fixture: the app updated and its page redesigned. The route stops **before its first action** — no tap
     * is submitted at all — and hands back.
     */
    @Test
    fun aRedesignedPageStopsBeforeTheFirstAction() {
        val host = FakeHost(mutableListOf(listOf(node("搜索"), node("购物车"))))
        val run = guarded(host, screen = { live(version = "11.0.0") }).run()
        assertTrue("got $run", run is RouteRun.Drifted)
        run as RouteRun.Drifted
        assertEquals(0, run.atStep)
        assertTrue(run.drift is RouteDrift.VersionChanged)
        assertEquals("nothing may have been submitted", emptyList<Triple<String, String?, String?>>(), host.submitted)
        assertFalse("nothing was in flight, so nothing is uncertain", run.uncertain)
    }

    @Test
    fun aWrongPageAfterARecordedActionStopsAndDoesNotRetry() {
        val host = FakeHost(mutableListOf(listOf(node("搜索"), node("购物车"), node("我的"))))
        // The action lands, then the app shows a page the route does not know.
        host.afterAction = listOf(node("推荐"), node("分类"), node("我的"))
        val replay = GuardedRoute(
            routine = route(
                RoutineStep("tap", RoutineTarget("button", "搜索", null)),
                RoutineStep("tap", RoutineTarget("button", "购物车", null)),
            ),
            guard = guard,
            values = emptyMap(),
            host = host,
            live = {
                // The first read is the real page; after the action, the screen really is different.
                if (host.submitted.isEmpty()) live() else live(labels = setOf("推荐", "分类"))
            },
        )
        val run = replay.run()
        assertTrue("got $run", run is RouteRun.Drifted)
        run as RouteRun.Drifted
        assertEquals("the tap happened once and was never repeated", 1, host.submitted.size)
        // The step is still 0: it was dispatched and its effect never verified, so it is that step which is in doubt.
        assertEquals("the stop names the step whose effect is unconfirmed", 0, run.atStep)
        assertTrue("a page it did not expect", run.drift is RouteDrift.AnchorsGone)
    }

    /**
     * The stop after an unconfirmed write is marked uncertain: the device may be halfway through, and a caller must
     * reconcile rather than replay.
     */
    @Test
    fun driftAfterAWriteIsReportedAsUncertainAndNeverRetried() {
        val host = FakeHost(mutableListOf(listOf(node("搜索"))))
        // The step dispatches, and its own expectation ("购物车") never appears: the replay's verify would stop. Here the
        // page also drifts, so the guard stops first — and the write is in flight.
        val replay = GuardedRoute(
            routine = route(RoutineStep("tap", RoutineTarget("button", "搜索", null), expect = listOf("购物车"))),
            guard = guard,
            values = emptyMap(),
            host = host,
            live = { if (host.submitted.isEmpty()) live() else live(labels = setOf("推荐")) },
        )
        val run = replay.run()
        assertTrue("got $run", run is RouteRun.Drifted)
        assertTrue("a dispatched step with an unconfirmed effect is uncertain", (run as RouteRun.Drifted).uncertain)
        assertEquals(1, host.submitted.size)
    }

    @Test
    fun theGuardedRunCompletesWhenNothingMoved() {
        val host = FakeHost(mutableListOf(listOf(node("搜索"), node("购物车"), node("我的"))))
        val run = guarded(host).run()
        assertEquals(RouteRun.Completed(1), run)
        assertEquals(listOf(Triple("tap", null, "搜索")), host.submitted)
    }

    /** The route's own stop (a target that is gone) is passed up unchanged: it is not drift, and it is not retried. */
    @Test
    fun aRoutesOwnStopIsNotDrift() {
        val host = FakeHost(mutableListOf(listOf(node("购物车"), node("我的"))))
        val run = guarded(host).run()
        assertTrue("got $run", run is RouteRun.Stopped)
        assertEquals(RoutineStopReason.TARGET_MISSING, (run as RouteRun.Stopped).reason)
    }

    // --- the store ---------------------------------------------------------------------------------------------

    @Test
    fun aGuardSurvivesTheRoundTrip() {
        val root = Files.createTempDirectory("guards").toFile()
        try {
            val store = RouteGuardStore(root)
            assertTrue(store.save("r7", guard))
            assertEquals(guard, store.load("r7"))
            assertTrue(store.delete("r7"))
            assertNull(store.load("r7"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aGuardThatDoesNotParseIsAbsentRatherThanFatal() {
        val root = Files.createTempDirectory("guards").toFile()
        try {
            File(root, "r1.guard.json").writeText("{not json")
            assertNull("an unreadable guard is simply not there", RouteGuardStore(root).load("r1"))
        } finally {
            root.deleteRecursively()
        }
    }

    /** A guard from a newer format is ignored, and the route is not made unusable by it. */
    @Test
    fun aGuardFromAnotherVersionIsIgnored() {
        val root = Files.createTempDirectory("guards").toFile()
        try {
            File(root, "r1.guard.json").writeText("""{"version":99,"app":"com.x","anchors":[]}""")
            assertNull(RouteGuardStore(root).load("r1"))
        } finally {
            root.deleteRecursively()
        }
    }

    // --- the labels helper -------------------------------------------------------------------------------------

    @Test
    fun theLabelSetComesFromTheHostsOwnNodes() {
        val screen = live(labels = emptySet()).withLabels(listOf(node("搜索"), node(" 购物车 "), ReplayNode(null, "x", null, "r", 0.0, 0.0)))
        assertEquals(setOf("搜索", "购物车"), screen.labels)
    }

    @Test
    fun anUnreadableScreenKeepsTheLabelsItHad() {
        val before = live(labels = setOf("搜索"))
        assertEquals(before, before.withLabels(null))
    }

    @Test
    fun twoDifferentDriftsAreDifferentValues() {
        // Data classes, so this holds; asserted because a later `equals` override that forgot a field would make two
        // different drifts read as one in a trace.
        assertNotEquals(RouteDrift.WrongApp("a", "b"), RouteDrift.WrongApp("a", "c"))
        assertNotEquals(RouteDrift.VersionChanged("1", "2"), RouteDrift.WrongPage("1", "2"))
    }
}
