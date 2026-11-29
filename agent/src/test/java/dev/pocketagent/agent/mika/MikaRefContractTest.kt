package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.ActionKind
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import dev.pocketagent.contracts.kind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import kotlin.math.roundToInt
import org.junit.Test

/**
 * F5C-A item 1–4: the Mika path's port speaks Mika's ref contract.
 *
 * The screen these tests drive is attempt 4's own `screen-tree.xml` (`loop/evidence/F7/emu-39030874/vd01/
 * 20261127-212957`): Settings scrolled to the row the real run could not tap. Its shape is the whole problem — the
 * row that says "About emulated device" is a `TextView` with `android:id/title`, **not clickable**, and the control
 * that opens the page is the `LinearLayout` around it, which is `clickable` and has no id of its own. Every Settings
 * row has that same `android:id/title`, so a ref-based lookup is ambiguous by construction; the alias layer exists
 * because of exactly this screen.
 *
 * Each assertion is about what reached the gate's input backend, not about what the port returned: "zero submits" is
 * counted there, which is the only place that proves nothing happened.
 */
class MikaRefContractTest {

    private val display = 7
    private val settings = "com.android.settings"

    // ---- the fixture -------------------------------------------------------------------------

    /**
     * Attempt 4's tree, as the host's collector would hand it over.
     *
     * `ElementCollect` is internal to `m0c-lib`, so its walk is not callable from this module; the rules below are the
     * two that matter here and they are the collector's own (`m0c-lib/.../ElementCollect.kt`): every node is visited,
     * a node with words, an action or a scroll is kept, and a clickable wrapper with no words of its own speaks for
     * its children. Nothing else on this screen needs a rule — and the assertions below check the result is the
     * screen attempt 4 dumped (duplicate `android:id/title`, the About row's label on a non-clickable TextView).
     */
    private class RawNode(
        val path: String,
        val pkg: String,
        val viewId: String?,
        val className: String?,
        val text: String?,
        val desc: String?,
        val bounds: Bounds?,
        val clickable: Boolean,
        val scrollable: Boolean,
        val editable: Boolean,
        val children: List<RawNode>,
    ) {
        val role: ElementRole
            get() = when (className) {
                "android.widget.EditText" -> ElementRole.EDIT_TEXT
                "android.widget.Button", "android.widget.ImageButton" -> ElementRole.BUTTON
                "android.widget.ImageView" -> ElementRole.IMAGE
                "android.widget.TextView" -> ElementRole.TEXT
                "androidx.recyclerview.widget.RecyclerView" -> ElementRole.LIST_ITEM
                else -> ElementRole.OTHER
            }

        fun words(): String? = text?.takeIf { it.isNotBlank() } ?: desc?.takeIf { it.isNotBlank() }

        /** The collector's aggregation: a clickable wrapper's words are its descendants'. */
        fun speakForChildren(): String? =
            children.flatMap { listOfNotNull(it.words()) + listOfNotNull(it.speakForChildren()) }.distinct()
                .joinToString(" ").takeIf { it.isNotEmpty() }
    }

    private fun parse(raw: String): RawNode {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(raw.byteInputStream()).documentElement
        fun node(x: org.w3c.dom.Node, index: Int): RawNode {
            val a = (x as org.w3c.dom.Element).attributes
            fun attr(n: String) = a.getNamedItem(n)?.nodeValue?.takeIf { it.isNotEmpty() }
            val nums = attr("bounds")?.let { b -> Regex("\\d+").findAll(b).map { it.value.toInt() }.toList() }.orEmpty()
            val kids = mutableListOf<RawNode>()
            for (i in 0 until x.childNodes.length) {
                val c = x.childNodes.item(i)
                if (c is org.w3c.dom.Element && c.tagName == "node") kids += node(c, kids.size)
            }
            return RawNode(
                path = "$index", pkg = attr("package") ?: "com.android.settings",
                viewId = attr("resource-id"), className = attr("class"),
                text = attr("text"), desc = attr("content-desc"),
                bounds = if (nums.size == 4) Bounds.orNull(nums[0], nums[1], nums[2], nums[3]) else null,
                clickable = attr("clickable") == "true",
                scrollable = attr("scrollable") == "true",
                editable = attr("class") == "android.widget.EditText",
                children = kids,
            )
        }
        val roots = mutableListOf<RawNode>()
        for (i in 0 until doc.childNodes.length) {
            val c = doc.childNodes.item(i)
            if (c is org.w3c.dom.Element && c.tagName == "node") roots += node(c, roots.size)
        }
        return roots.first()
    }

