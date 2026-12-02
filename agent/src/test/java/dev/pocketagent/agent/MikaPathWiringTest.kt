package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5-B: the Mika path is reachable from the session, and only where it is supposed to be.
 *
 * These are source tests, and deliberately so. What they guard is **wiring**, not behaviour: whether `startEngine`
 * gives a run the frozen choice and a factory, whether the factory builds a run against *this run's* gate, and
 * whether the old path is left untouched. Every one of those is a parameter with a null default — forgetting it
 * compiles, passes every existing test, and produces a run that silently takes the other loop. There is no behaviour
 * to observe without a device and a provider, which is why the alternatives would be worse: an integration test that
 * needs both, or nothing.
 *
 * The behaviour of each placed part is pinned where it lives: `MikaCardLedgerTest` (card events), `Safe01GatePortTest`
 * (gate refusals), `Stop01RunTest` (stop and in-flight), `EngineChoiceFrozenTest` (the freeze).
 */
class MikaPathWiringTest {

    private val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
    private val displayRun = java.io.File("src/main/java/dev/pocketagent/agent/DisplayRun.kt").readText()

    @Test
    fun everySegmentUsesTheTasksFrozenLoopAndHasAMikaFactory() {
        val runs = constructions("DisplayRun(").filter { it.second.contains("engine =") }
        assertEquals("first, continuation, send and subtask", 4, runs.size)
        runs.forEach { (line, body) ->
            assertTrue("EngineSession.kt:$line silently defaults to the old loop", body.contains("engineChoice = activeEngine"))
            assertTrue("EngineSession.kt:$line has no conditional Mika factory", body.contains("mikaRun = if (activeEngine == EngineChoice.Mika)"))
            assertTrue("EngineSession.kt:$line must use the session's shared factory", body.contains("mikaRunFactory("))
        }
    }

    @Test
    fun theFirstSegmentPassesItsCardOnlyOnTheMikaPath() {
        val first = constructions("DisplayRun(").first { it.second.contains("engine =") }.second
        assertTrue(first.contains("runLedger = if (activeEngine == EngineChoice.Mika)"))
        assertTrue(first.contains("mikaRun = if (activeEngine == EngineChoice.Mika)"))
        val factory = source.substringAfter("private fun mikaRunFactory(").substringBefore("private fun taskRowFor")
        // U6: the timeline's events are published through a wrapper that also folds steps into the saved row.
        assertTrue("all segments publish through one task timeline",
            factory.contains("publishEvent = publish") && factory.contains("val events = timeline.segment(step)") && factory.contains("events(event)"))
        assertTrue("the factory cannot reset the task's ledger", factory.contains("TaskRunHold.current()"))
    }

    /** The 14 lines of comment above a construction, which is where a segment says which loop it is on. */
    private fun labelBefore(line: Int): String =
        source.lines().drop(maxOf(0, line - 16)).take(15).joinToString("\n")

    @Test
    fun theRunReadsTheObservationFromTheEngineItWasGiven() {
        // A second traversal of the screen would be a second answer about what is on it. The Mika run must read the
        // engine's own backend, exactly as the old loop does.
        val factory = source.substringAfter("private fun mikaRunFactory(", "")
        assertTrue("observe must come from the engine's backend", "observe = { engine.observeForLoop() }" in factory)
        assertTrue("and the binding is this run's display", "bindsTo = { obs -> obs.displayId == displayId }" in factory)
    }

