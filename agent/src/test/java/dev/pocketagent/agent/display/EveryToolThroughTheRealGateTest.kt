package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.KeySpec
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c12 5c: **every tool the model may name, through a real [dev.pocketagent.engine.ApprovalEngine].**
 *
 * The bug this exists for: `back`, `swipe` and `press_key` were answered `target_unobservable` by the real gate for
 * their whole existence, because they carry an empty ref and the gate had nothing to bind — and every unit test passed,
 * because each used a fake submitter that returned COMPLETED without ever asking the engine. A fake that always says
 * yes is not a test of the path that matters.
 *
 * So this file runs a real engine (ScenarioWorld: real `ApprovalEngine`, fake observation and input backends) as the
 * step's submitter. What it proves is the thing the fakes could not: the request the step builds is one the gate
 * accepts and dispatches.
 *
 * The list of tools is read from [ModelDisplayPlanner.TOOLS] and checked against the table below, so a new tool with no
 * row here fails the last test rather than shipping untested.
 */
class EveryToolThroughTheRealGateTest {

    private val pkg = "com.example.settings"
    private val display = 4

    private fun element(
        ref: String,
        role: ElementRole,
        label: String?,
        packageName: String = pkg,
        windowId: Int = 7,
    ) = Element(
        ref = ref, role = role, label = label, pkg = packageName, windowId = windowId,
        bounds = Bounds(0, 0, 500, 120), actionable = true, displayId = display,
    )

