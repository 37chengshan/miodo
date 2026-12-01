package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.AgentPlan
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * M08d: the cross-app send stage starts only on a fresh screen that still shows what the fill stage composed, and
 * it is the only stage engine wired to the real send guard.
 */
class CrossAppSendStageTest {

    private val pkgA = "dev.pocket.a"
    private val pkgB = "dev.pocket.b"
    private val slot = SlotName("body")

    private fun plan(to: String = "Alice") = AgentPlan(
        title = "t", app = "B", pkg = pkgA, to = to, body = "", steps = emptyList(),
        subtasks = listOf(
            Subtask("read", "A", pkgA, produces = slot),
            Subtask("write", "B", pkgB, needs = listOf(SlotNeed(slot, SlotShape.TEXT))),
        ),
    )

    private fun screen(pkg: String = pkgB, body: String = "hello") = Observation(
        taskId = "task",
        epoch = 1L,
        capturedAt = 0L,
        generation = 1L,
        displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = 4)),
        elements = listOf(
            Element(
                ref = "input",
                role = ElementRole.EDIT_TEXT,
                value = body,
                pkg = pkg,
                windowId = 7,
                bounds = Bounds(0, 0, 500, 100),
                displayId = 4,
            ),
        ),
    )

    private val composed = ComposedDraft("Alice", "hello", setOf(slot))

    private fun refusal(d: CrossAppSendStage.Decision): String = (d as CrossAppSendStage.Decision.Refuse).why

    @Test
    fun theComposedDraftStillOnScreenGoesToTheLastStagesApp() {
        assertEquals(CrossAppSendStage.Decision.Go(pkgB, null), CrossAppSendStage.decide(plan(), composed, screen()))
    }

    @Test
    fun aStopOrAFillThatNeverComposedSendsNothing() {
        // stop() clears the run's drafts; the send stage then has nothing to send.
        assertEquals("not_composed", refusal(CrossAppSendStage.decide(plan(), null, screen())))
    }

    @Test
    fun aBodyWithoutScreenProvenanceIsNotThisStagesToSend() {
        val typed = composed.copy(slots = emptySet())
        assertEquals("not_screen_sourced", refusal(CrossAppSendStage.decide(plan(), typed, screen())))
    }

    @Test
    fun aBodyChangedAfterComposingIsRefused() {
        assertEquals("body", refusal(CrossAppSendStage.decide(plan(), composed, screen(body = "hello!"))))
    }

    @Test
    fun anotherAppInFrontIsRefused() {
        assertEquals("front", refusal(CrossAppSendStage.decide(plan(), composed, screen(pkg = pkgA))))
        assertEquals("front", refusal(CrossAppSendStage.decide(plan(), composed, null)))
    }

    @Test
    fun aDraftForAnotherRecipientIsRefused() {
        assertEquals("recipient", refusal(CrossAppSendStage.decide(plan(to = "Bob"), composed, screen())))
    }

    private fun titled(title: String) = screen().let { s ->
        s.copy(elements = s.elements + Element(ref = "conv:route-1", role = ElementRole.TEXT, label = title, pkg = pkgB, windowId = 7,
            bounds = Bounds(0, 0, 500, 60), displayId = 4))
    }

    @Test
    fun anotherConversationNamedOnScreenIsRefused() {
        // 11-22 (OCR): the draft's recipient is the plan's own, so only the screen can say who is open.
        assertEquals("recipient_on_screen", refusal(CrossAppSendStage.decide(plan(), composed, titled("Bob"))))
        assertEquals(CrossAppSendStage.Decision.Go(pkgB, null), CrossAppSendStage.decide(plan(), composed, titled("Alice")))
    }

    @Test
    fun aRouteCarriedAsChatEvidenceNamesTheOpenConversationToo() {
        // On a device the route is chat evidence, not the ref; the fixture convention puts it in the ref.
        val s = screen().let { it.copy(elements = it.elements + Element(ref = "title", role = ElementRole.TEXT, label = "Bob", pkg = pkgB,
            windowId = 7, bounds = Bounds(0, 0, 500, 60), displayId = 4, chatEvidence = "conv:route-1")) }
        assertEquals("recipient_on_screen", refusal(CrossAppSendStage.decide(plan(), composed, s)))
    }

    @Test
    fun theSendCardShowsOnlyTheComposedWords() {
        // 11-22 (OCR): the loop can still edit the box after the stage's check; the card must not carry new words.
        assertEquals(null, CrossAppSendStage.cardProblem(composed, pkgB, screen(), isSend = true))
        assertEquals(dev.pocketagent.engine.SendProblem.BodyChanged, CrossAppSendStage.cardProblem(composed, pkgB, screen(body = "hello!"), isSend = true))
        assertEquals(dev.pocketagent.engine.SendProblem.NotApproved, CrossAppSendStage.cardProblem(null, pkgB, screen(), isSend = true))
        val dialog = screen().copy(elements = emptyList())
        assertEquals("no box on screen, nothing to compare", null, CrossAppSendStage.cardProblem(composed, pkgB, dialog, isSend = true))
    }

    @Test
    fun aSensitiveTapTheSendRulesDoNotRecogniseNeverGetsTheSendStagesCard() {
        // 11-22: it would be approved by the owner but leave no ledger record, so a retry could send twice.
        assertEquals(dev.pocketagent.engine.SendProblem.UnrecognisedControl,
            CrossAppSendStage.cardProblem(composed, pkgB, screen(), isSend = false))
        assertEquals("even with no box to compare", dev.pocketagent.engine.SendProblem.UnrecognisedControl,
            CrossAppSendStage.cardProblem(composed, pkgB, screen().copy(elements = emptyList()), isSend = false))
        assertTrue("the stage's guard asks the real send rules",
            java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
                .contains("observation, isSend(request, observation),"))
    }

    @Test
    fun onlyTheSendStageGetsTheRealGuardAndOnlyAfterItsCheck() {
        val session = File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val at = session.indexOf("private suspend fun runCrossAppSend(")
        val end = session.indexOf("/** Opens [pkg] on the display the run already holds", at)
        assertTrue("the send stage exists", at >= 0 && end > at)
        val body = session.substring(at, end)
        val check = body.indexOf("CrossAppSendStage.decide(")
        val engine = body.indexOf("service.newEngine(")
        assertTrue("the fresh-screen check runs before the engine exists", check in 0 until engine)
        // B6/B7: Messages' stage uses Lane B's phone contract over the same book/ledger; every other app still gets
        // the real send-stage guard. Both submit through this engine's one gate.
        val guardChoice = body.substringAfter("val stageGuard = if (").substringBefore("val engineHandle")
        assertTrue("Messages uses the phone contract", "phoneApproval.sendGuard()" in guardChoice)
        assertTrue("other apps keep the real send-stage guard", "sendStageGuard" in guardChoice)
        assertTrue("the engine is built with the chosen guard", "sendGuard = stageGuard," in body)
        assertTrue(session.contains("object : SendGuard by sendGuard"))
        // 11-22 (OCR): hands-off approves a sensitive tap the send rules did not recognise; in a cross-app run that
        // tap may be the send. Both stages make every sensitive action the owner's.
        assertEquals(2, Regex("override fun requiresOwner\\(request: ActionRequest, observation: Observation\\): Boolean = true").findAll(session).count())
        assertTrue("and settles delivery like a single-app send", body.contains("sendOutcome = settlement.wrap(::finishSend)"))
        assertTrue("a Done that settled nothing is not a delivery", body.contains("settlement.verdict(") && body.contains("sendsMessage = true"))
        val fence = body.indexOf("currentCoroutineContext().isActive")
        assertTrue("a Stop that raced the new engine stops it before the loop", fence in engine until body.indexOf("DisplayRun("))
        assertTrue("and its own package", body.contains("targetPackageOverride = pkg"))
        val subtaskAt = session.indexOf("private suspend fun runCrossAppSubtask(")
        // The boundary is the next top-level declaration, however it is documented — a doc-comment anchor made this
        // test fail on a comment rewrite that changed nothing about the code it asserts. This is the last function in
        // the file, so the end of the text is the boundary.
        val nextTopLevel = session.indexOf("\n    private ", subtaskAt + 1)
            .let { if (it < 0) session.length else it }
        val subtask = session.substring(subtaskAt, nextTopLevel)
        assertTrue("fill stages keep the refusing guard", subtask.contains("sendGuard = draftStageGuard"))
        // One task id, several loops: each loop's action ids must differ or the journal merges their records.
        assertTrue("each fill stage has its own action ids", subtask.contains("actionIdPrefix = \"vd-s\${input.ordinal}\""))
        assertTrue("a fill stage's late draft is bound to its run", subtask.contains("sendDrafts.compose(it, runId)"))
        assertTrue("the send card is checked against the composition", session.contains("CrossAppSendStage.cardProblem("))
        assertTrue("and so does the send stage", body.contains("actionIdPrefix = \"vd-send\""))
        val startAt = session.indexOf("private fun startCrossApp(")
        assertEquals(
            "a completed staged run sends only when the plan sends",
            true,
            session.substring(startAt, at).contains("if (!p.sendsMessage)") &&
                session.substring(startAt, at).contains("runCrossAppSend("),
        )
    }

    @Test
    fun wechatStrongRouteIsPreservedAndTitleVerifiedWithoutPrefixRefusal() {
        val wechatPkg = WeChatConversation.PACKAGE
        val wechatPlan = AgentPlan(
            title = "t", app = "微信", pkg = pkgA, to = "妈妈", body = "", steps = emptyList(),
            subtasks = listOf(
                Subtask("read", "A", pkgA, produces = slot),
                Subtask("write", "微信", wechatPkg, needs = listOf(SlotNeed(slot, SlotShape.TEXT))),
            ),
        )
        val wechatComposed = ComposedDraft("妈妈", "明天见", setOf(slot))
        val proof = WeChatIdentityProof(
            account = WeChatAccountScope("acct-1", WeChatIdentitySource.HOST_NAVIGATION),
            conversation = WeChatConversationKey(WeChatConversationKind.CONTACT, "conv-1"),
            source = WeChatIdentitySource.HOST_NAVIGATION,
            binding = WeChatIdentityFrame(displayId = 4, leaseId = "lease-1", windowId = 7, pkg = wechatPkg, frameId = "f1", navigationId = "n1"),
        )
        fun wechatScreen(title: String) = Observation(
            taskId = "task", epoch = 1L, capturedAt = 0L, generation = 1L, displayId = 4,
            windows = listOf(Window(wechatPkg, WindowType.APPLICATION, windowId = 7, displayId = 4)),
            elements = listOf(
                Element("title", ElementRole.TEXT, label = title, pkg = wechatPkg, windowId = 7, bounds = Bounds(300, 80, 700, 150), displayId = 4),
                Element("input", ElementRole.EDIT_TEXT, value = "明天见", pkg = wechatPkg, windowId = 7, bounds = Bounds(100, 2200, 800, 2300), displayId = 4),
            ),
        )
        val strongReader = ConversationReader { obs ->
            val frame = WeChatIdentityFrame.of(obs, leaseId = "lease-1", frameId = "f1", navigationId = "n1")
            WeChatConversation.read(obs, requireInput = true, proof = proof, frame = frame)
        }

        val go = CrossAppSendStage.decide(wechatPlan, wechatComposed, wechatScreen("妈妈"), conversations = strongReader)
        assertTrue(go is CrossAppSendStage.Decision.Go)
        val goRef = (go as CrossAppSendStage.Decision.Go).conversation
        assertTrue(WeChatConversation.isStrongRoute(goRef))
        assertTrue(goRef!!.route.startsWith("wechat-id:v1:"))

        val mismatch = CrossAppSendStage.decide(wechatPlan, wechatComposed, wechatScreen("爸爸"), conversations = strongReader)
        assertEquals("recipient_on_screen", refusal(mismatch))
    }
}