    @Test
    fun theMikaModelFeedsTheSameAnswerRowTheCardDoesNotOwn() {
        // C1: the Mika engine's answer streams into the *chat's* row, the same one both engines write, so the wiring
        // is one callback at the factory. A run without it compiles and looks right while the answer only appears at
        // the end — the defect this pins. The callback's own contract (a snapshot, not a piece) is proven on the
        // adapter by `MikaChatModelStreamingTest`; this asserts it is connected at all, and to this send's token.
        val factory = source.substringAfter("private fun mikaRunFactory(", "")
        assertTrue(
            "the Mika model's visible text must reach the session's answer row",
            "onVisibleText = { text -> publishReplySnapshot(text, replyToken) }" in factory,
        )
        // U13 (12-02): only the final turn's text is the answer. A tool turn's narration ("I'll open it first") was
        // left in the row and hung under the card for the whole run; the turn's event now drops it.
        assertTrue(
            "a tool turn's narration must not stay in the chat",
            "if (event.error != null || event.toolCalls.isNotEmpty()) dropStreamedReply(replyToken)" in factory,
        )
        // The token is the send's own: a late piece from a stopped run must not grow the next answer's row.
        val token = factory.indexOf("val replyToken = synchronized(replyGate) { sendToken }")
        assertTrue("the token is read from the session, not minted here", token in 0..factory.indexOf("MikaModelChain.build("))
    }

    @Test
    fun theMikaModelIsTheSnapshotsWholeChainNotItsMainEntry() {
        // P1-2: the factory used to construct one MikaChatModel for `snapshot.main`, so the fallback slots the page
        // draws were never reached by a run. The production path is the chain builder; a single-model construction here
        // again would compile and look right while a 429 still ended the task.
        val factory = source.substringAfter("private fun mikaRunFactory(", "")
        assertTrue("the chain builder is the production construction", "MikaModelChain.build(" in factory)
        assertTrue("the factory receives the run's frozen models", "models: RunModels," in factory)
        assertTrue("and uses them instead of a second read", "val snapshot = models.snapshot" in factory)
        assertFalse(
            "the factory must not resolve its own snapshot",
            "ModelSnapshots.forApp(context)" in factory.substringBefore("val run = dev.pocketagent.agent.mika.MikaRun("),
        )
        assertTrue("no member is addressed without its own credential", "credentialOf = { binding ->" in factory)
        // P1-3: the row must name the member that ran; a callback without one re-reads the current settings instead.
        assertTrue("the trace/verify callback names the member", "onEvent = { member, event ->" in factory)
        assertTrue("the usage callback names the member", "onUsage = { member, event ->" in factory)
        assertTrue(
            "the book is not fed from the legacy single-provider pair",
            "ModelPair.state(" !in factory,
        )
        assertTrue(
            "the call site passes the run's own frozen object",
            "models = runModels," in source,
        )
    }

    @Test
    fun theDisplayRunBranchesOnTheChoiceAndNothingElse() {
        // One branch, at the top of `run`, and no other `EngineChoice` test inside the old loop's body: a second
        // branch deeper down would be the "third path" the plan forbids.
        val run = displayRun.substringAfter("suspend fun run(userText: String", "")
        assertTrue("the branch must be the first thing", "if (engineChoice == EngineChoice.Mika) return runMika(userText)" in run.take(600))
        val count = Regex("EngineChoice\\.Mika").findAll(displayRun).count()
        assertEquals(
            "one dispatch point (plus the doc comment's own mention)", 2, count,
        )
    }

    @Test
    fun theReleaseBuildCannotReachThePreference() {
        // The debug gate is in the host, and it has to be a gate: `EnginePref.forLaunch` behind a debuggable check,
        // with the default loop as the only answer otherwise (tt 11-28: Mika, for the vivo gate).
        val activity = java.io.File("../appui/src/main/java/dev/pocketagent/appui/MainActivity.kt").readText()
        assertTrue(
            "MainActivity must check FLAG_DEBUGGABLE before reading the engine preference",
            "FLAG_DEBUGGABLE) != 0" in activity && "EnginePref.forLaunch(" in activity,
        )
        val branch = activity.substringAfter("val engineChoice = if (debuggable)", "").take(400)
        assertTrue("and a non-debug build must be the default, Mika", "EngineChoice.Mika" in branch.substringAfter("} else {"))
    }

    @Test
    fun theSessionAsksAboutAnAppClosedDisplayLikeADisplayLostOne() {
        // H8/H18: a host ending must reach the one EscapePolicy question the old loop uses — Auto asks before
        // continuing on the owner's screen, VirtualOnly stops, and a yes continues. A new reason that skipped this
        // block would end every app-closed task with no way to carry on.
        val block = source.substringAfter("val screenLost = result is", "").substringBefore("val helperLine")
        assertTrue("the app-closed reason is recognised", "LoopHandback.APP_CLOSED" in block)
        assertTrue("and goes through the same resolution", "if (escaped || screenLost || appClosed || noFreshFrame)" in block)
        assertTrue("with its own degrade cause", "DegradeCause.APP_CLOSED_BY_SYSTEM" in block)
    }