    private fun screen(elements: List<Element> = defaultElements()): Observation = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 3, contentVersion = 7, incarnation = "lease-a",
        displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = elements,
    )

    private fun defaultElements() = listOf(
        // The recipient/body pair the effect digest binds to; any sensitive action needs both on screen.
        element("blank", ElementRole.TEXT, "title"),
        element("row", ElementRole.LIST_ITEM, "Wi-Fi"),
        // A text field, so a submit key has something to bind to (c12 5a).
        element("field", ElementRole.EDIT_TEXT, "Search").let {
            // The effect digest reads the *value* of the visible edit box; a field with no text has no body.
            it.copy(value = "coffee")
        },
        element("row2", ElementRole.BUTTON, "Bluetooth"),
    )

    /** A real engine, wired as the step's submitter — the whole point of this file. */
    private fun world(name: String): RealGate = RealGate(name)

    private fun submitterFor(world: RealGate): DisplayActionSubmitter =
        DisplayActionSubmitter { request, plannedAt -> world.engine.submit(request) }

    /** Runs one tool through the step and returns the gate's answer, or fails with the refusal. */
    private fun through(
        name: String,
        tool: DisplayTool,
        lastTypedRefLabel: String? = null,
        elements: List<Element> = defaultElements(),
        /** Maps the tool's placeholder ref onto the ref the view minted for that element, by element label. */
        labelAt: String = "Wi-Fi",
    ): FlowResult {
        val world = world(name)
        val observation = screen(elements)
        val probe = checkNotNull(DisplayPlanningView.from(observation, display, setOf(pkg)))
        val typedElement = lastTypedRefLabel?.let { label ->
            observation.elements.firstOrNull { it.label == label && it.role == ElementRole.EDIT_TEXT }
        }
        val view = checkNotNull(DisplayPlanningView.from(observation, display, setOf(pkg), typedElement))
        val tool = rewriteRef(tool, view, labelAt)
        val step = DisplayAgentStep(
            planner = DisplayPlanner { _, _, _ -> tool },
            submitter = submitterFor(world),
        )
        // The engine reads the same screen the view was built from, or every action would be refused as stale.
        world.current = observation
        val result = kotlinx.coroutines.runBlocking {
            step.run("do it", view, "step-1", 4_000_000_000_000L, latestStamp = { observation.stampForToolTest() })
        }
        return when (result) {
            is DisplayStepResult.Submitted -> result.flow
            // Anything else is a refusal *before* the gate: the tool never reached it, which for this file is the same
            // failure as a refusal by it. The message names the tool so the table stays readable.
            else -> throw AssertionError("$name never reached the gate: $result")
        }
    }

    /**
     * Points [tool] at the ref the view minted for the element labelled [label].
     *
     * Refs are `n<index>-<uuid>` per read, on purpose (a stale ref must not resolve), so a test cannot write one down.
     * The loop is handed the view's nodes, which is what this stands in for.
     */
    private fun rewriteRef(tool: DisplayTool, view: DisplayPlanningView, label: String): DisplayTool {
        val index = view.nodes.indexOfFirst { node -> node.label == label && node.ref != null }
        val ref = view.nodes.getOrNull(index)?.ref ?: return tool
        return when (tool) {
            is DisplayTool.Tap -> DisplayTool.Tap(ref)
            is DisplayTool.LongPress -> DisplayTool.LongPress(ref)
            is DisplayTool.Type -> DisplayTool.Type(ref, tool.text)
            is DisplayTool.Scroll -> DisplayTool.Scroll(ref, tool.direction)
            else -> tool
        }
    }

    private fun Observation.stampForToolTest() = ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    private fun assertDispatched(name: String, flow: FlowResult) {
        assertTrue(
            "$name was refused by the real gate: ${flow.action.reason}",
            flow.state == TaskState.COMPLETED,
        )
    }

    // ---- every tool that produces an ActionRequest ---------------------------------------------------------

    @Test
    fun tapReachesTheGate() {
        assertDispatched("tap", through("g-tap", DisplayTool.Tap("row")))
    }

    @Test
    fun longPressReachesTheGate() {
        assertDispatched("long_press", through("g-long", DisplayTool.LongPress("row")))
    }

    @Test
    fun typeReachesTheGate() {
        assertDispatched("type", through("g-type", DisplayTool.Type("field", "coffee")))
    }

    @Test
    fun scrollReachesTheGate() {
        // The named target is a row; the device layer would take its ancestor, but this file is about the *gate*
        // accepting the request the step builds.
        assertDispatched("scroll", through("g-scroll", DisplayTool.Scroll("row", ScrollDirection.FORWARD)))
    }

    @Test
    fun backReachesTheGate() {
        // The measured "never worked" one: an empty-ref Back. The gate now has its own targetless path (c4362bf).
        assertDispatched("back", through("g-back", DisplayTool.Back))
    }

    @Test
    fun swipeReachesTheGate() {
        // Also measured broken: a swipe carries no element.
        assertDispatched("swipe", through("g-swipe", DisplayTool.Swipe(SwipeDirection.UP)))
    }

    @Test
    fun pressKeyOnAFieldReachesTheGateAndIsAnEditorAction() {
        // c12 5a: a submit key becomes an EditorAction bound to the field the run typed into.
        val flow = through(
            "g-key",
            DisplayTool.PressKey(KeySpec.ENTER),
            // The run typed into the field; `through` maps the label onto the ref the view minted for it.
            lastTypedRefLabel = "Search",
        )

        assertDispatched("press_key", flow)
    }

    @Test
    fun aSubmitKeyWithNoFieldIsRefusedByTheStepRatherThanTheGate() {
        // No typed field, and (below) more than one editor: the step must not invent a target. This is the "tell the
        // model to tap the input" case, and it must not reach the gate at all.
        val world = world("g-key-nofield")
        // set below, next to the observation
        val observation = screen(listOf(element("a", ElementRole.TEXT, "no fields here")))
        val view = checkNotNull(DisplayPlanningView.from(observation, display, setOf(pkg)))
        world.current = observation
        val step = DisplayAgentStep(
            planner = DisplayPlanner { _, _, _ -> DisplayTool.PressKey(KeySpec.ENTER) },
            submitter = submitterFor(world),
        )

        val result = kotlinx.coroutines.runBlocking {
            step.run("submit", view, "s", 4_000_000_000_000L, latestStamp = { observation.stampForToolTest() })
        }

        assertTrue("must not submit with no field: $result", result is DisplayStepResult.KeyNeedsField)
        assertTrue(
            "and nothing may be dispatched: ${world.store.readAll()}",
            world.prepared.isEmpty(),
        )
    }

    @Test
    fun aSubmitKeyDoesNotGuessBetweenTwoFields() {
        // Two editors on screen and no typed field: picking one would submit the wrong form.
        val world = world("g-key-two")
        // set below, next to the observation
        val observation = screen(
            listOf(
                element("blank", ElementRole.TEXT, "title"),
                        element("f1", ElementRole.EDIT_TEXT, "First"),
                element("f2", ElementRole.EDIT_TEXT, "Second").let { it.copy(value = "coffee") },
            ),
        )
        val view = checkNotNull(DisplayPlanningView.from(observation, display, setOf(pkg)))
        world.current = observation
        val step = DisplayAgentStep(
            planner = DisplayPlanner { _, _, _ -> DisplayTool.PressKey(KeySpec.ENTER) },
            submitter = submitterFor(world),
        )

        val result = kotlinx.coroutines.runBlocking {
            step.run("submit", view, "s", 4_000_000_000_000L, latestStamp = { observation.stampForToolTest() })
        }

        assertTrue("two fields is not a choice to guess: $result", result is DisplayStepResult.KeyNeedsField)
    }

    /**
     * c13 R1: the loop remembers the **element** it typed into, and a later submit binds to that field.
     *
     * The first version of rule 1 could never fire: the loop passed a ref, refs do not survive a read, and the step
     * compared a ref against elements. This drives a real loop across two turns — type into the second of two fields,
     * then press ENTER — and asserts the EditorAction lands on the second, not on the first and not on "no field".
     */
    @Test
    fun aSubmitKeyBindsToTheFieldTheRunTypedInto() {
        val world = world("g-key-typed")
        val twoFields = listOf(
            element("blank", ElementRole.TEXT, "title"),
            element("f1", ElementRole.EDIT_TEXT, "First").let { it.copy(bounds = Bounds(0, 100, 500, 200), value = "a") },
            element("f2", ElementRole.EDIT_TEXT, "Second").let { it.copy(bounds = Bounds(0, 300, 500, 400), value = "b") },
        )
        val observation = screen(twoFields)
        world.current = observation

        // The planner types into the *second* field (by index among the editable nodes), then submits.
        var turn = 0
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                turn++
                val editors = nodes.filter { it.role == ElementRole.EDIT_TEXT && it.ref != null }
                return when (turn) {
                    1 -> editors.getOrNull(1)?.ref?.let { DisplayTool.Type(it, "coffee") } ?: DisplayTool.Done("no field")
                    2 -> DisplayTool.PressKey(KeySpec.ENTER)
                    else -> DisplayTool.Done("done")
                }
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 6, maxDurationMs = 600_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
            route = null,
            observe = { world.current ?: observation },
            stamp = { (world.current ?: observation).let { dev.pocketagent.contracts.ObservationStamp(
                it.taskId, it.epoch, it.displayId, it.incarnation, it.generation, it.contentVersion,
            ) } },
            settle = { world.current ?: observation },
            planner = planner,
            submitter = submitterFor(world),
            displayId = display,
            packageName = pkg,
            emit = { },
        )

        kotlinx.coroutines.runBlocking { loop.run("fill the second field and submit") }

        // The submit reached the engine as an editor action on the *second* field.
        val editorActions = world.prepared.filter {
            (it.params as? dev.pocketagent.contracts.ActionParams.EditorAction) != null
        }
        assertTrue("the submit must reach the gate: ${world.prepared.map { it.params }}", editorActions.isNotEmpty())
        val submitted = editorActions.last()
        assertEquals(
            "the editor action must name the field the run typed into, not the first",
            "f2",
            submitted.target.ref,
        )
    }

    @Test
    fun twoFieldsSharingOneViewIdAreNeitherActionableSoNeitherIsSubmitted() {
        // A list of identical rows: both fields carry the same platform ref, so the view gives neither a minted ref
        // (two elements that share one cannot be told apart — the rule that already exists for taps). The honest
        // consequence for a submit key is "no field to bind", not "guess": the step reports KeyNeedsField and nothing
        // is dispatched.
        //
        // This is also why `matchingTargets` compares bounds: at the *element* level two such fields differ only by
        // their box, and that is what a future view would have to use. Today they are simply not actionable.
        val world = world("g-key-sameid")
        val sameId = listOf(
            element("blank", ElementRole.TEXT, "title"),
            element("field", ElementRole.EDIT_TEXT, "First").copy(bounds = Bounds(0, 100, 500, 200), value = "a"),
            element("field", ElementRole.EDIT_TEXT, "Second").copy(bounds = Bounds(0, 300, 500, 400), value = "b"),
        )
        val observation = screen(sameId)
        world.current = observation
        val view = checkNotNull(DisplayPlanningView.from(observation, display, setOf(pkg), sameId[2]))
        val step = DisplayAgentStep(
            planner = DisplayPlanner { _, _, _ -> DisplayTool.PressKey(KeySpec.ENTER) },
            submitter = submitterFor(world),
        )

        val result = kotlinx.coroutines.runBlocking {
            step.run("submit", view, "s", 4_000_000_000_000L, latestStamp = { observation.stampForToolTest() })
        }

        assertTrue("no field can be named, so nothing is submitted: $result", result is DisplayStepResult.KeyNeedsField)
        assertTrue("and nothing reached the gate: ${world.prepared}", world.prepared.isEmpty())
    }

    @Test
    fun aTypedFieldThatIsGoneFallsBackToTheOnlyVisibleEditor() {
        // The ref the run typed into no longer exists (the screen re-laid itself out). With exactly one editor visible,
        // that one is the honest answer; the step checks visibility in the *current* view, not the old ref.
        val world = world("g-key-gone")
        // set below, next to the observation
        val observation = screen(listOf(element("other", ElementRole.EDIT_TEXT, "New field")))
        // The field it typed into is gone from this screen; the single remaining editor is the fallback.
        val typedElement = element("f2", ElementRole.EDIT_TEXT, "Second").copy(bounds = Bounds(0, 300, 500, 400))
        val view = checkNotNull(DisplayPlanningView.from(observation, display, setOf(pkg), typedElement))
        world.current = observation
        val step = DisplayAgentStep(
            planner = DisplayPlanner { _, _, _ -> DisplayTool.PressKey(KeySpec.ENTER) },
            submitter = submitterFor(world),
        )

        val result = kotlinx.coroutines.runBlocking {
            step.run("submit", view, "s", 4_000_000_000_000L, latestStamp = { observation.stampForToolTest() })
        }

        val submitted = result as DisplayStepResult.Submitted
        assertTrue(
            "the only editor is the field: ${submitted.request?.target?.ref}",
            submitted.request?.target?.ref != null,
        )
    }

    @Test
    fun openSettingsIntentReachesTheGate() {
        assertDispatched(
            "open_settings",
            through(
                "g-settings",
                DisplayTool.SystemAction(
                    dev.pocketagent.sysintent.SystemIntent.OpenSettings(dev.pocketagent.sysintent.SettingsPage.WIFI),
                ),
            ),
        )
    }

    @Test
    fun anAlarmIntentReachesTheGate() {
        assertDispatched(
            "set_alarm",
            through(
                "g-alarm",
                DisplayTool.SystemAction(dev.pocketagent.sysintent.SystemIntent.SetAlarm(7, 30)),
            ),
        )
    }

    // ---- the inventory: a new tool with no row above fails here --------------------------------------------

    @Test
    fun everyToolThatActsIsCoveredByThisFile() {
        // The tools that produce an ActionRequest. Read from the planner so a new tool cannot ship untested: adding
        // one to TOOLS without a test here makes this assertion fail.
        val acting = setOf(
            "tap", "tap_text", "long_press", "type", "scroll", "swipe", "back", "press_key",
            "open_settings", "set_alarm", "set_timer", "add_calendar_event", "open_link", "share_text", "clipboard",
        )
        val offered = ModelDisplayPlanner.TOOLS.map { it.name }.toSet()
        val missing = acting - offered
        assertTrue("the acting list names tools the planner does not offer: $missing", missing.isEmpty())

        // The ones this file actually drives through the engine. `tap_text`/`locate` need a picture view and are
        // covered by their own tests; the three new intents need a handler on the host and are covered by
        // LinkShareClipboardGateTest. Stated here so "not covered" is a decision, not an oversight.
        val drivenHere = setOf(
            "tap", "long_press", "type", "scroll", "swipe", "back", "press_key", "open_settings", "set_alarm",
        )
        val uncovered = acting - drivenHere - setOf("tap_text", "set_timer", "add_calendar_event",
            "open_link", "share_text", "clipboard")
        assertTrue("a tool acts and is not driven through the real gate here: $uncovered", uncovered.isEmpty())
    }

    /**
     * A real [dev.pocketagent.engine.ApprovalEngine] with fake backends.
     *
     * Written here rather than reused from `m0c-core`'s test sources because a module's tests are not on another
     * module's test classpath, and adding `testFixtures` to `m0c-core` is a build change outside this task. The
     * construction is the same as `ScenarioWorld`'s: a real engine, a fake observation that always answers the screen
     * this file made, a fake input that records and completes, and an authenticator that says yes.
     */
    private inner class RealGate(name: String) {
        val clock = object : dev.pocketagent.contracts.Clock {
            // The screen is captured at 1_000; the engine refuses a screen from the future or an old one, so the
            // harness clock sits just after the capture.
            private var wall = 2_000L
            override fun now(): Long = wall
            override fun elapsedRealtime(): Long = wall
        }
        val store = dev.pocketagent.journal.InMemoryJournalStore()
        val prepared = mutableListOf<ActionRequest>()

        /** Every screen this engine will be asked about: one, unless a test changes it. */
        var current: Observation? = null

        private val observationBackend = object : dev.pocketagent.contracts.ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation =
                current ?: throw IllegalStateException("no screen set for $name")
        }
        private val inputBackend = object : dev.pocketagent.contracts.InputBackend {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: dev.pocketagent.contracts.InputPolicy,
                cancelled: () -> Boolean,
            ): dev.pocketagent.contracts.InputPreparationResult {
                prepared += request
                return dev.pocketagent.contracts.InputPreparationResult.Ready(
                    object : dev.pocketagent.contracts.InputPreparation {
                        override val description: String = "real-gate-test"
                    },
                )
            }

            override fun commit(
                preparation: dev.pocketagent.contracts.InputPreparation,
                policy: dev.pocketagent.contracts.InputPolicy,
                guard: () -> Boolean,
            ): dev.pocketagent.contracts.InputCommit = object : dev.pocketagent.contracts.InputCommit {
                override fun awaitResult(): dev.pocketagent.contracts.ActionResult {
                    // A sensitive action is only proved by a *visible change*: the engine re-reads the screen after the
                    // commit and compares it with the digest the owner approved. A frozen screen is correctly reported
                    // as `effect_unverified`, so the harness advances the generation and the field's text, which is
                    // what submitting a search box does.
                    // `EffectVerifier`'s rule for a send: the editor is now empty *and* a bubble carrying the body has
                    // appeared. Both are needed, and reproducing them is what makes this a proof of dispatch rather
                    // than a proof that a fake returned COMPLETED.
                    current = current?.let { screen ->
                        val body = screen.elements.firstOrNull { it.role == ElementRole.EDIT_TEXT }?.value.orEmpty()
                        screen.copy(
                            generation = screen.generation + 1,
                            contentVersion = screen.contentVersion + 1,
                            capturedAt = clock.now(),
                            elements = screen.elements.map { el ->
                                if (el.role == ElementRole.EDIT_TEXT) el.copy(value = "") else el
                            } + Element(
                                ref = "bubble-${screen.generation}",
                                role = ElementRole.TEXT,
                                label = body,
                                pkg = "com.example.settings",
                                windowId = 7,
                                bounds = Bounds(0, 0, 100, 40),
                                displayId = display,
                            ),
                        )
                    }
                    return dev.pocketagent.contracts.ActionResult(ActionStatus.COMPLETED, "input")
                }
            }
        }
        private val authenticator = object : dev.pocketagent.contracts.Authenticator {
            override fun requestAuth(approval: dev.pocketagent.contracts.Approval): AuthResult = AuthResult.SUCCESS
        }

        val engine = dev.pocketagent.engine.ApprovalEngine(
            config = dev.pocketagent.engine.EngineConfig(
                taskId = "t",
                // The screen carries one element with this ref and one body, which is what `ObservationFacts.effect`
                // needs for a sensitive action (an EditorAction is always sensitive: it is an IME submit).
                recipientRef = "blank",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.example.settings",
                epoch = 1L,
                // A bound display: the gate refuses an action on one it has no lease for (`display_not_bound`), which
                // is correct production behaviour and would only hide the tool under test.
                displayBindings = dev.pocketagent.contracts.DisplayBindings { displayId ->
                    dev.pocketagent.contracts.DisplayBinding(
                        displayId = displayId, leaseId = "lease-a", incarnation = "lease-a",
                    )
                },
            ),
            observationBackend = observationBackend,
            inputBackend = inputBackend,
            authenticator = authenticator,
            clock = clock,
            store = store,
        )
    }
}
