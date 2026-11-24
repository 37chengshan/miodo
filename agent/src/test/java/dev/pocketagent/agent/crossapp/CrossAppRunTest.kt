package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.AllowedApps
import dev.pocketagent.agent.CrossAppAnswer
import dev.pocketagent.agent.CrossAppApp
import dev.pocketagent.agent.CrossAppPrompt
import dev.pocketagent.agent.SlotName
import dev.pocketagent.agent.SlotNeed
import dev.pocketagent.agent.SlotShape
import dev.pocketagent.agent.Subtask
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M07b oracle: the staged run only opens the approved set, keeps one display, drops the previous app's refs, keeps
 * verified evidence across a failure, stops on cancel, and does not offer an expired slot to the next step.
 */
class CrossAppRunTest {

    private val display = 4
    private val pkgA = "dev.pocket.a"
    private val pkgB = "dev.pocket.b"

    private fun screen(pkg: String, vararg rows: Pair<String, String>) = Observation(
        taskId = "task",
        epoch = 1L,
        capturedAt = 0L,
        generation = 1L,
        contentVersion = 1L,
        incarnation = "lease",
        displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = rows.map { (label, ref) ->
            Element(
                ref = ref,
                role = ElementRole.TEXT,
                label = label,
                pkg = pkg,
                windowId = 7,
                bounds = Bounds(0, 0, 50, 50),
                actionable = false,
                displayId = display,
            )
        },
    )

    private fun subtask(app: String, pkg: String, needs: List<SlotNeed> = emptyList(), produces: SlotName? = null) =
        Subtask(title = "step $app", app = app, pkg = pkg, needs = needs, produces = produces)

    private fun plan(vararg steps: Subtask) = AgentPlan(
        title = "t", app = "A", pkg = pkgA, to = "", body = "", steps = emptyList(), subtasks = steps.toList(),
    )

    private class Fake(
        private val allowed: AllowedApps,
        private val plan: AgentPlan,
        private val screens: Map<String, Observation>,
        /** The facts one observation offers; [observedAt] is fixed for the expiry test. */
        private val observedAt: Long = 0L,
        private val step: suspend (Fake, StagedCrossAppRun.StepInput) -> StagedCrossAppRun.StepOutcome,
    ) {
        val launches = mutableListOf<String>()
        val inputs = mutableListOf<StagedCrossAppRun.StepInput>()
        var front: Observation? = null
        var nowMs: Long = 0L
        lateinit var runner: StagedCrossAppRun
        var refAfterSwitch: String? = "unset"

        suspend fun run(): StagedCrossAppRun.Result {
            runner = StagedCrossAppRun(
                runId = "run-1",
                plan = plan,
                allowed = allowed,
                displayId = 4,
                now = { nowMs },
                launch = { pkg ->
                    launches += pkg
                    front = screens[pkg]
                    true
                },
                observe = { front },
                runStep = { input ->
                    inputs += input
                    step(this, input)
                },
                factsOf = { observation ->
                    observation.elements.mapNotNull { element ->
                        element.label?.let {
                            ObservedFact(
                                runId = "run-1",
                                sourcePkg = element.pkg,
                                text = it,
                                stamp = observation.stamp().toString(),
                                observedAt = observedAt,
                            )
                        }
                    }
                },
            )
            return runner.run()
        }
    }

    @Test
    fun singleAppEntryHasNoCard() {
        assertFalse("a single-app plan keeps the old entry", CrossAppPolicy.requiresCard(plan()))
        assertTrue(
            "a foreign app or a slot makes it cross-app",
            CrossAppPolicy.requiresCard(
                plan(
                    Subtask("read", "A", pkgA, produces = SlotName("body")),
                    Subtask("write", "B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT))),
                ),
            ),
        )
        assertEquals(
            listOf("App A" to pkgA, "App B" to pkgB),
            CrossAppPolicy.apps(
                plan(Subtask("read", "A", pkgA), Subtask("write", "B", pkgB)),
                label = { pkg, _ -> "App ${if (pkg == pkgA) "A" else "B"}" },
            ).map { it.title to it.pkg },
        )
    }

    @Test
    fun unapprovedPackageIsRefusedBeforeLaunch() = runBlocking {
        val steps = plan(
            subtask("A", pkgA, produces = SlotName("body")),
            subtask("B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT))),
        )
        val fake = Fake(
            allowed = AllowedApps(setOf(pkgA)),
            plan = steps,
            screens = mapOf(pkgA to screen(pkgA, "hello" to "a1")),
            step = { _, input ->
                if (input.pkg == pkgA) StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "hello"))
                else StagedCrossAppRun.StepOutcome.Completed()
            },
        )
        val result = fake.run()
        assertTrue("an app outside the confirmed set is a question", result is StagedCrossAppRun.Result.NeedsOwner)
        assertEquals(pkgB, (result as StagedCrossAppRun.Result.NeedsOwner).pkg)
        assertEquals("B was never launched", listOf(pkgA), fake.launches)
        assertEquals("and B was never planned against", 1, fake.inputs.size)
    }