    @Test
    fun aStaleVirtualDisplayUsesTheSameOwnerConfirmation() {
        val block = source.substringAfter("val noFreshFrame = ", "").substringBefore("val helperLine")
        assertTrue("only the freshness handback qualifies", "result.detail == \"vd_frame_stale\"" in block)
        assertTrue("asks via the existing owner gate", "resolveEscape(" in block)
        assertTrue("names the capture failure", "noFreshFrame -> DegradeCause.NO_PICTURE" in block)
        assertTrue("opens the main display after consent", "EscapeOutcome.ContinueOnMain" in block && "continueOnMain(" in block)
    }

    @Test
    fun theMikaLaunchSeamTriesAppThenShellThenEndsBlocked() {
        // V-04/H17: order and ending are wiring, not prose. A run that silently keeps reading after both ways
        // refused is the device bug this guards.
        assertTrue("the Mika lease branch uses the ordered seam", "launchOnLeaseDisplayMika(" in source)
        assertTrue("the two ways come from one policy", "LaunchWays.run(" in source)
        assertTrue("each attempt is grep-able", "\"MiodoLaunch\"" in source)
        assertTrue("a blocked launch is its own cause", "LAUNCH_BLOCKED_BY_SYSTEM" in source)
        assertTrue("the run ends on it instead of reading main", "launch_blocked_by_system" in source)
        val port = java.io.File("src/main/java/dev/pocketagent/agent/mika/GateScreenPort.kt").readText()
        assertTrue("the model's phone_launch_app uses the host seam", "private val launchApp: suspend (packageName: String, cold: Boolean) -> Boolean" in port)
        assertTrue("a refused launch says which one it was", "launch_blocked_by_system" in port)
    }

    @Test
    fun theMikaSwitchUsesTheReboundEngineAndHonoursCold() {
        val mika = java.io.File("src/main/java/dev/pocketagent/agent/mika/MikaRun.kt").readText()
        assertTrue("after a switch reads use the rebound engine", "observationForRun()" in mika)
        assertTrue("and the stamp too", "latestStampForRun()" in mika)
        assertTrue("the port is rebound on a successful switch", "?.rebind(next, pkg)" in mika)
        assertTrue("the factory can rebuild the engine", "rebuildEngineFor = { target ->" in source)
        assertTrue("cold reaches the launch intent", "FLAG_ACTIVITY_CLEAR_TASK" in source)
    }

    @Test
    fun theMikaFactoryCarriesHistoryAppsAndTheHostSeams() {
        // C1/C7: prior turns are the conversation's own allowed rows, paired for Mika; B4/C6: the app list is the
        // old planner's sorted list. b16/H8: the display and the escape watcher are the session's live facts, and
        // W2a/F2/F3: the owner wait is the same port the old loop uses. Each is a parameter whose default would
        // silently leave the Mika path without it.
        val factory = source.substringAfter("private fun mikaRunFactory(", "").substringBefore("private fun taskRowFor")
        for (needed in listOf(
            "priorTurns = dev.pocketagent.agent.mikaTurnsOf(",
            "installedApps = installed,",
            "displayExists = { service.displayExists(displayId) },",
            "listTasks = if (leaseId != null)",
            "moveTask = if (leaseId != null)",
            "waitForOwner = waitForOwner,",
            "confirmationQuestion = {",
            "launchApp = { pkg, cold -> openAppDuringRunCancellable(pkg, cold) },",
            "rebuildEngineFor = { target ->",
        )) {
            assertTrue("the Mika factory must wire `$needed`", needed in factory)
        }
    }

