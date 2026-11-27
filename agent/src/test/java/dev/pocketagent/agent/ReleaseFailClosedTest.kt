package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseFailClosedTest {
    @Test fun engineHasNoCrossPackageFallback() {
        val src = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue("no cross-package broadcast may exist", "sendBroadcast" !in src)
        assertTrue("no CommandReceiver fallback may exist", "CommandReceiver" !in src)
        // VD-MC-WIRE: the send path no longer broadcasts a command at all — it runs the loop against the
        // in-process engine — so the invariant is now "the engine is checked before anything is started".
        assertTrue(
            "startEngine must check the engine before starting a run",
            src.indexOf("val service = engine()") < src.indexOf("DisplayRun("),
        )
        assertTrue("the session no longer sends shell commands", "val dispatched = command(" !in src)
    }

    @Test fun ownWindowsAreNeverTargets() {
        val src = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/M0cService.kt").readText()
        assertTrue(
            "capture must skip own windows unless they are the inbox activity",
            "if (pkg == packageName && !isInbox) continue" in src,
        )
        // F2 moved the element walk out of this file into `ElementCollect` (a pure function the JVM tests can run
        // against the JD tree); the invariant is the same and must be asserted where the code now lives.
        val collect = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/ElementCollect.kt").readText()
        assertTrue(
            "elements of own windows must be excluded too",
            "if (node.pkg == ownPackage && !allowOwnPackage)" in collect,
        )
        assertTrue(
            "and the service must still hand the collector its own package",
            "ownPackage = packageName" in src,
        )
        assertTrue("target package must adapt when the inbox is bundled", "val targetPackage: String" in src)
    }

    /** 11-21: on the owner's own screen every turn bounced as "the screen moved" and the run ended STRANDED. */
    @Test fun theOwnersScreenCanBePeekedBeforePlanning() {
        val src = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/DeviceBackends.kt").readText()
        assertTrue(
            "the main-display backend must answer the loop's stamp peek",
            ") : dev.pocketagent.contracts.DisplayObservationBackend {" in src,
        )
        assertTrue("and the stamp is the last capture's", "stamp = it.stamp()" in src)
    }

    /**
     * 11-21: Settings › Internet gave this service a null root for the whole read (uiautomator read it fine), so the run
     * stopped with "I cannot read 设置" one step from the answer. Android 14+ hides data-sensitive views from services
     * that are not accessibility tools; declaring it was the whole fix, verified on 5560.
     */
    @Test fun theServiceIsDeclaredAnAccessibilityTool() {
        val xml = java.io.File("../m0c-lib/src/main/res/xml/accessibility_service_config.xml").readText()
        assertTrue("isAccessibilityTool must stay declared", "android:isAccessibilityTool=\"true\"" in xml)
    }

    @Test fun launchBlockedHasReadableReason() {
        assertTrue(AgentLogic.backgroundLaunchBlocked("foreground_launch_blocked"))
        assertTrue(AgentLogic.backgroundLaunchBlocked("target_unobservable"))
        assertFalse(AgentLogic.backgroundLaunchBlocked("effect_digest_mismatch"))
        assertEquals(TerminalMessage.LaunchBlocked, AgentLogic.terminalMessage("HANDOFF", "NOT_DISPATCHED", "foreground_launch_blocked"))
        val zh = java.io.File("src/main/res/values/strings.xml").readText()
        val en = java.io.File("src/main/res/values-en/strings.xml").readText()
        assertTrue(zh.contains("agent_target_launch_blocked"))
        assertTrue(en.contains("agent_target_launch_blocked"))
    }

    @Test fun createdTaskShowsOneCurrentStepOnce() {
        val plan = AgentPlan("t", "a", "dev.pocketagent.m0target", "x", "b", listOf("一", "二", "三", "四", "五", "六"))
        val steps = AgentLogic.steps(plan.steps, TaskState.Running, current = 0, waiting = false, doneCount = 0)
        assertEquals(1, steps.size)
        assertEquals(1, steps.count { it.state == StepState.Current })
        assertEquals(listOf("二", "三", "四", "五", "六"), plan.steps.drop(steps.size))
        assertEquals(plan.steps.size, steps.size + plan.steps.drop(steps.size).size)
    }

    @Test fun engineAbsentEndsTaskAndAllowsNextSend() {
        val running = AgentUiState(
            rows = listOf(
                Row.User(1, "hi"),
                Row.Task(2, "t", "a", "dev.pocketagent.m0target", listOf(Step("s", StepState.Current)), emptyList(), TaskState.Running, startedAt = 1L),
            ),
            mood = Mood.Working,
        )
        assertTrue(AgentLogic.rejectsSend(running))
        val failed = AgentLogic.engineAbsentState(running, now = 99L)
        val task = failed.rows.last { it is Row.Task } as Row.Task
        assertEquals(TaskState.Failed, task.state)
        assertEquals(99L, task.endedAt)
        assertFalse(AgentLogic.rejectsSend(failed))
    }

    @Test fun bundledInboxRetargetsThePlanToOurOwnPackage() {
        // The single-APK build ships the inbox inside our package; the planner still says
        // dev.pocketagent.m0target. A plan that is not re-pointed can never be observed.
        assertEquals(
            "dev.pocketagent.appui.proto",
            AgentLogic.resolvePackage("dev.pocketagent.m0target", "dev.pocketagent.appui.proto", bundledInbox = true),
        )
        // Without the bundled inbox (legacy two-APK setup) the name stays untouched.
        assertEquals(
            "dev.pocketagent.m0target",
            AgentLogic.resolvePackage("dev.pocketagent.m0target", "dev.pocketagent.appui.proto", bundledInbox = false),
        )
        // Other packages are never remapped onto our own.
        assertEquals(
            "com.example.chat",
            AgentLogic.resolvePackage("com.example.chat", "dev.pocketagent.appui.proto", bundledInbox = true),
        )
    }

    @Test fun lostRateLimitAndIOExceptionClassification() {
        assertEquals(PlannerFailureKind.RATE_LIMITED, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Http(429, "", 1)))
        assertEquals(PlannerFailureKind.NO_CREDIT, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Http(402, "", 1)))
        assertEquals(PlannerFailureKind.RATE_LIMITED, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Http(503, "", 1)))
        assertEquals(PlannerFailureKind.NETWORK, AgentLogic.plannerFailureKind(java.io.IOException("dns")))
        assertEquals(PlannerFailureKind.PARSE, AgentLogic.plannerFailureKind(PlannerUnavailable("bad json")))
        val zh = java.io.File("src/main/res/values/strings.xml").readText()
        val en = java.io.File("src/main/res/values-en/strings.xml").readText()
        assertTrue(zh.contains("agent_planner_rate_limited"))
        assertEquals(PlannerFailureKind.RATE_LIMITED, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Http(500, "", 3)))
        assertEquals(PlannerFailureKind.RATE_LIMITED, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Http(502, "", 3)))
        assertEquals(PlannerFailureKind.RATE_LIMITED, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Http(504, "", 3)))
        assertTrue(en.contains("agent_planner_rate_limited"))
    }
}