    @Test
    fun twoEqualStagesGetDifferentOrdinals() = runBlocking {
        // 11-22 (OCR): the action-id prefix came from plan.subtasks.indexOf(subtask), the first of two equal ones.
        val write = subtask("B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT)))
        val fake = Fake(
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            plan = plan(subtask("A", pkgA, produces = SlotName("body")), write, write.copy()),
            screens = mapOf(pkgA to screen(pkgA, "hello" to "a1"), pkgB to screen(pkgB, "hello" to "b1")),
            step = { _, input ->
                if (input.pkg == pkgA) StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "hello"))
                else StagedCrossAppRun.StepOutcome.Completed()
            },
        )
        fake.run()
        assertEquals(listOf(0, 1, 2), fake.inputs.map { it.ordinal })
    }

    @Test
    fun plannedSwitchKeepsLeaseAndDoesNotCarryOldRef() = runBlocking {
        val steps = plan(
            subtask("A", pkgA, produces = SlotName("body")),
            subtask("B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT))),
        )
        val fake = Fake(
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            plan = steps,
            screens = mapOf(pkgA to screen(pkgA, "hello" to "a1"), pkgB to screen(pkgB, "hello" to "b1")),
            step = { fake, input ->
                if (input.pkg == pkgB) {
                    // The switch has happened: app A's ref must not resolve, B's fresh one must.
                    fake.refAfterSwitch = fake.runner.resolveRef("a1")
                }
                if (input.pkg == pkgA) StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "hello"))
                else StagedCrossAppRun.StepOutcome.Completed()
            },
        )
        val result = fake.run()
        assertTrue(result is StagedCrossAppRun.Result.Completed)
        assertEquals("both apps opened", listOf(pkgA, pkgB), fake.launches)
        assertNull("a ref from app A cannot be used after the switch", fake.refAfterSwitch)
        assertEquals("the next step got the value it needs", "hello", fake.inputs[1].slots["body"])
        assertTrue("and nothing it needs is missing", fake.inputs[1].missingSlots.isEmpty())
        assertEquals("the switch keeps one display", display, fake.runner.display)
    }

    @Test
    fun failedStepKeepsVerifiedFirstStep() = runBlocking {
        val steps = plan(
            subtask("A", pkgA, produces = SlotName("body")),
            subtask("B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT))),
        )
        val fake = Fake(
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            plan = steps,
            screens = mapOf(pkgA to screen(pkgA, "hello" to "a1"), pkgB to screen(pkgB)),
            step = { _, input ->
                if (input.pkg == pkgA) StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "hello"))
                // The write ran but nothing on B shows the effect: reconcile, never retry blindly.
                else StagedCrossAppRun.StepOutcome.Completed(effectConfirmed = false)
            },
        )
        val result = fake.run()
        assertTrue(result is StagedCrossAppRun.Result.Failed)
        val failed = result as StagedCrossAppRun.Result.Failed
        assertTrue("the unknown effect is flagged for reconciliation", failed.reconcile)
        assertEquals("the verified first step survives", "hello", failed.verified["body"])
    }

    @Test
    fun cancelledRunLaunchesNothingMore() = runBlocking {
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val fake = Fake(
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            plan = steps,
            screens = mapOf(pkgA to screen(pkgA), pkgB to screen(pkgB)),
            step = { fake, _ ->
                fake.runner.cancel()
                StagedCrossAppRun.StepOutcome.Completed()
            },
        )
        val result = fake.run()
        assertTrue(result is StagedCrossAppRun.Result.Cancelled)
        assertEquals("the cancel stopped the next launch", listOf(pkgA), fake.launches)
        assertEquals(1, fake.inputs.size)
    }

    @Test
    fun expiredSlotIsNotOfferedToTheNextStep() = runBlocking {
        val steps = plan(
            subtask("A", pkgA, produces = SlotName("body")),
            subtask("B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT))),
        )
        val fake = Fake(
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            plan = steps,
            screens = mapOf(pkgA to screen(pkgA, "hello" to "a1"), pkgB to screen(pkgB)),
            step = { fake, input ->
                if (input.pkg == pkgA) {
                    // The value was read at t=0; by the time the next step plans, its window has expired.
                    fake.nowMs = EvidenceSlots.DEFAULT_TTL_MS + 1
                    StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "hello"))
                } else {
                    StagedCrossAppRun.StepOutcome.Completed()
                }
            },
        )
        val result = fake.run()
        assertTrue(result is StagedCrossAppRun.Result.Completed)
        assertNull("an expired value is not in the next prompt", fake.inputs[1].slots["body"])
        assertEquals("but the step is told it is missing", setOf("body"), fake.inputs[1].missingSlots)
    }

    @Test
    fun theGateAnswersOnlyTheShownRequestOnce() = runBlocking {
        val gate = CrossAppGate()
        val apps = listOf(CrossAppApp("App A", pkgA), CrossAppApp("App B", pkgB))
        val prompt = gate.open("req-1", "run-1", 7L, apps)
        assertEquals(CrossAppPrompt.State.AwaitingOwner, prompt.state)
        assertEquals("a wrong id changes nothing", CrossAppAnswer.Stale, gate.approve("req-2", "run-1", 7L))
        assertEquals("a wrong epoch changes nothing", CrossAppAnswer.Stale, gate.approve("req-1", "run-1", 8L))
        assertEquals(CrossAppAnswer.Approved, gate.approve("req-1", "run-1", 7L))
        assertEquals("the id is used up", CrossAppAnswer.Stale, gate.approve("req-1", "run-1", 7L))
        assertEquals("a deny after it is stale too", CrossAppAnswer.Stale, gate.deny("req-1", "run-1", 7L))
        assertEquals(
            CrossAppPrompt.State.Approved(setOf(pkgA, pkgB)),
            gate.prompt?.state,
        )
    }

    @Test
    fun aFailureCarriesHowManyStagesFinished() = runBlocking {
        // b13 item 4: a continuation on the owner's screen starts after the finished stages. Without this number the
        // only options are "replay them" (a side effect twice) or "throw the evidence away"; both are wrong.
        val steps = plan(
            subtask("A", pkgA, produces = SlotName("body")),
            subtask("B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT))),
        )
        // The produced value has to be on the screen: evidence, not the model's claim.
        val fake = Fake(
            AllowedApps(setOf(pkgA, pkgB)), steps,
            mapOf(pkgA to screen(pkgA, "hello" to "a1"), pkgB to screen(pkgB)),
        ) { f, input ->
            when (input.ordinal) {
                0 -> StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "hello"))
                // The second stage's screen never comes up: the display went away mid-run.
                else -> {
                    f.front = null
                    StagedCrossAppRun.StepOutcome.Failed(CrossAppProblem.SlotMissing, reconcile = false)
                }
            }
        }

        val result = fake.run()
        val failed = result as StagedCrossAppRun.Result.Failed
        assertEquals("one stage finished and must not be replayed", 1, failed.doneStages)
        assertFalse("and nothing was sent", failed.reconcile)
        assertEquals("the finished stage's evidence is kept", setOf("body"), failed.verified.keys)
    }

    @Test
    fun aFailureAtTheFirstStageCarriesZero() = runBlocking {
        val steps = plan(subtask("A", pkgA, produces = SlotName("body")))
        // The app never comes up at all: this stage fails before producing anything.
        val fake = Fake(AllowedApps.of(steps), steps, mapOf(pkgA to screen(pkgA))) { f, _ ->
            f.front = null
            StagedCrossAppRun.StepOutcome.Failed(CrossAppProblem.SlotMissing, reconcile = false)
        }

        val failed = fake.run() as StagedCrossAppRun.Result.Failed
        assertEquals(0, failed.doneStages)
    }
}