    @Test
    fun theMikaFactoryOffersTheTaskDisplayBrowserAndDeepLinks() {
        // C3: `phone_open_link` is advertised only with the deepLinks flag, and its open callback must be the session's
        // task-display one (SystemIntent.OpenLink routes to the owner's display). Share stays absent until an approved
        // task-display share path exists, so the share tool is not offered.
        val factory = source.substringAfter("private fun mikaRunFactory(", "").substringBefore("private fun taskRowFor")
        assertTrue("the host's browser open is passed", "browserOpen = { url, target -> openBrowserLinkOnRunDisplay(url, target) }" in factory)
        assertTrue("the deep-link tool is advertised", "deepLinks = true" in factory)
        assertFalse("share has no approved path and must stay unadvertised", "share = " in factory)
        val mika = java.io.File("src/main/java/dev/pocketagent/agent/mika/MikaRun.kt").readText()
        assertTrue("the one browser chain is built from the host callback", "MikaBrowserActions(" in mika)
        assertTrue("a verified browser open rebinds the gate", "port.rebind(next, pkg)" in mika)
    }

    @Test
    fun theMikaRunCanHandTheFrontBackAfterAnOwnerAnswer() {
        // B2 (11-29 walk): the owner answered a run's question in Miodo and the run died as app_closed_by_system —
        // Miodo was in front, the app untouched behind it. The seam and the chat's side of it are both optional
        // parameters/blocks: a rename, a dropped argument or a null default compiles and silently restores the bug,
        // and no unit test can catch that without a device and a provider. So the wiring is pinned here, and the
        // behaviour where it lives (`MikaOwnerReturnTest` for the run, `DeviceBackends` for the read).
        val factory = source.substringAfter("private fun mikaRunFactory(", "").substringBefore("private fun taskRowFor")
        assertTrue(
            "the run is given the session's return path, bound to this run's display",
            "returnToApp = { pkg -> returnToRunApp(pkg, displayId) }" in factory,
        )
        assertTrue("and the return path is the session's own", "private suspend fun returnToRunApp(" in source)
        assertTrue(
            "the chat is what steps aside, and only for the owner's own screen",
            "if (displayId != android.view.Display.DEFAULT_DISPLAY) return true" in source,
        )
        val mika = java.io.File("src/main/java/dev/pocketagent/agent/mika/MikaRun.kt").readText()
        assertTrue(
            "MikaRun.Options declares the seam with a null default (no device layer, no seam)",
            "val returnToApp: (suspend (String) -> Boolean)? = null" in mika,
        )
        assertTrue("and the run calls it before it goes on", "returnAfterAnswer()" in mika)
        // The chat side: installed while it is started (the only time it can be in front), cleared when it stops, so
        // a stopped chat can never be moved by a run.
        val activity = java.io.File("../appui/src/main/java/dev/pocketagent/appui/MainActivity.kt").readText()
        assertTrue(
            "MainActivity hands the move to the main thread and reports that it asked",
            "dev.pocketagent.m0c.OwnChatVisibility.aside = { runOnUiThread { moveTaskToBack(true) }; true }" in activity,
        )
        assertTrue("a stopped chat steps aside for nobody", "dev.pocketagent.m0c.OwnChatVisibility.aside = null" in activity)
        val visibility = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/OwnChatVisibility.kt").readText()
        assertTrue("the seam is absent until the chat installs it", "var aside: (() -> Boolean)? = null" in visibility)
        assertTrue("and an absent chat answers false, never true", "fun stepAside(): Boolean = aside?.invoke() ?: false" in visibility)
    }

    /** Each `name(` call, with its start line and full argument text. */
    private fun constructions(name: String): List<Pair<Int, String>> = bracketCalls(source, name)

    /** The same, but only those that *convert* — i.e. all of them; kept as its own name for the read. */
    private fun conversions(name: String): List<Pair<Int, String>> = constructions(name)

    private fun bracketCalls(text: String, name: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        var index = text.indexOf(name)
        while (index >= 0) {
            var depth = 0
            var i = index + name.length - 1
            while (i < text.length) {
                when (text[i]) {
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                i++
            }
            out += (text.take(index).count { it == '\n' } + 1) to text.substring(index, minOf(i + 1, text.length))
            index = text.indexOf(name, i + 1)
        }
        return out
    }
}