    private fun collect(root: RawNode, windowId: Int): List<Element> {
        val out = mutableListOf<Element>()
        fun visit(n: RawNode, path: String) {
            val b = n.bounds
            val keept = b != null && (n.words() != null || n.clickable || n.editable || n.scrollable)
            if (keept) {
                val label = n.words() ?: n.takeIf { it.clickable }?.speakForChildren()
                out += Element(
                    // The collector's identity: the platform view id when there is one, else the positional path.
                    ref = n.viewId ?: "path:$windowId:$path",
                    role = n.role,
                    label = label,
                    value = if (n.editable) "" else null,
                    pkg = n.pkg,
                    windowId = windowId,
                    bounds = b!!,
                    actionable = n.clickable || n.editable,
                    scrollable = n.scrollable,
                    displayId = display,
                )
            }
            n.children.forEachIndexed { i, c -> visit(c, if (path.isEmpty()) "$i" else "$path.$i") }
        }
        visit(root, "")
        return out
    }

    /**
     * The screen attempt 4 dumped, through the collector's rules.
     *
     * The host's own collected elements are what the port is handed in production, so the fixture comes through the
     * same shape: `android:id/title` on every row, the clickable wrapper kept because it is clickable, its label
     * borrowed from the children it speaks for.
     */
    private fun attempt4Elements(): List<Element> {
        val xml = javaClass.classLoader!!.getResourceAsStream("f5c/settings-about-row.xml")
            ?: error("f5c/settings-about-row.xml is missing from the test resources")
        return collect(parse(xml.readBytes().toString(Charsets.UTF_8)), windowId = 370)
    }

    private fun observation(generation: Long = 1): Observation = Observation(
        taskId = "t", epoch = 1L, capturedAt = 1_000, generation = generation, displayId = display,
        windows = listOf(Window(settings, WindowType.APPLICATION, windowId = 370, displayId = display)),
        elements = attempt4Elements(),
    )

    // ---- the gate, with the backend as the count of what happened -----------------------------

    private class World(var current: Observation) {
        var wall = 2_000L
        val clock = object : Clock {
            override fun now(): Long = wall
            override fun elapsedRealtime(): Long = wall
        }
        val store = InMemoryJournalStore()

        /** Every request the gate handed to the device layer. "Zero submits" is this list's size. */
        val prepared = mutableListOf<ActionRequest>()

        /** CAP-2: the screen the app shows after the device commits (the test's "the press worked"). */
        var afterCommit: (() -> Unit)? = null

