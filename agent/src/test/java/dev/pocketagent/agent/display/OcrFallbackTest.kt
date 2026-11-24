package dev.pocketagent.agent.display

import dev.pocketagent.agent.display.ocr.TreeQuality
import dev.pocketagent.agent.display.ocr.VisibleText
import dev.pocketagent.agent.display.ocr.VisibleTextLine
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.m0c.display.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A page whose accessibility tree is withheld must still be readable.
 *
 * The case: Android 14's `accessibilityDataSensitive` pages hand out no root to a service that is not declared an
 * accessibility tool, and declaring that flag would make the app a screen reader for every app on the phone. The
 * owner's answer (2026-11-19) was Mika's: read the picture. These tests fix what "read the picture" means — which
 * words count, where their points land, and which pictures must not be sent anywhere.
 */
class OcrFallbackTest {

    private val pkg = "com.android.settings"
    private val display = 29
    private val width = 1080
    private val height = 2400

    private fun observation(
        vararg elements: Element,
        windows: List<Window> = listOf(Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 770, displayId = display)),
        blocked: Boolean = false,
        generation: Long = 7,
    ) = Observation(
        taskId = "t", epoch = 1, capturedAt = 700, displayId = display, incarnation = "lease",
        generation = generation, contentVersion = generation, windows = windows, elements = elements.toList(),
        blockedApp = blocked,
    )

    private fun button(label: String, i: Int) = Element(
        ref = "r$i", role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = 770,
        bounds = Bounds(0, i * 100, 600, i * 100 + 80), actionable = true, displayId = display,
    )

    // ---- legibility: Mika's rules, on our coordinates ------------------------------------------------------

    @Test
    fun `recognised words are ordered top to bottom and their point is the centre of the line`() {
        val lines = listOf(
            OcrLine("WLAN", listOf(0, 200, 400, 260), 0.9f),
            OcrLine("Internet", listOf(0, 100, 400, 160), 0.95f),
        )
        val result = OcrView.build(observation().stampForPlan(), null, screen(), lines)
        val readable = result as OcrView.OcrResult.Readable
        assertEquals(listOf("Internet", "WLAN"), readable.lines.map { it.text })
        // Centre of [0,100,400,160] in pixels is (200,130): the point a tap lands on.
        assertEquals(200, readable.lines[0].x)
        assertEquals(130, readable.lines[0].y)
        assertTrue(readable.view.textLines.isNotEmpty())
        // A view from text names no element, so nothing can be ref-tapped through it.
        assertTrue(readable.view.nodes.isEmpty())
    }

    @Test
    fun `a one-letter fragment in the corner is not a legible line`() {
        // Mika's area/glyph rules exist because models happily "see" a stray character and build a plan on it.
        val lines = listOf(
            OcrLine("设置", listOf(0, 100, 400, 160), 0.9f),
            OcrLine("·", listOf(2, 2, 10, 12), 0.3f),
        )
        val legible = VisibleText.legible(lines.map { VisibleTextLine(it.text, it.bounds, it.confidence) })
        assertEquals(listOf("设置"), legible.map { it.text })
    }

    @Test
    fun `an empty picture is reported as empty rather than as a silent plan`() {
        val result = OcrView.build(observation().stampForPlan(), null, screen(), emptyList())
        assertTrue(result is OcrView.OcrResult.Empty)
    }

    // ---- what may be sent anywhere: the owner's exceptions ------------------------------------------------

    @Test
    fun `a screen with no tree and no sensitive content may be shared`() {
        val fallback = fallback(png = byteArrayOf(1, 2, 3))
        val sample = runBlockingSample(fallback, observation(button("WLAN", 0)))
        assertNotNull(sample)
        assertTrue(sample!!.shareable)
        assertNull(sample.reason)
    }

    @Test
    fun `a blocked app's frame is never shareable`() {
        val fallback = fallback(png = byteArrayOf(1, 2, 3))
        val sample = runBlockingSample(fallback, observation(button("余额", 0), blocked = true))
        assertFalse(sample!!.shareable)
        assertEquals("blocked_app", sample.reason!!.wire)
    }

    @Test
    fun `a screen holding a password field is never shareable`() {
        val secret = Element(
            ref = "pwd", role = ElementRole.EDIT_TEXT, label = "密码", pkg = pkg, windowId = 770,
            bounds = Bounds(0, 0, 600, 80), sensitiveField = true, displayId = display,
        )
        val fallback = fallback(png = byteArrayOf(1, 2, 3))
        val sample = runBlockingSample(fallback, observation(secret))
        assertEquals("sensitive_field", sample!!.reason!!.wire)
    }

    @Test
    fun `a black capture is refused as a secure screen and is not read either`() {
        // FLAG_SECURE gives a capturer one flat colour. The frame must not be shared, and OCR has nothing to read.
        val fallback = fallback(png = byteArrayOf(9, 9), blank = true)
        val sample = runBlockingSample(fallback, observation(button("余额", 0)))
        assertFalse(sample!!.shareable)
        assertEquals("secure_capture", sample.reason!!.wire)
        // Reading it is refused too, and the loop turns that into "you take this one" rather than a retry.
        assertNull(runBlockingViewOf(fallback))
        assertEquals("protected", fallback.lastOutcome)
        assertTrue(fallback.protected)
    }

    @Test
    fun `a black frame with no window is a blank display, not a protected page`() {
        // PhoneGo 5283a24 (MIT): the moment after a task is moved between displays captures black, and the display
        // has no window at all. There is nothing for the owner to solve — reporting "protected screen" sends them
        // to look at a page that is not there, and the loop should wait and capture again instead.
        val fallback = fallback(png = byteArrayOf(9, 9), blank = true)
        val empty = observation(windows = emptyList(), generation = 7)
        assertNull(kotlinx.coroutines.runBlocking { fallback.viewFor(empty, display, pkg) })
        assertEquals("blank", fallback.lastOutcome)
        assertFalse("not the owner's to solve", fallback.protected)
        assertTrue("the loop can ask about this read", fallback.blankFor(empty))
        assertFalse("an older verdict does not describe a newer screen", fallback.blankFor(empty.copy(generation = 8)))
    }

    @Test
    fun `a display that stays black with no window gives the protected verdict back inside the cap`() {
        // FLAG_SECURE's capture is black too. A page that stays black with no window must not be waited on forever,
        // and must not lose the "protected screen" verdict: three blank reads (or three seconds), then the owner is
        // told to take the screen — the pre-port verdict for a flat capture.
        val fallback = fallback(blank = true)
        val hidden = Observation(
            taskId = "t", epoch = 1, capturedAt = 700, displayId = display, incarnation = "lease",
            generation = 7, contentVersion = 7, windows = emptyList(), elements = emptyList(),
        )
        var now = 0L
        var reads = 0
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 8, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = now },
            route = null,
            observe = { reads++; hidden },
            stamp = { hidden.stampForPlan() },
            settle = { now += 750; hidden },
            planner = object : DisplayPlanner, TextScreenPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) = DisplayTool.Wait
                override suspend fun nextFromText(
                    userText: String,
                    lines: List<OcrLineView>,
                    quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
                    done: List<String>,
                ) = DisplayTool.Wait
            },
            submitter = RecordingGate(),
            displayId = display,
            packageName = pkg,
            ocrFallback = { fallback.viewFor(hidden, display, pkg) },
            blankFrame = { fallback.blankFor(it) },
            fallbackRefusal = {
                if (fallback.protected) dev.pocketagent.agent.display.LoopHandback.PROTECTED_SCREEN else null
            },
            emit = { },
        )
        val result = kotlinx.coroutines.runBlocking { loop.run("看看余额") }
        assertEquals(
            dev.pocketagent.agent.display.LoopHandback.PROTECTED_SCREEN,
            (result as dev.pocketagent.agent.display.LoopResult.HandedBack).reason,
        )
        assertEquals("one detection and two re-captures, then the verdict", 3, reads)
        assertTrue("the wait stayed inside the three-second bound: now=$now", now < 3_000)
        assertFalse("the verdict is given back, not made sticky on the fallback", fallback.protected)
    }

    // ---- the loop's seam ----------------------------------------------------------------------------------

    @Test
    fun `the loop asks for the picture when the tree is absent and acts on a coordinate tap`() {
        // NO_SCREEN from the backend, a planner that can read text, and a gate that records what was dispatched.
        val gate = RecordingGate()
        // The screen moves on after the tap, as a real one does: the second turn sees generation 8 and the planner
        // answers the owner's question instead of tapping the same words again.
        val generation = longArrayOf(7L)
        // The view has to carry the stamp of the observation it was built from. A view stamped with an older
        // generation is refused as stale and the loop refreshes forever — which is exactly what it is supposed to
        // do with a stale view, so the fake has to be as honest as the real capture.
        fun viewNow() = DisplayPlanningView.fromText(
            stamp = observation(generation = generation[0]).stampForPlan(),
            packageName = pkg,
            windowId = 770,
            windowType = WindowType.APPLICATION,
            displayId = display,
            lines = listOf(OcrLineView("Internet", 200, 130)),
        )
        var fallbackCalls = 0
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 60_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 0L },
            route = null,
            observe = { observation(generation = generation[0]) },
            stamp = { observation(generation = generation[0]).stampForPlan() },
            settle = { generation[0] = 8L; observation(generation = 8L) },
            planner = object : DisplayPlanner, TextScreenPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) = DisplayTool.Wait
                override suspend fun nextFromText(
                    userText: String,
                    lines: List<OcrLineView>,
                    quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
                    done: List<String>,
                ) = if (done.isEmpty()) DisplayTool.TapText(0, 0, 0) else DisplayTool.Done("连着 Internet")
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            ocrFallback = { fallbackCalls++; viewNow() },
            emit = { },
        )
        kotlinx.coroutines.runBlocking { loop.run("看看 wifi") }
        assertEquals(1, gate.submissions.size)
        // The picture is read again on each new screen — it is the *only* view of a page with no tree — but only
        // while the loop is still reading: once it has answered, no further capture is made.
        assertTrue(fallbackCalls >= 1)
        // The point came from the recognised line, not from anything the model typed.
        val params = gate.submissions.single().params
        assertTrue(params is dev.pocketagent.contracts.ActionParams.TapAt)
        assertEquals(200, (params as dev.pocketagent.contracts.ActionParams.TapAt).x)
        assertEquals(130, params.y)
    }

    @Test
    fun `a screen that cannot be captured ends as the owner's, not as a retry`() {
        // The blind allowance running out on a screen nothing can read is not "try again": the frame is a flat
        // colour (FLAG_SECURE) and the tree gave nothing, so the run is handed back with a reason saying so.
        // A flat capture that is not black: the black-and-no-window case is a blank display after a move now, and
        // that one is tested below (`a black frame with no window is a blank display`). FLAG_SECURE is the flat
        // colour, and the owner is the one who can do anything about it.
        val fallback = fallback(blank = true, grey = true)
        // No window at all: the page hands out nothing, which is NO_SCREEN and spends the blind allowance. A page
        // that merely has nothing *actionable* is the loading case, tested elsewhere, and waits instead.
        val hidden = {
            Observation(
                taskId = "t", epoch = 1, capturedAt = 700, displayId = display, incarnation = "lease",
                generation = 7, contentVersion = 7, windows = emptyList(), elements = emptyList(),
            )
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 8, maxDurationMs = 600_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 0L },
            route = null,
            observe = { hidden() },
            stamp = { hidden().stampForPlan() },
            settle = { hidden() },
            planner = object : DisplayPlanner, TextScreenPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) = DisplayTool.Wait
                override suspend fun nextFromText(
                    userText: String,
                    lines: List<OcrLineView>,
                    quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
                    done: List<String>,
                ) = DisplayTool.Wait
            },
            submitter = RecordingGate(),
            displayId = display,
            packageName = pkg,
            ocrFallback = { fallback.viewFor(hidden(), display, pkg) },
            fallbackRefusal = {
                if (fallback.protected) {
                    dev.pocketagent.agent.display.LoopHandback.PROTECTED_SCREEN
                } else {
                    null
                }
            },
            emit = { },
        )
        val result = kotlinx.coroutines.runBlocking { loop.run("看看余额") }
        assertTrue(result is dev.pocketagent.agent.display.LoopResult.HandedBack)
        assertEquals(
            dev.pocketagent.agent.display.LoopHandback.PROTECTED_SCREEN,
            (result as dev.pocketagent.agent.display.LoopResult.HandedBack).reason,
        )
    }

    @Test
    fun `a page with no tree is not called stranded just because its tree never changes`() {
        // The movement check compares the screen between turns. On a no-tree page the tree is empty forever, so
        // comparing *it* would declare the run STRANDED on a page that is simply waiting for the model. What the
        // picture says is what the screen is on such a page.
        val lines = listOf(OcrLineView("Internet", 200, 130))
        val textView = DisplayPlanningView.fromText(
            stamp = observation().stampForPlan(), packageName = pkg, windowId = 770,
            windowType = WindowType.APPLICATION, displayId = display, lines = lines,
        )
        val gate = RecordingGate()
        var asked = 0
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 6, maxDurationMs = 600_000L, maxIdenticalObservations = 3),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 0L },
            route = null,
            observe = { observation() },
            stamp = { observation().stampForPlan() },
            settle = { observation() },
            planner = object : DisplayPlanner, TextScreenPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) = DisplayTool.Wait
                override suspend fun nextFromText(
                    userText: String,
                    lines: List<OcrLineView>,
                    quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
                    done: List<String>,
                ): DisplayTool {
                    asked++
                    // The picture keeps showing the same words: the screen has not moved, and the run has not
                    // stalled either — it is waiting, which the budget's turns are for.
                    return DisplayTool.Wait
                }
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            ocrFallback = { textView },
            emit = { },
        )
        val result = kotlinx.coroutines.runBlocking { loop.run("看看 wifi") }
        // However it ended, it must not be "the screen never changed" — that verdict is about the tree, and this
        // page has none.
        assertFalse(
            result is dev.pocketagent.agent.display.LoopResult.HandedBack &&
                (result as dev.pocketagent.agent.display.LoopResult.HandedBack).reason ==
                dev.pocketagent.agent.display.LoopHandback.STRANDED,
        )
        assertTrue("the text planner was asked", asked > 0)
    }

    @Test
    fun `an invented line index is refused instead of tapping somewhere else`() {
        val textView = DisplayPlanningView.fromText(
            stamp = observation().stampForPlan(), packageName = pkg, windowId = 770,
            windowType = WindowType.APPLICATION, displayId = display,
            lines = listOf(OcrLineView("Internet", 200, 130)),
        )
        val gate = RecordingGate()
        val step = DisplayAgentStep(
            planner = object : DisplayPlanner, TextScreenPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) = DisplayTool.Wait
                override suspend fun nextFromText(
                    userText: String,
                    lines: List<OcrLineView>,
                    quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
                    done: List<String>,
                ) = DisplayTool.TapText(9, 0, 0)
            },
            submitter = gate,
        )
        val result = kotlinx.coroutines.runBlocking {
            step.run("x", textView, "a1", Long.MAX_VALUE, { textView.stamp })
        }
        assertTrue(result is DisplayStepResult.InvalidRef)
        assertTrue(gate.submissions.isEmpty())
    }

    @Test
    fun `a tree too small to judge is settled by how much text it is missing`() {
        // Mika's threshold, kept: one stray line is noise around a small page, three lines the tree does not have
        // is a tree that lost a piece. A phone page with two named rows reads as adequate; the same page with
        // four recognised rows it never mentions reads as partial, and the model is told so.
        val small = observation(button("WLAN", 0), button("蓝牙", 1))
        fun line(y: Int, text: String) = OcrLine(text, listOf(0, y, 400, y + 60), 0.9f)
        val few = OcrView.build(
            small.stampForPlan(),
            Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 770, displayId = display),
            realScreen(button("WLAN", 0), button("蓝牙", 1)),
            listOf(line(100, "Internet")),
        ) as OcrView.OcrResult.Readable
        assertEquals(TreeQuality.Adequate.wire, few.quality.quality!!.wire)

        val many = OcrView.build(
            small.stampForPlan(),
            Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 770, displayId = display),
            realScreen(button("WLAN", 0), button("蓝牙", 1)),
            listOf(line(100, "Internet"), line(300, "热点"), line(500, "飞行模式"), line(700, "VPN")),
        ) as OcrView.OcrResult.Readable
        assertEquals(TreeQuality.Partial.wire, many.quality.quality!!.wire)
        assertEquals("text_outside_tree", many.quality.reason)
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private fun screen() = ocrScreenOf(emptyList(), null, width, height)

    /** The same two rows as a real tree, so adequacy is judged with a window present. */
    private fun realScreen(vararg elements: Element) = ocrScreenOf(
        elements.toList(),
        Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 770, displayId = display),
        width,
        height,
    )

    private fun fallback(
        png: ByteArray = byteArrayOf(1, 2, 3),
        blank: Boolean = false,
        grey: Boolean = false,
    ) = TextScreenFallback(
        // E1: the capture is a frame, because a recognised point has to be moved by the window's origin.
        captureFrame = { dev.pocketagent.m0c.display.CapturedFrame(png, 0, 0, 0) },
        // The blank verdict is measured from the frame (PhoneGo's <1%), and a test says what the frame shows.
        frameFacts = {
            FrameFacts(singleColour = blank || grey, nonBlackPermille = if (grey) 300 else if (blank) 0 else 300)
        },
        ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
            override suspend fun read(png: ByteArray): List<OcrLine> =
                listOf(OcrLine("Internet", listOf(0, 100, 400, 160), 0.9f))
        },
        size = { width to height },
    )

    private fun runBlockingSample(fallback: TextScreenFallback, obs: Observation) =
        kotlinx.coroutines.runBlocking { fallback.sample(obs, display) }

    private fun runBlockingViewOf(fallback: TextScreenFallback) =
        kotlinx.coroutines.runBlocking { fallback.viewFor(observation(), display, pkg) }

    private class RecordingGate : DisplayActionSubmitter {
        val submissions = mutableListOf<dev.pocketagent.contracts.ActionRequest>()
        override fun submit(
            request: dev.pocketagent.contracts.ActionRequest,
            plannedAt: dev.pocketagent.contracts.ObservationStamp,
        ): dev.pocketagent.engine.FlowResult {
            submissions += request
            return dev.pocketagent.engine.FlowResult(
                dev.pocketagent.engine.TaskState.COMPLETED,
                dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "ok"),
            )
        }
    }

    @Test
    fun aFailedCaptureNamesWhy() {
        // vivo: two `outcome=no_capture` lines were the entire evidence for a run that spun to its time budget.
        // The fallback now relays the capture path's own reason, so the line answers "why" by itself.
        val logs = mutableListOf<String>()
        val fallback = TextScreenFallback(
            captureFrame = { null },
            captureRefusal = { "file_never_appeared path=/data/local/tmp/pa-frame-1.png polls=320" },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> = emptyList()
            },
            log = { logs += it },
        )
        kotlinx.coroutines.runBlocking {
            assertNull(fallback.sample(observation(), display))
        }
        assertEquals("no_capture:file_never_appeared path=/data/local/tmp/pa-frame-1.png polls=320", fallback.lastOutcome)
        assertTrue("the reason is in the log line: $logs", logs.single().contains("why=file_never_appeared"))
        assertTrue("and it is still a no_capture outcome", logs.single().contains("outcome=no_capture"))
    }

    @Test
    fun aFrameThatWasCapturedRecordsNoRefusal() {
        // A reason from a previous failed attempt must not describe a frame that arrived.
        var reason = "file_never_appeared"
        val fallback = TextScreenFallback(
            captureFrame = { dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(1, 2, 3), 0, 0, 0) },
            captureRefusal = { reason },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> = emptyList()
            },
        )
        kotlinx.coroutines.runBlocking {
            assertNotNull(fallback.sample(observation(), display))
        }
        assertFalse("a captured frame is not a refusal", fallback.lastOutcome.startsWith("no_capture"))
        reason = "none"
    }

    @Test
    fun aWindowPicturesLinesMoveBackToScreenCoordinates() {
        // E1: the picture is cropped to one window (a dialog in the middle of the screen), so a recognised point is a
        // pixel in the picture. Tapping it without the window's origin would land above-left of the text.
        val lines = listOf(OcrLine("确定", listOf(100, 60, 300, 100), 0.9f))
        val result = OcrView.build(
            stamp = observation().stampForPlan(),
            window = null,
            screen = screen(),
            recognized = lines,
            capturedBlack = false,
            originX = 240,
            originY = 900,
        )
        val readable = result as OcrView.OcrResult.Readable
        // Centre of [100,60,300,100] inside the picture is (200, 80); on the screen it is (440, 980).
        assertEquals(440, readable.lines[0].x)
        assertEquals(980, readable.lines[0].y)
    }

    @Test
    fun aFullScreenPictureNeedsNoShift() {
        val lines = listOf(OcrLine("Settings", listOf(0, 100, 400, 160), 0.9f))
        val result = OcrView.build(
            stamp = observation().stampForPlan(),
            window = null,
            screen = screen(),
            recognized = lines,
        ) as OcrView.OcrResult.Readable
        assertEquals("no origin means the pixels already are screen pixels", 200, result.lines[0].x)
        assertEquals(130, result.lines[0].y)
    }

    // ---- VD-1124 G2/G5/G6 ------------------------------------------------------------------------------------

    /** A fallback whose capture can be refused the way the service refuses it. */
    private fun refusingFallback(
        protectedRefusal: Boolean,
        png: ByteArray? = null,
    ): Pair<TextScreenFallback, MutableList<dev.pocketagent.contracts.FrameSample>> {
        val samples = mutableListOf<dev.pocketagent.contracts.FrameSample>()
        val fallback = TextScreenFallback(
            captureFrame = { if (png == null) null else dev.pocketagent.m0c.display.CapturedFrame(png, 0, 0, 0) },
            captureWasProtected = { protectedRefusal },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> = emptyList()
            },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 1000) },
            size = { width to height },
            onSample = { samples += it },
        )
        return fallback to samples
    }

    @Test
    fun aSecureWindowIsProtectedNotNoCapture() {
        // G5: `screenshot_secure` used to become no_capture, and the run told the owner "I could not look" about a
        // page it was never allowed to look at. It is a protected screen, which is the loop's existing handback.
        val (fallback, _) = refusingFallback(protectedRefusal = true)
        val result = runBlockingSample(fallback, observation())
        assertNull("no observation is invented for a protected page", result)
        assertEquals(TextScreenFallback.PROTECTED_OUTCOME, fallback.lastOutcome)
        assertTrue("and the loop's handback sees it", fallback.protectedFor(observation().generation))
    }

    @Test
    fun anOrdinaryCaptureFailureIsStillNoCapture() {
        val (fallback, _) = refusingFallback(protectedRefusal = false)
        runBlockingSample(fallback, observation())
        assertTrue(fallback.lastOutcome.startsWith("no_capture"))
        assertFalse(fallback.protectedFor(observation().generation))
    }

    @Test
    fun aProtectedReadDoesNotPoisonTheNextObservations() {
        // G6: `protected` must follow the observation, not latch for the run. A secure page one turn ago says nothing
        // about the page in front of the run now.
        val (fallback, _) = refusingFallback(protectedRefusal = true)
        val first = observation()
        runBlockingSample(fallback, first)
        assertTrue(fallback.protectedFor(first.generation))
        assertFalse("a different observation is not protected", fallback.protectedFor(first.generation + 1))
    }

    @Test
    fun aWindowPictureIsNotTheLiveStill() {
        // G2: a one-window picture is cropped. Feeding it to the live window would show a dialog stretched over the
        // display, and every point the owner taps would be off.
        val samples = mutableListOf<dev.pocketagent.contracts.FrameSample>()
        val windowFrame = TextScreenFallback(
            captureFrame = { dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(1, 2, 3), 60, 400, 7) },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> = emptyList()
            },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 1000) },
            size = { width to height },
            onSample = { samples += it },
        )
        runBlockingSample(windowFrame, observation())
        assertEquals("a cropped window never becomes the live still", 0, samples.size)

        val wholeDisplay = TextScreenFallback(
            captureFrame = { dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(1, 2, 3), 0, 0, 0) },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> = emptyList()
            },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 1000) },
            size = { width to height },
            onSample = { samples += it },
        )
        runBlockingSample(wholeDisplay, observation())
        assertEquals("a whole-display picture still does", 1, samples.size)
    }

    @Test
    fun thePackagesToPhotographAreTheCallersLiveSet() {
        // G3: the capture is told which packages may be photographed, and it is the set the loop holds *now*.
        var seen: Set<String> = emptySet()
        val fallback = TextScreenFallback(
            captureFrame = { packages -> seen = packages; dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(1), 0, 0, 0) },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> = emptyList()
            },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 1000) },
            size = { width to height },
        )
        kotlinx.coroutines.runBlocking {
            fallback.viewFor(observation(), display, setOf("com.android.settings", "com.google.android.settings.intelligence"))
        }
        assertEquals(setOf("com.android.settings", "com.google.android.settings.intelligence"), seen)
    }

    // ---- VD-1124 a12: H1 / H2 / H3 ---------------------------------------------------------------------------

    @Test
    fun aWindowFallbackCarriesItsOriginAndNeverFeedsTheLiveStill() {
        // H1: the still failed, so the capture fell back to a window screenshot at (60,800). That picture must come
        // back as a CapturedFrame with *its* origin — the old code returned bare bytes from the still path and the
        // caller stamped (0,0), which moved every recognised point by (-60,-800).
        val samples = mutableListOf<dev.pocketagent.contracts.FrameSample>()
        val fallback = TextScreenFallback(
            // The picture is of window 770 — the same window `observation()` names. J6 refuses a mismatch.
            captureFrame = {
                dev.pocketagent.m0c.display.CapturedFrame(
                    png = byteArrayOf(1, 2, 3),
                    originX = 60,
                    originY = 800,
                    windowId = 770,
                    windowWidth = 960,
                    windowHeight = 700,
                )
            },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> =
                    listOf(OcrLine("Allow", listOf(400, 300, 560, 360), 0.9f))
            },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 1000, width = 960, height = 700) },
            size = { width to height },
            onSample = { samples += it },
        )
        val pair: Pair<dev.pocketagent.contracts.FrameSample, dev.pocketagent.m0c.display.CapturedFrame?>? =
            kotlinx.coroutines.runBlocking { fallback.sampleFrame(observation(), display) }
        val frame = pair?.second
        assertEquals("the origin is the window's", 60, frame?.originX)
        assertEquals(800, frame?.originY)
        assertEquals("a cropped window picture is never the live still", 0, samples.size)
        // And the OCR point, moved back, is inside the dialog.
        val view: DisplayPlanningView? = kotlinx.coroutines.runBlocking {
            fallback.viewFor(observation(), display, setOf(pkg))
        }
        val point = view!!.textLines.single()
        assertEquals("picture x 480 + origin 60", 540, point.x)
        assertEquals("picture y 330 + origin 800", 1130, point.y)
    }

    @Test
    fun aScaledWindowPictureMapsByTheWindowsSizeNotTheDisplays() {
        // J1: the picture is the window (960x700) at (60,800) on a 1080x2400 display. x scales by 960/960 = 1 and
        // y by 700/700 = 1 — the window is not rescaled, so a point in the picture is simply moved by the origin:
        // (480,330) -> (540,1130). Scaling by the DISPLAY (the old formula) gave (600,1931), which is below the
        // dialog's bottom edge (800+700 = 1500): the tap would have landed outside the window entirely.
        val notScaled = dev.pocketagent.agent.vision.FrameGeometry(
            width = 960, height = 700,
            sourceWidth = 960, sourceHeight = 700,
            originX = 60, originY = 800,
        )
        assertEquals(540 to 1130, notScaled.toScreen(480, 330))
        assertTrue("and the result is inside the dialog", notScaled.isInsideSource(540, 1130))

        // A picture captured at half the window's size (a density mismatch): x scales by 960/480 = 2 and y by
        // 700/350 = 2, so (240,165) in the picture is (60+480, 800+330) = (540,1130) on screen.
        val halfSize = dev.pocketagent.agent.vision.FrameGeometry(
            width = 480, height = 350,
            sourceWidth = 960, sourceHeight = 700,
            originX = 60, originY = 800,
        )
        assertEquals(540 to 1130, halfSize.toScreen(240, 165))

        // A whole-display picture maps to itself.
        val whole = dev.pocketagent.agent.vision.FrameGeometry(1080, 2400)
        assertEquals(540 to 1200, whole.toScreen(540, 1200))

        // J1: the point must be inside the picture, and the result inside the window — not merely "on the display".
        assertNull("outside the picture", notScaled.toScreen(-1, 10))
        assertNull("outside the picture", notScaled.toScreen(960, 10))
        assertNull("no pixels", dev.pocketagent.agent.vision.FrameGeometry(0, 0).toScreen(1, 1))
    }

    @Test
    fun aPictureOfAnotherAppsWindowIsNotReadAsTheRunsPage() {
        // H3: the allowed set names no window on screen. The old code fell back to "the last application window
        // anyway", which hung a foreign app's text on the run's page.
        val fallback = TextScreenFallback(
            captureFrame = { dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(1, 2, 3), 0, 0, 0) },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> =
                    listOf(OcrLine("Something", listOf(0, 100, 400, 160), 0.9f))
            },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 1000) },
            size = { width to height },
        )
        // The window on screen belongs to `pkg`; the run's allowed set names a different app.
        val view: DisplayPlanningView? = kotlinx.coroutines.runBlocking {
            fallback.viewFor(observation(), display, setOf("com.example.not.on.screen"))
        }
        assertNull("no matching window means no view, not somebody else's", view)
        assertEquals("and the log says why", "no_window_for_packages", fallback.lastOutcome)
    }

    // ---- VD-1124 a13: J2 / J3 / J4 ---------------------------------------------------------------------------

    /** One fallback over one picture, used by both routes. */
    private fun oneFrame(
        originX: Int,
        originY: Int,
        windowWidth: Int,
        windowHeight: Int,
        pictureWidth: Int,
        pictureHeight: Int,
    ): TextScreenFallback = TextScreenFallback(
        captureFrame = {
            dev.pocketagent.m0c.display.CapturedFrame(
                png = byteArrayOf(1, 2, 3),
                originX = originX,
                originY = originY,
                windowId = 770,
                windowWidth = windowWidth,
                windowHeight = windowHeight,
            )
        },
        ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
            override suspend fun read(png: ByteArray): List<OcrLine> =
                listOf(OcrLine("Allow", listOf(400, 300, 560, 360), 0.9f))
        },
        frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 1000, width = pictureWidth, height = pictureHeight) },
        size = { width to height },
    )

    @Test
    fun ocrAndVisionAgreeOnTheSameWindowPicture() {
        // J2: both routes must give one answer for one picture. Here the window is 960x700 and the picture is the same
        // size, at (60,800): the OCR line's centre (480,330) and a located point (480,330) are both (540,1130).
        val fallback = oneFrame(60, 800, 960, 700, 960, 700)
        val view: DisplayPlanningView? = kotlinx.coroutines.runBlocking {
            fallback.viewFor(observation(), display, setOf(pkg))
        }
        val ocrPoint = view!!.textLines.single()
        val vision = dev.pocketagent.agent.vision.VisionConfirm.tapFor(
            dev.pocketagent.agent.vision.VisionFallback.Outcome.Found(
                point = dev.pocketagent.agent.vision.VisionFallback.Point(480, 330),
                box = dev.pocketagent.agent.vision.VisionLocator.Box(400, 300, 560, 360),
                confirmed = true,
                unverified = false,
                geometry = dev.pocketagent.agent.vision.FrameMapping.geometryOf(
                    pictureWidth = 960, pictureHeight = 700,
                    displayWidth = width, displayHeight = height,
                    originX = 60, originY = 800,
                    windowWidth = 960, windowHeight = 700,
                ),
            ),
            dev.pocketagent.agent.vision.FrameMapping.geometryOf(
                pictureWidth = 960, pictureHeight = 700,
                displayWidth = width, displayHeight = height,
                originX = 60, originY = 800,
                windowWidth = 960, windowHeight = 700,
            ),
        )
        assertEquals("one answer on both routes", dev.pocketagent.contracts.ActionParams.TapAt(ocrPoint.x, ocrPoint.y), vision)
        assertEquals("and it is the hand-computed point", dev.pocketagent.contracts.ActionParams.TapAt(540, 1130), vision)
    }

    @Test
    fun ocrAndVisionAgreeOnAHalfSizePicture() {
        // The same agreement when the picture is half the window's size: (240,165) maps to (540,1130) on both routes.
        // The OCR line is inside that smaller picture (its centre is (240,165)); a line outside it is dropped.
        val fallback = TextScreenFallback(
            captureFrame = {
                dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(1, 2, 3), 60, 800, 770, 960, 700)
            },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> =
                    listOf(OcrLine("Allow", listOf(200, 150, 280, 180), 0.9f))
            },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 1000, width = 480, height = 350) },
            size = { width to height },
        )
        val view: DisplayPlanningView? = kotlinx.coroutines.runBlocking {
            fallback.viewFor(observation(), display, setOf(pkg))
        }
        // The OCR line's centre in a 480x350 picture is (240,165); the fallback maps it with the same geometry.
        val ocrPoint = view!!.textLines.single()
        val geometry = dev.pocketagent.agent.vision.FrameMapping.geometryOf(
            pictureWidth = 480, pictureHeight = 350,
            displayWidth = width, displayHeight = height,
            originX = 60, originY = 800,
            windowWidth = 960, windowHeight = 700,
        )
        val vision = dev.pocketagent.agent.vision.VisionConfirm.tapFor(
            dev.pocketagent.agent.vision.VisionFallback.Outcome.Found(
                point = dev.pocketagent.agent.vision.VisionFallback.Point(240, 165),
                box = dev.pocketagent.agent.vision.VisionLocator.Box(200, 150, 280, 180),
                confirmed = true,
                unverified = false,
                geometry = geometry,
            ),
            geometry,
        )
        assertEquals("one answer on both routes", dev.pocketagent.contracts.ActionParams.TapAt(ocrPoint.x, ocrPoint.y), vision)
        assertEquals("and it is the hand-computed point", dev.pocketagent.contracts.ActionParams.TapAt(540, 1130), vision)
    }

    @Test
    fun aSecureWindowInTheVisionPathIsProtectedNotNoCapture() {
        // J3: bound() answered NO_CAPTURE for a FLAG_SECURE window while sampleFrame answered PROTECTED. The vision
        // path now reports the same thing.
        val fallback = TextScreenFallback(
            captureFrame = { null },
            captureWasProtected = { true },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> = emptyList()
            },
            size = { width to height },
        )
        val outcome = kotlinx.coroutines.runBlocking { fallback.bound(observation(), display, "lease", 1_000L) }
        assertTrue("a refused outcome", outcome is dev.pocketagent.agent.vision.FrameOutcome.Refused)
        assertEquals(
            "and it says the screen is protected, not missing",
            dev.pocketagent.agent.vision.FrameRefusalKind.SECURE_CAPTURE,
            (outcome as dev.pocketagent.agent.vision.FrameOutcome.Refused).kind,
        )
        assertEquals(TextScreenFallback.PROTECTED_OUTCOME, fallback.lastOutcome)
    }

    @Test
    fun aWindowPictureOfAnotherWindowIsRefused() {
        // J6: the frame is window 770 while the observation names 770 — matching. A frame of a different id is not.
        var frameWindow = 999
        val fallback = TextScreenFallback(
            captureFrame = {
                dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(1, 2, 3), 0, 0, frameWindow, 1080, 2400)
            },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> = listOf(OcrLine("x", listOf(0, 0, 10, 10), 0.9f))
            },
            frameFacts = { FrameFacts(false, 1000, 1080, 2400) },
            size = { width to height },
        )
        val mismatched = kotlinx.coroutines.runBlocking { fallback.bound(observation(), display, "lease", 1_000L, setOf(pkg)) }
        assertEquals(
            dev.pocketagent.agent.vision.FrameRefusalKind.WINDOW_MISMATCH,
            (mismatched as dev.pocketagent.agent.vision.FrameOutcome.Refused).kind,
        )
        frameWindow = 770
        val matched = kotlinx.coroutines.runBlocking { fallback.bound(observation(), display, "lease", 1_000L, setOf(pkg)) }
        assertTrue("the right window is read: $matched", matched is dev.pocketagent.agent.vision.FrameOutcome.Proven)
    }

    @Test
    fun aSecretFieldsTextIsDroppedFromACroppedPictureToo() {
        // The dialog's password field is at (440,1090)-(640,1170) on screen; its text is at (400,300)-(560,360) in the
        // picture of the dialog, which starts at (60,800). Compared without moving, the two never overlap and the
        // password's characters went to the model.
        val view = kotlinx.coroutines.runBlocking {
            oneFrame(60, 800, 960, 700, 960, 700).viewFor(
                observation(
                    Element(
                        ref = "pwd", role = ElementRole.EDIT_TEXT, label = "", pkg = pkg, windowId = 770,
                        bounds = Bounds(440, 1090, 640, 1170), sensitiveField = true, displayId = display,
                    ),
                ),
                display, setOf(pkg),
            )
        }
        assertTrue("the secret's text never reaches the view", view?.textLines.orEmpty().isEmpty())
    }

    @Test
    fun aPointOffTheDisplayIsNotAPlaceToTap() {
        // A window dragged half off the left edge: the left half of its picture is nowhere on screen.
        val geometry = dev.pocketagent.agent.vision.FrameMapping.geometryOf(
            pictureWidth = 960, pictureHeight = 700, displayWidth = 1080, displayHeight = 2400,
            originX = -480, originY = 800, windowWidth = 960, windowHeight = 700,
        )
        assertNull(geometry.toScreen(100, 330))
        assertEquals(20 to 1130, geometry.toScreen(500, 330))
    }

    @Test
    fun theVisionPathDoesNotSendAnotherAppsScreenEither() {
        val fallback = TextScreenFallback(
            captureFrame = { dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(1, 2, 3), 0, 0, 0) },
            ocr = object : dev.pocketagent.m0c.display.ScreenOcr {
                override suspend fun read(png: ByteArray): List<OcrLine> = emptyList()
            },
            frameFacts = { FrameFacts(false, 1000, 1080, 2400) },
            size = { width to height },
        )
        fun kind(vararg windows: Window) = kotlinx.coroutines.runBlocking {
            fallback.bound(observation(windows = windows.toList()), display, "lease", 1_000L, setOf(pkg))
        }.let { (it as dev.pocketagent.agent.vision.FrameOutcome.Proven).frame.refusal }
        val ours = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 770, displayId = display)
        val other = Window(pkg = "com.example.other", type = WindowType.APPLICATION, windowId = 5, displayId = display)
        val bank = Window(pkg = "com.icbc", type = WindowType.APPLICATION, windowId = 6, displayId = display)
        assertEquals(null, kind(ours))
        assertEquals(dev.pocketagent.agent.vision.FrameRefusalKind.NO_APPLICATION_WINDOW, kind(other))
        assertEquals("a bank over the run's page", dev.pocketagent.agent.vision.FrameRefusalKind.BLOCKED_APP, kind(ours, bank))
    }
}
