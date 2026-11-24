package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.AllowedApps
import dev.pocketagent.agent.afterValueLine
import dev.pocketagent.agent.valueLine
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

    private fun screen(pkg: String, vararg rows: Pair<String, String>, display: Int) = Observation(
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

    /** The usual virtual-display screen; [display] overrides it for the main-screen cases. */
    private fun screenOnMain(pkg: String, vararg rows: Pair<String, String>) = screen(pkg, *rows, display = 0)

    private fun screen(pkg: String, vararg rows: Pair<String, String>) = screen(pkg, *rows, display = display)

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
                launch = { _, pkg ->
                    launches += pkg
                    front = screens[pkg]
                    true
                },
                observe = { _ -> front },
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

    @Test
    fun aContinuationDoesNotReplayTheFinishedStageAndKeepsItsSlot() = runBlocking {
        // b13b H4/H5, end to end on the real state machine: stage A produces "hello"; stage B cannot be launched on
        // the (now gone) hidden display; the run moves to the owner's screen and continues. B must launch exactly
        // once there, A must not launch again, and B must see A's slot.
        val steps = plan(
            subtask("A", pkgA, produces = SlotName("body")),
            subtask("B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT))),
        )
        var front: Observation? = null
        val stageDisplays = mutableListOf<Int>()
        val launches = mutableListOf<String>()
        val slotsSeenByB = mutableListOf<Map<String, String>>()
        val screens = mapOf(pkgA to screen(pkgA, "hello" to "a1"), pkgB to screen(pkgB))
        val runner = StagedCrossAppRun(
            runId = "run-1",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 4,
            now = { 0L },
            launch = { display, pkg ->
                // On the hidden display B cannot come forward; once moved, it can.
                val ok = pkg == pkgA || display == 0
                if (ok) {
                    launches += pkg
                    front = screens[pkg]?.copy(displayId = display)
                }
                ok
            },
            // What the session does: it reads the display it is asked about, and the old one shows nothing new.
            observe = { display -> front?.takeIf { it.displayId == display } },
            runStep = { input ->
                stageDisplays += input.displayId
                if (input.pkg == pkgA) {
                    StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "hello"))
                } else {
                    slotsSeenByB += input.slots
                    StagedCrossAppRun.StepOutcome.Completed()
                }
            },
            factsOf = { observation ->
                observation.elements.mapNotNull { e -> e.label?.let { ObservedFact("run-1", e.pkg, it, "s", 0L) } }
            },
            log = {},
        )

        val first = runner.run()
        assertEquals("only A ran before the screen went away", listOf(pkgA), launches)
        assertTrue("B could not start: $first", first is StagedCrossAppRun.Result.Failed)
        assertFalse("and nothing was dispatched to B", (first as StagedCrossAppRun.Result.Failed).dispatched)
        assertEquals("A's stage is recorded as done", 1, first.doneStages)
        assertEquals("A's value is kept", mapOf("body" to "hello"), first.verified)

        // The owner agrees to continue on their screen.
        assertTrue(runner.resumeOn(0))
        val second = runner.run()

        assertTrue("the plan finished on the owner's screen: $second", second is StagedCrossAppRun.Result.Completed)
        assertEquals("A did not run again, B ran once", listOf(pkgA, pkgB), launches)
        assertEquals("B was given A's value", "hello", slotsSeenByB.single()["body"])
        assertEquals("B's engine is built for the owner's screen", listOf(4, 0), stageDisplays)
    }

    @Test
    fun aStageThatAlreadyDispatchedStopsInsteadOfContinuing() = runBlocking {
        // b13b H5: a failure after the stage may have acted is not continuable — continuing would replay it.
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val fake = Fake(AllowedApps(setOf(pkgA, pkgB)), steps, mapOf(pkgA to screen(pkgA), pkgB to screen(pkgB))) { _, _ ->
            StagedCrossAppRun.StepOutcome.Failed(CrossAppProblem.SlotMissing, reconcile = false)
        }

        val failed = fake.run() as StagedCrossAppRun.Result.Failed
        assertTrue("the stage ran, so it may have had an effect", failed.dispatched)
    }

    @Test
    fun aStageThatNeverLaunchedIsNotMarkedAsDispatched() = runBlocking {
        // Two apps: a single-app plan is not a staged task at all (requiresCard).
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val launches = mutableListOf<String>()
        val runner = StagedCrossAppRun(
            runId = "run-2",
            plan = steps,
            allowed = AllowedApps.of(steps),
            displayId = 4,
            now = { 0L },
            launch = { _, pkg -> launches += pkg; false },
            observe = { _ -> null },
            runStep = { StagedCrossAppRun.StepOutcome.Completed() },
            log = {},
        )

        val failed = runner.run() as StagedCrossAppRun.Result.Failed
        assertFalse("nothing touched the screen, so a continuation is safe", failed.dispatched)
        assertEquals(0, failed.doneStages)
        assertEquals("it tried the launch once", listOf(pkgA), launches)
    }

    @Test
    fun anOwnerInAnotherAppBetweenStagesHandsBack() = runBlocking {
        // b13b H10: the owner went to their own app while stage A ran. The next stage must not launch over them.
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val launches = mutableListOf<String>()
        var front: Observation? = screen(pkgA).copy(displayId = 0)
        // A different app the owner opened, on their own screen.
        val theirApp = "com.example.owner"
        val runner = StagedCrossAppRun(
            runId = "run-3",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 0,
            now = { 0L },
            launch = { _, pkg ->
                launches += pkg
                front = screen(pkg).copy(displayId = 0)
                true
            },
            observe = { _ -> front },
            runStep = { _ ->
                // Stage A finishes, and the owner switches to their own app before B is launched.
                front = screen(theirApp).copy(displayId = 0)
                StagedCrossAppRun.StepOutcome.Completed()
            },
            log = {},
            ownPackage = "dev.pocket.agent",
        )

        val result = runner.run()

        assertEquals(
            "the run hands back with the app it found",
            StagedCrossAppRun.Result.NeedsOwner(theirApp, CrossAppProblem.OtherAppInFront),
            result,
        )
        assertEquals("B was never launched over them", listOf(pkgA), launches)
    }

    @Test
    fun ourOwnChatInFrontIsNotTheOwnerGoingElsewhere() = runBlocking {
        // b13b H10's other half: the agent's own UI in front is not "the owner opened another app", so it must not
        // hand back. This is the exclusion the rule needs, and dropping it must be caught.
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val launches = mutableListOf<String>()
        var front: Observation? = screenOnMain(pkgA)
        val runner = StagedCrossAppRun(
            runId = "run-4",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 0,
            now = { 0L },
            launch = { _, pkg -> launches += pkg; front = screenOnMain(pkg); true },
            observe = { _ -> front },
            runStep = { _ ->
                // Our own chat comes forward between stages (the agent drew a notice, say).
                front = screenOnMain("<own>")
                StagedCrossAppRun.StepOutcome.Completed()
            },
            log = {},
            ownPackage = "<own>",
        )

        val result = runner.run()
        assertTrue("our own UI is not an intrusion: $result", result is StagedCrossAppRun.Result.Completed)
        assertEquals(listOf(pkgA, pkgB), launches)
    }

    @Test
    fun aStageThatRanAndWhoseValueDoesNotCheckOutIsNotContinuable() = runBlocking {
        val steps = plan(
            subtask("A", pkgA, produces = SlotName("body")),
            subtask("B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT))),
        )
        val fake = Fake(
            AllowedApps(setOf(pkgA, pkgB)), steps, mapOf(pkgA to screen(pkgA, "hello" to "a1"), pkgB to screen(pkgB)),
        ) { _, _ -> StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "something else")) }
        val result = fake.run()
        val failed = result as? StagedCrossAppRun.Result.Failed
        assertTrue("it ran, so it is not started again elsewhere: $result", failed == null || failed.dispatched)
        assertTrue("and it is not a success: $result", result !is StagedCrossAppRun.Result.Completed)
    }

    @Test
    fun theAnswerIsTheLastStagesOwnWords() = runBlocking {
        // 5560, 11-24: the owner asked for the Android version and the chat showed the plan's title.
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val fake = Fake(AllowedApps(setOf(pkgA, pkgB)), steps, mapOf(pkgA to screen(pkgA), pkgB to screen(pkgB))) { _, input ->
            StagedCrossAppRun.StepOutcome.Completed(answer = if (input.pkg == pkgA) "opened" else "Android 14")
        }
        assertEquals("Android 14", (fake.run() as StagedCrossAppRun.Result.Completed).answer)
    }

    @Test
    fun aLastStageThatSaidNothingPutsNoWordsInItsMouth() = runBlocking {
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val fake = Fake(AllowedApps(setOf(pkgA, pkgB)), steps, mapOf(pkgA to screen(pkgA), pkgB to screen(pkgB))) { _, input ->
            StagedCrossAppRun.StepOutcome.Completed(answer = if (input.pkg == pkgA) "opened" else "")
        }
        assertEquals("", (fake.run() as StagedCrossAppRun.Result.Completed).answer)
    }

    @Test
    fun aPackageTheStageAdoptedIsNotTheOwnerLeaving() = runBlocking {
        // b14: the model tapped into Settings' search app (com.google.android.settings.intelligence) during stage A and
        // that was adopted on evidence. Between stages that app is still in front; it is the agent's own doing, so the
        // run continues instead of handing back.
        val searchApp = "com.google.android.settings.intelligence"
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val launches = mutableListOf<String>()
        var front: Observation? = screenOnMain(pkgA)
        val runner = StagedCrossAppRun(
            runId = "run-adopted",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 0,
            now = { 0L },
            launch = { _, pkg -> launches += pkg; front = screenOnMain(pkg); true },
            observe = { _ -> front },
            runStep = { input ->
                if (input.pkg == pkgA) {
                    // The model opened the search app; its loop's evidence adopted it, and the stage ends there.
                    front = screenOnMain(searchApp)
                    StagedCrossAppRun.StepOutcome.Completed(adopted = setOf(pkgA, searchApp))
                } else {
                    StagedCrossAppRun.StepOutcome.Completed()
                }
            },
            log = {},
            ownPackage = "dev.pocket.agent",
        )

        val result = runner.run()

        assertTrue("the adopted package is not an intrusion: $result", result is StagedCrossAppRun.Result.Completed)
        assertEquals("and B still launched (front was not B)", listOf(pkgA, pkgB), launches)
    }

    @Test
    fun aPackageWithNoEvidenceStillHandsBack() = runBlocking {
        // The control for b14: the same shape of test, but this front app was never adopted by any stage.
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val launches = mutableListOf<String>()
        val theirApp = "com.example.owner"
        var front: Observation? = screenOnMain(pkgA)
        val runner = StagedCrossAppRun(
            runId = "run-no-evidence",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 0,
            now = { 0L },
            launch = { _, pkg -> launches += pkg; front = screenOnMain(pkg); true },
            observe = { _ -> front },
            runStep = { _ ->
                front = screenOnMain(theirApp)
                StagedCrossAppRun.StepOutcome.Completed()
            },
            log = {},
            ownPackage = "dev.pocket.agent",
        )

        val result = runner.run()

        assertEquals(
            StagedCrossAppRun.Result.NeedsOwner(theirApp, CrossAppProblem.OtherAppInFront),
            result,
        )
        assertEquals("B never launched over them", listOf(pkgA), launches)
    }

    @Test
    fun aBlockedPackageIsNeverExcusedByAdoption() = runBlocking {
        // b14 item 2: adoption cannot widen the rule past the blocklist. Even if a stage claimed to adopt it, a bank's
        // app in front is still a hand-back.
        // A real entry from the blocklist: `AppBlocklist.blocked` is the rule that cannot be widened.
        val blocked = "com.icbc"
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val launches = mutableListOf<String>()
        var front: Observation? = screenOnMain(pkgA)
        val runner = StagedCrossAppRun(
            runId = "run-blocked",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 0,
            now = { 0L },
            launch = { _, pkg -> launches += pkg; front = screenOnMain(pkg); true },
            observe = { _ -> front },
            runStep = { _ ->
                front = screenOnMain(blocked)
                StagedCrossAppRun.StepOutcome.Completed(adopted = setOf(pkgA, blocked))
            },
            log = {},
            ownPackage = "dev.pocket.agent",
        )

        val result = runner.run()

        assertEquals(
            "a blocked package hands back even when a stage says it adopted it",
            StagedCrossAppRun.Result.NeedsOwner(blocked, CrossAppProblem.OtherAppInFront),
            result,
        )
        assertEquals(listOf(pkgA), launches)
    }

    /** Runs A → B → C on the main screen; stage B ends with [frontAfterB] in front, and adopted only its own app. */
    private fun threeStages(frontAfterB: String): Pair<StagedCrossAppRun.Result, List<String>> = runBlocking {
        val pkgC = "com.example.c"
        val launches = mutableListOf<String>()
        var front: Observation? = screenOnMain(pkgA)
        val runner = StagedCrossAppRun(
            runId = "run-three",
            plan = plan(subtask("A", pkgA), subtask("B", pkgB), subtask("C", pkgC)),
            allowed = AllowedApps(setOf(pkgA, pkgB, pkgC)),
            displayId = 0,
            now = { 0L },
            launch = { _, pkg -> launches += pkg; front = screenOnMain(pkg); true },
            observe = { _ -> front },
            runStep = { input ->
                when (input.pkg) {
                    pkgA -> {
                        front = screenOnMain("com.example.helper")
                        StagedCrossAppRun.StepOutcome.Completed(adopted = setOf(pkgA, "com.example.helper"))
                    }
                    pkgB -> {
                        front = screenOnMain(frontAfterB)
                        StagedCrossAppRun.StepOutcome.Completed(adopted = setOf(pkgB))
                    }
                    else -> StagedCrossAppRun.StepOutcome.Completed()
                }
            },
            log = {},
            ownPackage = "dev.pocket.agent",
        )
        runner.run() to launches
    }

    @Test
    fun anAppFromTwoStagesAgoInFrontIsTheOwnerGoingBackToIt() {
        val (result, launches) = threeStages(frontAfterB = pkgA)
        assertEquals(StagedCrossAppRun.Result.NeedsOwner(pkgA, CrossAppProblem.OtherAppInFront), result)
        assertEquals(listOf(pkgA, pkgB), launches)
    }

    @Test
    fun whatAnEarlierStageAdoptedIsNotExcusedLater() {
        val (result, launches) = threeStages(frontAfterB = "com.example.helper")
        assertEquals(
            StagedCrossAppRun.Result.NeedsOwner("com.example.helper", CrossAppProblem.OtherAppInFront), result,
        )
        assertEquals(listOf(pkgA, pkgB), launches)
    }

    @Test
    fun threeStagesWithNobodyInTheWayFinish() {
        assertTrue(threeStages(frontAfterB = pkgB).first is StagedCrossAppRun.Result.Completed)
    }

    private fun failing(outcome: StagedCrossAppRun.StepOutcome.Failed) = runBlocking {
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        Fake(AllowedApps(setOf(pkgA, pkgB)), steps, mapOf(pkgA to screen(pkgA), pkgB to screen(pkgB))) { _, _ -> outcome }
            .run() as StagedCrossAppRun.Result.Failed
    }

    @Test
    fun aStageThatSentNothingIsNotMarkedAsDispatched() {
        // 5560, 11-23: a stage whose model was never asked was reported as "already touched the screen".
        assertFalse(failing(StagedCrossAppRun.StepOutcome.Failed(CrossAppProblem.SlotMissing, dispatched = false)).dispatched)
    }

    @Test
    fun theOwnerIsToldHowTheStageReallyEnded() {
        val ended = LoopResult.HandedBack(LoopHandback.STRANDED, "why")
        assertEquals(ended, failing(StagedCrossAppRun.StepOutcome.Failed(CrossAppProblem.SlotMissing, ended = ended)).ending())
        val asked = LoopResult.Ask("which one?")
        assertEquals(asked, failing(StagedCrossAppRun.StepOutcome.Failed(CrossAppProblem.SlotMissing, ended = asked)).ending())
    }

    @Test
    fun somethingThatMayHaveBeenSentOutranksHowTheStageEnded() {
        val ending = failing(
            StagedCrossAppRun.StepOutcome.Failed(
                CrossAppProblem.SlotMissing, reconcile = true, ended = LoopResult.HandedBack(LoopHandback.STRANDED),
            ),
        ).ending()
        assertEquals(LoopHandback.UNCERTAIN, (ending as LoopResult.HandedBack).reason)
    }

    @Test
    fun aResumedStageIsToldWhatItAlreadyDid() = runBlocking {
        // b16 item 5: after a lost display the same stage continues on the owner's screen. The prompt must carry what
        // it already did, so the model looks at the new screen before deciding instead of redoing the stage.
        val steps = plan(subtask("A", pkgA, produces = SlotName("body")), subtask("B", pkgB))
        val seen = mutableListOf<List<String>>()
        var front: Observation? = screen(pkgA, "hello" to "a1")
        val screens = mapOf(pkgA to screen(pkgA, "hello" to "a1"), pkgB to screen(pkgB))
        val runner = StagedCrossAppRun(
            runId = "run-resume",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 4,
            now = { 0L },
            launch = { d, pkg -> front = screens[pkg]?.copy(displayId = d); true },
            observe = { _ -> front },
            runStep = { input ->
                seen += input.alreadyDone
                if (input.pkg == pkgA) StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "hello"))
                else StagedCrossAppRun.StepOutcome.Completed()
            },
            factsOf = { o -> o.elements.mapNotNull { e -> e.label?.let { ObservedFact("run-resume", e.pkg, it, "s", 0L) } } },
            log = {},
        )

        assertTrue(runner.resumeOn(0, alreadyDone = listOf("tapped Network", "read the version")))
        val result = runner.run()

        assertTrue("the plan finished: $result", result is StagedCrossAppRun.Result.Completed)
        assertEquals("the first stage did it before the move", listOf("tapped Network", "read the version"), seen[0])
        assertEquals("and the next stage starts clean", emptyList<String>(), seen[1])
    }

    // ---- b17: the OCR audit's staged findings ------------------------------------------------

    @Test
    fun anotherAppInFrontBetweenStagesHandsBackInsteadOfOpeningOverIt() = runBlocking {
        // b17 item 8: when the app never comes forward the run must not start the next one over the owner's screen.
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        var front: Observation? = screenOnMain(pkgA)
        val runner = StagedCrossAppRun(
            runId = "run-b17-8",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 0,
            now = { 0L },
            // The launch "succeeds" but the app never actually comes forward.
            launch = { _, _ -> true },
            observe = { _ -> front },
            runStep = { _ ->
                front = screenOnMain("com.example.owner")
                StagedCrossAppRun.StepOutcome.Completed()
            },
            log = {},
            ownPackage = "dev.pocket.agent",
        )

        val result = runner.run()
        assertTrue("handed back rather than opening B over them: $result", result is StagedCrossAppRun.Result.NeedsOwner)
    }

    @Test
    fun evidenceFromTheOwnersOwnAppIsNotASlotValue() = runBlocking {
        // b17 item 10: on the owner's screen a coincidental value in their app must not verify this stage's slot.
        val steps = plan(subtask("A", pkgA, produces = SlotName("body")), subtask("B", pkgB))
        var front: Observation? = screenOnMain(pkgA, "hello" to "a1")
        val runner = StagedCrossAppRun(
            runId = "run-b17-10",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 0,
            now = { 0L },
            launch = { _, pkg -> front = screenOnMain(pkg); true },
            observe = { _ -> front },
            runStep = { input ->
                if (input.ordinal == 0) {
                    // The owner's own app comes forward and happens to contain the same word.
                    front = screenOnMain("com.example.owner", "hello" to "o1")
                    StagedCrossAppRun.StepOutcome.Completed(claimed = mapOf(SlotName("body") to "hello"))
                } else {
                    StagedCrossAppRun.StepOutcome.Completed()
                }
            },
            log = {},
            ownPackage = "dev.pocket.agent",
        )

        val result = runner.run()
        assertTrue("the value was not accepted from another app: $result", result is StagedCrossAppRun.Result.Failed)
        assertEquals(CrossAppProblem.SlotAltered, (result as StagedCrossAppRun.Result.Failed).problem)
    }

    @Test
    fun noFurtherStageIsOpenedOnceTheBudgetIsSpent() = runBlocking {
        // b17 item 11.
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB))
        val launches = mutableListOf<String>()
        var front: Observation? = screenOnMain(pkgA)
        val runner = StagedCrossAppRun(
            runId = "run-b17-11",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 0,
            now = { 0L },
            launch = { _, pkg -> launches += pkg; front = screenOnMain(pkg); true },
            observe = { _ -> front },
            runStep = { _ -> StagedCrossAppRun.StepOutcome.Completed() },
            log = {},
            ownPackage = "dev.pocket.agent",
            spent = { LoopHandback.TIME },
        )

        val result = runner.run()
        assertTrue("nothing was opened: $launches", launches.isEmpty())
        assertEquals("and the owner is told which limit", LoopResult.HandedBack(LoopHandback.TIME), (result as StagedCrossAppRun.Result.Failed).ending())
    }

    /** A main-screen run of two stages; [afterFirst] is what is in front once the first one is done. */
    private fun mainRun(
        second: String, launches: MutableList<String>, third: String? = null, ownInFront: Boolean = false, adopted: Set<String> = emptySet(), afterFirst: () -> Observation?,
    ): StagedCrossAppRun.Result = runBlocking {
        var front: Observation? = screenOnMain(pkgA)
        var ran = 0
        // The stage's own last read still shows its app; what comes to the front after that is [afterFirst].
        var ended = false
        StagedCrossAppRun(
            runId = "run-main", plan = plan(*listOfNotNull(subtask("A", pkgA), subtask("B", second), third?.let { subtask("C", it) }).toTypedArray()), allowed = AllowedApps(setOf(pkgA, pkgB)), displayId = 0, now = { 0L },
            launch = { _, pkg -> launches += pkg; front = screenOnMain(pkg); true },
            observe = { _ -> front.also { if (ended) { ended = false; front = afterFirst() } } },
            runStep = { _ -> if (ran++ == 0) ended = true; StagedCrossAppRun.StepOutcome.Completed(adopted = adopted) },
            log = {}, ownInFront = { ownInFront },
        ).run()
    }

    @Test
    fun aScreenThatCannotBeReadIsNotOpenedOver() {
        val launches = mutableListOf<String>()
        val result = mainRun(pkgB, launches) { null }
        assertEquals("B was not opened over it", listOf(pkgA), launches)
        assertEquals(LoopHandback.NO_VIEW, ((result as StagedCrossAppRun.Result.Failed).ending() as LoopResult.HandedBack).reason)
    }

    @Test
    fun ourOwnChatInFrontReadsAsNothingAndIsNotSomeoneElses() {
        val launches = mutableListOf<String>()
        val result = mainRun(pkgB, launches, ownInFront = true) { null }
        assertEquals(listOf(pkgA, pkgB), launches)
        assertTrue("$result", result is StagedCrossAppRun.Result.Completed)
    }

    @Test
    fun theSameAppIsOpenedAgainWhenWhatItOpenedIsInFront() {
        val launches = mutableListOf<String>()
        val result = mainRun(pkgA, launches, third = pkgB, adopted = setOf(pkgB)) { screenOnMain(pkgB) }
        assertEquals("A again, B is what is in front", listOf(pkgA, pkgA), launches.take(2))
        assertTrue("$result", result is StagedCrossAppRun.Result.Completed)
    }

    @Test
    fun theValueAndTheOwnersAnswerAreReadApart() {
        assertEquals("14", "14\n这台手机是安卓 14。".valueLine())
        assertEquals("这台手机是安卓 14。", "14\n这台手机是安卓 14。".afterValueLine())
        assertEquals("a value alone is the answer", "14", " 14 ".afterValueLine())
    }

    @Test
    fun theLastStageIsGivenTheOwnersQuestion() = runBlocking {
        // b17 item 13: a last stage that also reads a slot must still answer the person.
        val steps = plan(subtask("A", pkgA), subtask("B", pkgB, produces = SlotName("body")))
        val asked = mutableListOf<String?>()
        var front: Observation? = screenOnMain(pkgA)
        val runner = StagedCrossAppRun(
            runId = "run-b17-13",
            plan = steps,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 0,
            now = { 0L },
            launch = { _, pkg -> front = screenOnMain(pkg); true },
            observe = { _ -> front },
            runStep = { input -> asked += input.answerOwner; StagedCrossAppRun.StepOutcome.Completed() },
            log = {},
            ownPackage = "dev.pocket.agent",
            ownerQuestion = "有没有新消息",
        )

        runner.run()
        assertEquals("only the last stage is asked to answer", listOf(null, "有没有新消息"), asked)
    }
}