        private val observationBackend = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation = current
        }
        private val inputBackend = object : InputBackend {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult {
                prepared += request
                return InputPreparationResult.Ready(object : InputPreparation {
                    override val description: String = "test"
                })
            }

            override fun commit(
                preparation: InputPreparation,
                policy: InputPolicy,
                guard: () -> Boolean,
            ): InputCommit = object : InputCommit {
                override fun awaitResult(): ActionResult {
                    afterCommit?.invoke()
                    current = current.copy(
                        generation = current.generation + 1,
                        contentVersion = current.contentVersion + 1,
                        capturedAt = wall,
                    )
                    return ActionResult(ActionStatus.COMPLETED, "test")
                }
            }
        }

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t", recipientRef = "ok", ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.android.settings", epoch = 1L,
                displayBindings = dev.pocketagent.contracts.DisplayBindings { id ->
                    dev.pocketagent.contracts.DisplayBinding(id, "lease-a", "lease-a")
                },
            ),
            observationBackend = observationBackend,
            inputBackend = inputBackend,
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval) =
                    dev.pocketagent.contracts.AuthResult.SUCCESS
            },
            clock = clock,
            store = store,
        )
    }

    private fun port(world: World, callId: () -> String? = { null }): GateScreenPort = GateScreenPort(
        engine = world.engine,
        displayId = display,
        packageName = settings,
        runId = "run-1",
        clock = { world.wall },
        observe = { world.current },
        latestStamp = { null },
        toolCallId = callId,
    )

    /** The row the model named: the one whose text is "About emulated device". */
    private fun Element.isAboutRow() = label == "About emulated device"

    /**
     * The element the acceptance calls "About emulated device".
     *
     * On this screen the words live in a non-clickable `TextView` whose parent is the row control. The acceptance's
     * "hits that element" therefore means the host element the tap is submitted against, and both the alias path and
     * the point path must land on the same one: the clickable row around those words.
     */
    private fun List<Element>.aboutRowControl(): Element {
        val words = first { it.label == "About emulated device" }
        val row = filter { it.actionable && it.bounds.contains(words.bounds) }
            .minByOrNull { (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top) }
        return row ?: error("the fixture no longer has a clickable row around «About emulated device»")
    }

    /** The loop's own conversion (`uistate/ScreenSession.kt`: `toPx`), repeated so the test drives real numbers. */
    private fun toPx(n: Int, size: Int) = (n * (size - 1) / 999.0).roundToInt()

    /** The port's own normalisation (`uistate/ScreenPort.kt`: `normalize`). */
    private fun normalize(p: Int, size: Int) = if (size <= 1) 0 else ((p * 999.0 / (size - 1)).roundToInt()).coerceIn(0, 999)

    private fun Bounds.contains(inner: Bounds): Boolean =
        inner.left >= left && inner.right <= right && inner.top >= top && inner.bottom <= bottom

    // ---- item 1: the alias the model saw is the row it meant ----------------------------------

    @Test
    fun theModelSeesAliasesNeverTheHostsDuplicateRefs() = runBlocking {
        val w = World(observation())
        val snap = port(w).snapshot()
        assertTrue("every row the table prints must carry an alias", snap.elements.isNotEmpty())
        assertTrue(
            "no host ref may reach the model: ${snap.elements.map { it.ref }.filterNot { it.startsWith("@e") }}",
            snap.elements.all { it.ref.matches(Regex("^@e[1-9]\\d*$")) },
        )
        assertEquals("aliases are minted once each", snap.elements.map { it.ref }.distinct().size, snap.elements.size)
        // The ambiguity is real and stays real in the host's own data: both refs exist many times over.
        val titles = w.current.elements.count { it.ref == "android:id/title" }
        assertTrue("the fixture must keep Settings' duplicate id (found $titles)", titles >= 5)
    }

    @Test
    fun tappingTheAliasOfAboutEmulatedDeviceSubmitsThatRow() = runBlocking {
        val w = World(observation())
        val p = port(w)
        val snap = p.snapshot()
        val row = w.current.elements.aboutRowControl()
        val words = w.current.elements.first { it.isAboutRow() }
        // The alias the model would tap is the one whose *words* are the row's words (the table prints words, and the
        // control speaks for its children). Find it through the words, then tap the control's own alias.
        val wordsAlias = snap.elements.first { it.name == "About emulated device" }.ref

        val result = p.tapRef(wordsAlias, snap.snapshotId)

        assertTrue("the tap must be accepted, was $result", result is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        val sent = w.prepared.single()
        assertEquals("the tap names the clickable row, not the label", row.ref, sent.target.ref)
        assertEquals("and in the row's own window", row.windowId, sent.target.windowId)
        assertEquals(settings, sent.target.pkg)
        assertEquals("the row around the words is the target", row.bounds, w.current.elements.first { it.ref == sent.target.ref && it.label == row.label }.bounds)
        // The words themselves were never the target: their TextView has no click action to send.
        assertNotEquals("a tap on the words must not be submitted as a click on the words", words.ref, sent.target.ref)
    }

    @Test
    fun aStaleSnapshotIdCommitsNothing() = runBlocking {
        val w = World(observation(generation = 1))
        val p = port(w)
        val first = p.snapshot()
        // The screen moves on: a second read is issued, and the first one's aliases are no longer the model's.
        w.current = observation(generation = 2)
        val second = p.snapshot()
        assertNotEquals(first.snapshotId, second.snapshotId)

        val stale = p.tapRef("@e1", first.snapshotId)

        assertTrue("a ref from a read that is no longer current is refused", stale is com.wangzan101.mika.core.uistate.ActionResult.Failed)
        assertEquals("snapshot_stale", (stale as com.wangzan101.mika.core.uistate.ActionResult.Failed).reason)
        assertEquals("and nothing reached the device", 0, w.prepared.size)
    }

    @Test
    fun anUnknownSnapshotIdOrAliasCommitsNothing() = runBlocking {
        val w = World(observation())
        val p = port(w)
        val snap = p.snapshot()

        val unknownSnapshot = p.tapRef("@e1", "s999")
        val unknownAlias = p.tapRef("@e999", snap.snapshotId)

        assertEquals("snapshot_unknown", (unknownSnapshot as com.wangzan101.mika.core.uistate.ActionResult.Failed).reason)
        assertEquals("ref_not_in_observation", (unknownAlias as com.wangzan101.mika.core.uistate.ActionResult.Failed).reason)
        assertEquals("two refusals, zero submits", 0, w.prepared.size)
        assertTrue("both are recorded as refusals with their codes",
            p.actions.map { it.code }.containsAll(listOf("snapshot_unknown", "ref_not_in_observation")))
        assertTrue("and neither is reported as dispatched", p.actions.all { it.status == ActionStatus.NOT_DISPATCHED })
    }

    @Test
    fun anAliasFromAnotherReadNamesTheOtherReadsRowNotThisOne() = runBlocking {
        // Two different screens, both with many @eN. `@e3` on the first is a different row from `@e3` on the second,
        // which is why the table is keyed by snapshot: naming the first read's @e3 while looking at the second must
        // resolve against the first read's row or be refused — never silently against the second read's @e3.
        val first = observation(generation = 1)
        val second = first.copy(
            generation = 2,
            elements = first.elements.filterNot { it.isAboutRow() },
        )
        val w = World(first)
        val p = port(w)
        val a = p.snapshot()
        val aboutAlias = p.actions.size.let { _ ->
            // Find the alias the model was given for the label, then confirm the second read numbers differently.
            val wordsAlias = runBlocking { p.peek() }.elements.first { it.name == "About emulated device" }.ref
            wordsAlias
        }
        w.current = second
        val b = p.snapshot()
        assertNotEquals("the second read is a new snapshot", a.snapshotId, b.snapshotId)

        val result = p.tapRef(aboutAlias, a.snapshotId)

        assertTrue("a ref bound to the previous read is refused", result is com.wangzan101.mika.core.uistate.ActionResult.Failed)
        assertEquals("snapshot_stale", (result as com.wangzan101.mika.core.uistate.ActionResult.Failed).reason)
        assertEquals("zero submits for a wrong-epoch ref", 0, w.prepared.size)
    }

    // ---- item 2: point taps ----------------------------------------------------------------

    @Test
    fun theObservationAdvertisesTheFrameItsCoordinatesAreIn() = runBlocking {
        val w = World(observation())
        val snap = port(w).snapshot()
        // The frame is the largest element the table kept, which on this dump is the scroll container's bottom edge —
        // 2337, the very number attempt 4's model divided by ("the model divided by 2337 on a 2400-high screen").
        // The screen's own FrameLayout is [0,0][1080,2400] but has nothing to say and nothing to do, so the collector
        // drops it; advertising 2400 would then be a frame no element of the table lives in.
        assertEquals(1080, snap.width)
        assertEquals(2337, snap.height)
    }

    @Test
    fun aPointTapAtTheRowsCentreHitsTheSameElementAsItsAlias() = runBlocking {
        val w = World(observation())
        val p = port(w)
        val snap = p.snapshot()
        val row = w.current.elements.aboutRowControl()

        // What the loop does with the model's 0–999 coordinates (`Tap` → `toPx(x, s.width)`), on the row's centre.
        val cx = toPx(normalize((row.bounds.left + row.bounds.right) / 2, snap.width), snap.width)
        val cy = toPx(normalize((row.bounds.top + row.bounds.bottom) / 2, snap.height), snap.height)

        val byPoint = p.tapXY(cx, cy)

        assertTrue("a point inside the row must be accepted, was $byPoint", byPoint is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        val sent = w.prepared.single()
        assertEquals("the point lands on the same row its alias names", row.ref, sent.target.ref)
        assertEquals(ActionKind.TAP, sent.params.kind)
    }

    @Test
    fun aPointThatSitsOnNothingActionableIsTheOnlyPointRefusal() = runBlocking {
        val w = World(observation())
        val p = port(w)
        val snap = p.snapshot()
        // Below the frame the observation advertised: nothing in this read contains it, and clamping it onto the last
        // row would be a tap on a control the model did not name.
        val outside = p.tapXY(500, snap.height + 40)

        assertEquals("point_not_addressable", (outside as com.wangzan101.mika.core.uistate.ActionResult.Failed).reason)
        assertEquals("the one point refusal never reaches the device", 0, w.prepared.size)
        assertTrue("and it is recorded with its code", p.actions.last().code == "point_not_addressable")
    }

    @Test
    fun aPointOnTheWordsOfTheRowIsTheRowToo() = runBlocking {
        // The row's words are inside the clickable row, so a tap on the words is a tap on the row: the smallest
        // containing control is the row, and the words' own non-clickable TextView is never submitted.
        val w = World(observation())
        val p = port(w)
        val snap = p.snapshot()
        val words = w.current.elements.first { it.isAboutRow() }
        val row = w.current.elements.aboutRowControl()
        val cx = toPx(normalize((words.bounds.left + words.bounds.right) / 2, snap.width), snap.width)
        val cy = toPx(normalize((words.bounds.top + words.bounds.bottom) / 2, snap.height), snap.height)

        assertTrue(p.tapXY(cx, cy) is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals(row.ref, w.prepared.single().target.ref)
    }

    @Test
    fun theSmallestControlWinsNotTheLargestContainer() = runBlocking {
        // A page container that is clickable over everything, with a row inside it. A point in the row is a tap on
        // the row; picking the largest element under the point would submit the container — a tap on the page.
        val screen = observation().copy(
            elements = listOf(
                Element(
                    ref = "android:id/content", role = ElementRole.OTHER, label = "Settings", pkg = settings,
                    windowId = 370, bounds = Bounds(0, 0, 1080, 2337), actionable = true, displayId = display,
                ),
                Element(
                    ref = "path:370:0.1", role = ElementRole.TEXT, label = "About emulated device", pkg = settings,
                    windowId = 370, bounds = Bounds(0, 1875, 1080, 2106), actionable = true, displayId = display,
                ),
                Element(
                    ref = "android:id/title", role = ElementRole.TEXT, label = "About emulated device", pkg = settings,
                    windowId = 370, bounds = Bounds(189, 1929, 729, 2000), actionable = false, displayId = display,
                ),
            ),
        )
        val w = World(screen)
        val p = port(w)
        val snap = p.snapshot()
        val cx = toPx(normalize(540, snap.width), snap.width)
        val cy = toPx(normalize(1990, snap.height), snap.height)

        p.tapXY(cx, cy)

        assertEquals("the row inside the container, not the container", "path:370:0.1", w.prepared.single().target.ref)
        assertEquals("the words are not actionable and are never the target", false, w.prepared.single().target.ref == "android:id/title")
    }

    // ---- item 3: back goes through the gate's global-action path ------------------------------

    @Test
    fun backReachesTheGateAsOneBackAction() = runBlocking {
        val w = World(observation())
        val p = port(w)
        p.snapshot()

        val result = p.back()

        assertTrue("back must not be refused any more, was $result", result is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        val sent = w.prepared.single()
        assertEquals("one back action, not a tap on a guessed control", ActionKind.BACK, sent.params.kind)
        assertEquals("bound to the app in front, which is what the gate must record", settings, sent.target.pkg)
        assertEquals("and to this run's display", display, sent.target.displayId)
    }

    @Test
    fun backOnAScreenWithNoReadableWindowIsRefusedRatherThanGuessed() = runBlocking {
        val w = World(observation().copy(windows = emptyList(), elements = emptyList()))
        val p = port(w)
        p.snapshot()
        val result = p.back()
        assertEquals("no_foreground_window", (result as com.wangzan101.mika.core.uistate.ActionResult.Failed).reason)
        assertEquals(0, w.prepared.size)
    }

    // ---- CAP-2 addendum: clear without a ref, and the model sees the control's own facts ---------

    /** A conversation composer (focused) plus an unfocused field: clear(null) must use the focused one. */
    private fun focusedFieldScreen(): Observation = Observation(
        taskId = "t", epoch = 1L, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(settings, WindowType.APPLICATION, windowId = 370, displayId = display)),
        elements = listOf(
            Element(
                ref = "com.android.settings:id/compose_message_text",
                role = ElementRole.EDIT_TEXT, label = "Text message", value = "周五见",
                pkg = settings, windowId = 370, bounds = Bounds(0, 2200, 800, 2300),
                actionable = true, focused = true, displayId = display,
            ),
            Element(
                ref = "com.android.settings:id/other_field",
                role = ElementRole.EDIT_TEXT, label = "Other", value = "x",
                pkg = settings, windowId = 370, bounds = Bounds(0, 600, 800, 700),
                actionable = true, focused = false, displayId = display,
            ),
        ),
    )

    @Test
    fun clearingUsesTheFocusedFieldWhenNoRefIsGiven() = runBlocking {
        val w = World(focusedFieldScreen())
        val p = port(w)
        p.snapshot()
        val result = p.clearText(null, null)
        assertTrue("a clear without a ref must reach the focused field, was $result", result is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        val sent = w.prepared.last()
        assertEquals(ActionParams.SetText(""), sent.params)
        assertEquals("com.android.settings:id/compose_message_text", sent.target.ref)
    }

    @Test
    fun clearingWithoutAFocusedFieldIsRefused() = runBlocking {
        val w = World(observation())
        val p = port(w)
        p.snapshot()
        val result = p.clearText(null, null)
        assertEquals(
            "no_focused_field",
            (result as com.wangzan101.mika.core.uistate.ActionResult.Failed).reason,
        )
        assertEquals(0, w.prepared.size)
    }

    /** The controls the model must be able to reason about: a switch, a disabled button, a search field, an anonymous row. */
    private fun controlsScreen(): Observation = Observation(
        taskId = "t", epoch = 1L, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(settings, WindowType.APPLICATION, windowId = 370, displayId = display)),
        elements = listOf(
            Element(
                ref = "com.android.settings:id/wifi_switch", role = ElementRole.CHECKBOX, label = "Wi-Fi",
                value = null, pkg = settings, windowId = 370, bounds = Bounds(0, 200, 800, 300),
                actionable = true, checkable = true, checked = true, displayId = display,
            ),
            Element(
                ref = "com.android.settings:id/dark_theme_switch", role = ElementRole.CHECKBOX, label = "Dark theme",
                value = null, pkg = settings, windowId = 370, bounds = Bounds(0, 320, 800, 420),
                actionable = true, checkable = true, checked = false, displayId = display,
            ),
            Element(
                ref = "com.android.settings:id/disabled_row", role = ElementRole.BUTTON, label = "Disabled option",
                value = null, pkg = settings, windowId = 370, bounds = Bounds(0, 440, 800, 540),
                actionable = true, enabled = false, displayId = display,
            ),
            Element(
                ref = "com.android.settings:id/search_src_text", role = ElementRole.EDIT_TEXT,
                label = "Search settings", value = "", hint = "Search settings",
                pkg = settings, windowId = 370, bounds = Bounds(0, 560, 800, 660),
                actionable = true, focused = true, searchField = true, displayId = display,
            ),
            Element(
                ref = "path:370:0.1", role = ElementRole.TEXT, label = "Anonymous row",
                pkg = settings, windowId = 370, bounds = Bounds(0, 700, 800, 760), displayId = display,
            ),
        ),
    )

    @Test
    fun theModelSeesTheControlsOwnFacts() = runBlocking {
        val w = World(controlsScreen())
        val snap = port(w).snapshot()
        fun named(name: String) = snap.elements.first { it.name == name }

        val wifi = named("Wi-Fi")
        assertEquals("wifi_switch", wifi.resourceId)
        assertTrue("a checked switch must show its state, had ${wifi.states}", "checked" in wifi.states)

        val dark = named("Dark theme")
        assertFalse("an unchecked switch is not checked", "checked" in dark.states)

        val disabled = named("Disabled option")
        assertTrue("a disabled control must say so", "disabled" in disabled.states)

        val search = named("Search settings")
        assertEquals("search_src_text", search.resourceId)
        assertTrue("the search box must be editable", search.editable)
        assertTrue("the empty field shows its hint", search.hint)
        assertEquals("Search settings", search.placeholder)
        assertTrue("the search box must say it is one", search.searchField)

        // A positional ref is not a resource id.
        assertEquals(null, named("Anonymous row").resourceId)
    }

    // ---- CAP-2: a submitting key binds to the field, not the void ----------------------------

    /**
     * A recipient-entry screen: one editable field with words in it, captured before the write (so not focused).
     * The write lands, and the app then shows the conversation — the shape Messages produces after Enter.
     */
    private fun recipientEntryScreen(): Observation = Observation(
        taskId = "t", epoch = 1L, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(settings, WindowType.APPLICATION, windowId = 370, displayId = display)),
        elements = listOf(
            Element(
                ref = "com.android.settings:id/search_src_text",
                role = ElementRole.EDIT_TEXT, label = "To", value = "",
                pkg = settings, windowId = 370, bounds = Bounds(40, 200, 1040, 300),
                actionable = true, focused = false, displayId = display,
            ),
        ),
    )

    private fun conversationScreen(): Observation = Observation(
        taskId = "t", epoch = 1L, capturedAt = 2_000, generation = 2, displayId = display,
        windows = listOf(Window(settings, WindowType.APPLICATION, windowId = 370, displayId = display)),
        elements = listOf(
            Element(
                ref = "com.android.settings:id/title", role = ElementRole.TEXT, label = "5551234",
                pkg = settings, windowId = 370, bounds = Bounds(0, 80, 800, 160), displayId = display,
            ),
            Element(
                ref = "com.android.settings:id/compose", role = ElementRole.EDIT_TEXT, label = "Text message",
                value = "", pkg = settings, windowId = 370, bounds = Bounds(0, 2000, 800, 2100),
                actionable = true, focused = true, displayId = display,
            ),
        ),
    )

    @Test
    fun anEnterAfterTypingActsOnTheFieldTheTextWentInto() = runBlocking {
        val w = World(recipientEntryScreen())
        val p = port(w)
        val snap = p.snapshot()
        val field = snap.elements.single().ref
        p.typeText(field, snap.snapshotId, "5551234")
        // The device shows the typed words; the World's screen follows it (the gate reads this before the key).
        w.current = w.current.copy(
            generation = 2,
            contentVersion = 2,
            elements = w.current.elements.map { if (it.ref == "com.android.settings:id/search_src_text") it.copy(value = "5551234") else it },
        )
        w.afterCommit = { w.current = conversationScreen() }

        val result = p.pressKey(66)

        assertTrue(
            "the confirmed recipient must not be a failure, was $result; journal=" +
                w.store.readAll().map { "${it.stage}:${it.detail}" },
            result is com.wangzan101.mika.core.uistate.ActionResult.Ok,
        )
        assertEquals("exactly one editor action, not a bare key", 1, w.prepared.count { it.params is ActionParams.EditorAction })
        val sent = w.prepared.last()
        assertEquals(ActionKind.EDITOR_ACTION, sent.params.kind)
        assertEquals("enter", (sent.params as ActionParams.EditorAction).action)
        assertEquals("bound to the field the text went into", "com.android.settings:id/search_src_text", sent.target.ref)
        assertEquals(settings, sent.target.pkg)
    }

    @Test
    fun aSubmitKeyWithNoFieldIsRefusedAndNothingIsSent() = runBlocking {
        val w = World(observation())
        val p = port(w)
        p.snapshot()
        val result = p.pressKey(66)
        assertEquals(
            "key_submit_needs_field",
            (result as com.wangzan101.mika.core.uistate.ActionResult.Failed).reason,
        )
        assertEquals(0, w.prepared.size)
    }

    @Test
    fun aKeyThatDoesNotSubmitIsStillAKey() = runBlocking {
        val w = World(observation())
        val p = port(w)
        p.snapshot()
        p.pressKey(4) // KEYCODE_BACK, which submits nothing
        assertEquals(ActionKind.KEY, w.prepared.single().params.kind)
    }

    // ---- item 4: the model's call id --------------------------------------------------------

    @Test
    fun stagedPortsCannotMergeJournalActionsWhenClockAndProviderCallIdsRepeat() = runBlocking {
        val w = World(observation())
        repeat(2) {
            val p = port(w) { "call_1" }
            val snap = p.snapshot()
            val alias = snap.elements.first { it.name == "About emulated device" }.ref
            p.tapRef(alias, snap.snapshotId)
        }
        assertEquals(2, w.prepared.size)
        assertEquals("provider call IDs are retained", listOf("call_1", "call_1"), w.prepared.map { it.toolCallId })
        assertEquals("different stages are different physical journal entries", 2, w.prepared.map { it.actionId }.distinct().size)
    }

    @Test
    fun twoTapsOnOneElementAreTwoDifferentCalls() = runBlocking {
        val w = World(observation())
        var call = "call_1"
        val p = port(w) { call }
        val snap = p.snapshot()
        val wordsAlias = snap.elements.first { it.name == "About emulated device" }.ref

        p.tapRef(wordsAlias, snap.snapshotId)
        call = "call_2"
        p.tapRef(wordsAlias, snap.snapshotId)

        assertEquals("both taps must reach the device", 2, w.prepared.size)
        val ids = w.prepared.map { it.toolCallId }
        assertEquals("each carries the model's own call id: $ids", listOf("call_1", "call_2"), ids)
        assertNotEquals("and the action ids differ too", w.prepared[0].actionId, w.prepared[1].actionId)
        assertEquals("the gate's record agrees", listOf("call_1", "call_2"), p.actions.map { it.toolCallId })
        // The target ref is the same row both times; the call id is what tells them apart.
        assertEquals(w.prepared[0].target.ref, w.prepared[1].target.ref)
    }

    @Test
    fun withoutACallIdThePortStillNeverRepeatsOne() = runBlocking {
        val w = World(observation())
        val p = port(w)
        val snap = p.snapshot()
        val wordsAlias = snap.elements.first { it.name == "About emulated device" }.ref
        assertTrue(p.tapRef(wordsAlias, snap.snapshotId) is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertTrue(p.tapRef(wordsAlias, snap.snapshotId) is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals("two actions reached the device", 2, w.prepared.size)
        assertEquals("two actions, two keys", 2, w.prepared.map { it.toolCallId }.distinct().size)
    }

    // ---- the fixture itself -------------------------------------------------------------

    @Test
    fun theFixtureIsAttempt4sScreenAndKeepsItsDuplicateTitleIds() {
        val elements = attempt4Elements()
        assertNotNull(elements.firstOrNull { it.isAboutRow() })
        val titles = elements.filter { it.ref == "android:id/title" }
        assertTrue("Settings rows share android:id/title (found ${titles.size})", titles.size >= 5)
        assertEquals("the rows' own labels differ", titles.mapNotNull { it.label }.distinct().size, titles.size)
        // The scroll container is the outermost element the collector keeps: the root FrameLayout is [0,0][1080,2400]
        // with no words, no action and no scroll, and the collector drops it as a structural wrapper.
        assertEquals(
            "the outermost kept element is the settings scroll container",
            Bounds(0, 349, 1080, 2337),
            elements.maxByOrNull { (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top) }!!.bounds,
        )
        assertEquals(
            "the About row's words sit where the dump put them",
            Bounds(189, 1929, 729, 2000),
            elements.first { it.isAboutRow() }.bounds,
        )
    }
}
