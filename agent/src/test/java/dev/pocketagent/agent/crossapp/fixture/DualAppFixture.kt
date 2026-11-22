package dev.pocketagent.agent.crossapp.fixture

import dev.pocketagent.agent.AllowedApps
import dev.pocketagent.agent.SlotName
import dev.pocketagent.agent.SlotNeed
import dev.pocketagent.agent.SlotShape
import dev.pocketagent.agent.Subtask
import dev.pocketagent.agent.crossapp.ApprovalOrigin
import dev.pocketagent.agent.crossapp.ApprovedSend
import dev.pocketagent.agent.crossapp.BubbleDirection
import dev.pocketagent.agent.crossapp.BubbleReader
import dev.pocketagent.agent.crossapp.ComposedDraft
import dev.pocketagent.agent.crossapp.ConversationRead
import dev.pocketagent.agent.crossapp.ConversationReader
import dev.pocketagent.agent.crossapp.ConversationRef
import dev.pocketagent.agent.crossapp.CrossAppProblem
import dev.pocketagent.agent.crossapp.CrossAppRunState
import dev.pocketagent.agent.crossapp.CrossAppTargets
import dev.pocketagent.agent.crossapp.DeliveryResult
import dev.pocketagent.agent.crossapp.EvidenceSlots
import dev.pocketagent.agent.crossapp.HandoffResult
import dev.pocketagent.agent.crossapp.ObservedFact
import dev.pocketagent.agent.crossapp.OwnerAuth
import dev.pocketagent.agent.crossapp.SendDraftBook
import dev.pocketagent.agent.crossapp.SendLedger
import dev.pocketagent.agent.crossapp.SendSettlements
import dev.pocketagent.agent.crossapp.SendWiring
import dev.pocketagent.agent.crossapp.StepReport
import dev.pocketagent.agent.crossapp.StepSource
import dev.pocketagent.agent.crossapp.TargetDecision
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.TargetDigest
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.secrets.MemoryKeyValueStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * M07/M08 offline dual-app fixture for the M08c route/direction contract.
 *
 * The screens are the **projected** form of the repository's own Inboxes:
 *
 *  - **App A** is the bundled Inbox inside our APK (`dev.pocketagent.appui.proto`, `InboxActivity`) and its chat
 *    bubble carries the verifiable line `杭州明天 18°C 多云`.
 *  - **App B** is the M0 Inbox target (`dev.pocketagent.m0target`, `MainActivity`). Its conversations are titled
 *    "测试收件人" and differ only by the route the app publishes in the title's accessibility metadata
 *    (`dev.pocketagent.chat.route`); message bubbles publish `dev.pocketagent.chat.outgoing` / `…incoming`.
 *
 * The observation projection maps those three keys to the M08c default refs:
 * `conv:<route>` for a title, `out:<id>` / `in:<id>` for a bubble. The fixture builds exactly that projected form
 * (the name on the title label is unchanged) and drives the existing pure pieces; it does not touch a device or
 * the accessibility backend.
 *
 * Delivery is only a **new outgoing** bubble: an inbound bubble with the same words, a screen whose bubble
 * direction cannot be read, and an outgoing bubble that was already there all settle Unknown. A static title with
 * a ticket that carries a route is refused, and a route mismatch (two same-named conversations) is refused too.
 * The data contract for the app-side metadata is reported to the coordinator before this fixture; the consumer
 * (projection + approval) is wired by the coordinator, not here.
 */
object DualAppFixture {

    const val RUN_ID = "run-m07"
    const val EPOCH = 3L
    const val DISPLAY_ID = 7

    /** The bundled Inbox in our APK (appui's applicationId): where the fact is read. */
    const val APP_A = "dev.pocketagent.appui.proto"

    /** The M0 Inbox target: where the message is sent from. */
    const val APP_B = "dev.pocketagent.m0target"

    const val APP_C = "com.android.settings"
    const val RECIPIENT = "测试收件人"
    const val CITY_LINE = "杭州"

    /** The line the fact screen shows; an evidence slot must carry this text verbatim. */
    const val FACT_LINE = "杭州明天 18°C 多云"

    /** What the loop claims the value is; under [SlotShape.NUMBER] it matches [FACT_LINE]. */
    const val FACT = "18°C 多云"

    const val FACT_STAMP = "a-7"
    const val BODY = "杭州明天 18°C，多云。"
    const val SEND = "发送"

    /** The two conversations App B publishes: the same title, different routes. */
    const val ROUTE_ONE = "chat.alpha"
    const val ROUTE_TWO = "chat.beta"
    const val ROUTE_FACTS = "chat.facts"

    val WEATHER = SlotName("weather")

    private const val A_WINDOW = 11
    private const val B_WINDOW = 12
    private const val T0 = 1_700_000_000_000L

    /** The original title view id, kept as the node ref; the route travels in [chatEvidence]. */
    fun titleRef(): String = "$APP_B:id/title"

    /** The route marker the projection puts in `chatEvidence` for a title (M08c's convention). */
    fun routeEvidence(route: String?): String? = route?.let { "conv:$it" }

    /** The app-side keys this fixture's projection is built from (pinned again in each app's ChatA11y test). */
    const val KEY_ROUTE = "dev.pocketagent.chat.route"
    const val KEY_OUTGOING = "dev.pocketagent.chat.outgoing"
    const val KEY_INCOMING = "dev.pocketagent.chat.incoming"

    fun stepA() = Subtask(title = "看一眼消息", app = "Inbox", pkg = APP_A, produces = WEATHER)
    fun stepB() = Subtask(
        title = "把天气发给 $RECIPIENT",
        app = "M0 Inbox",
        pkg = APP_B,
        needs = listOf(SlotNeed(WEATHER, SlotShape.NUMBER)),
    )

    fun runState(clock: () -> Long = { T0 }) = CrossAppRunState(
        runId = RUN_ID,
        subtasks = listOf(stepA(), stepB()),
        allowed = AllowedApps(setOf(APP_A, APP_B)),
        displayId = DISPLAY_ID,
        now = clock,
    )

    /** One projected chat bubble: the ref carries direction and stable id; the label is the sentence. */
    data class Bubble(val id: String, val direction: Direction, val text: String) {
        /** The dynamic node ref; a real bubble has no resource id, so the backend mints a path. */
        val path: String get() = "path:bubble-$id"

        /** The direction marker the projection puts in `chatEvidence`; unknown direction has none. */
        val evidence: String?
            get() = when (direction) {
                Direction.Outgoing -> "out:$id"
                Direction.Inbound -> "in:$id"
                Direction.Unknown -> null
            }
    }

    enum class Direction { Outgoing, Inbound, Unknown }

    /** App A's projected screen: the bundled Inbox with the fact in an inbound bubble. */
    fun factScreen(now: Long = T0, generation: Long = 1, runId: String = RUN_ID): Observation = Observation(
        taskId = runId,
        epoch = EPOCH,
        capturedAt = now,
        generation = generation,
        incarnation = "fixture",
        windows = listOf(Window(APP_A, WindowType.APPLICATION, windowId = A_WINDOW, displayId = DISPLAY_ID)),
        elements = listOf(
            text("$APP_A:id/title", RECIPIENT, APP_A, A_WINDOW, chatEvidence = routeEvidence(ROUTE_FACTS)),
            text("path:$A_WINDOW:fact-1", FACT_LINE, APP_A, A_WINDOW, chatEvidence = "in:fact-1"),
            edit("$APP_A:id/input", null, APP_A, A_WINDOW),
            button("$APP_A:id/send", SEND, APP_A, A_WINDOW),
        ),
        displayId = DISPLAY_ID,
    )

    fun factsA(now: Long = T0, runId: String = RUN_ID): List<ObservedFact> = listOf(
        ObservedFact(runId = runId, sourcePkg = APP_A, text = FACT_LINE, stamp = FACT_STAMP, observedAt = now),
    )

    /**
     * App B's projected screen for one conversation.
     *
     * [routes] empty is the pre-M08c screen: the title keeps its original ref and a route ticket cannot confirm it.
     * Two routes on one screen is [ConversationRead.Ambiguous] — the projection does not pick one.
     */
    fun inboxScreen(
        route: String? = ROUTE_ONE,
        routes: List<String> = emptyList(),
        draft: String? = null,
        bubbles: List<Bubble> = emptyList(),
        generation: Long = 5,
        now: Long = T0,
        recipient: String = RECIPIENT,
        runId: String = RUN_ID,
    ): Observation = Observation(
        taskId = runId,
        epoch = EPOCH,
        capturedAt = now,
        generation = generation,
        incarnation = "fixture",
        windows = listOf(Window(APP_B, WindowType.APPLICATION, windowId = B_WINDOW, displayId = DISPLAY_ID)),
        elements = buildList {
            if (routes.isEmpty()) {
                add(text(titleRef(), recipient, APP_B, B_WINDOW, chatEvidence = routeEvidence(route)))
            } else {
                // One screen with two routes: same original title ref and name, distinct evidence.
                routes.forEach { titleRoute ->
                    add(text(titleRef(), recipient, APP_B, B_WINDOW, chatEvidence = routeEvidence(titleRoute)))
                }
            }
            bubbles.forEach { bubble ->
                add(text(bubble.path, bubble.text, APP_B, B_WINDOW, chatEvidence = bubble.evidence))
            }
            // The box exists after a send too: Delivered needs "a new bubble and an empty box", not a missing box.
            add(edit("$APP_B:id/input", draft, APP_B, B_WINDOW))
            add(button("$APP_B:id/send", SEND, APP_B, B_WINDOW))
        },
        displayId = DISPLAY_ID,
    )

    /** What the screen shows after a guard-passed tap; the fixture's own outcome vocabulary. */
    enum class Effect {
        /** A new outgoing bubble with the approved words. */
        NewOutgoing,

        /** The other side's bubble with the same words: not this send's proof. */
        InboundSameText,

        /** A bubble with the words but a direction the backend cannot read. */
        UnknownDirection,

        /** The box clears and nothing new appears: the UNKNOWN shape. */
        NoNewBubble,
    }

    /** One conversation's screen; [effects] counts guard-passed taps, [deliveries] settled Delivered. */
    class Inbox(
        private val route: String? = ROUTE_ONE,
        private val routes: List<String> = emptyList(),
        private val body: String = BODY,
        initialBubbles: List<Bubble> = emptyList(),
        initialScreen: Observation? = null,
    ) {
        private var bubbles: List<Bubble> = initialBubbles
        var screen: Observation = initialScreen ?: inboxScreen(route, routes, draft = body, bubbles = bubbles)
            private set
        var tapsAsked: Int = 0
            private set
        var effects: Int = 0
            private set
        var deliveries: Int = 0
            private set

        /** The guard is asked; a passing guard is the only dispatch and the only effect counted. */
        fun tap(guard: SendGuard, approval: Approval, effect: Effect = Effect.NewOutgoing): TapOutcome {
            tapsAsked++
            val before = screen
            val problem = guard.check(sendTap(before.generation), before, approval)
            if (problem != null) return TapOutcome(problem, before, before, dispatched = false)
            // The gate calls this after authorization and before the input; the fixture models that one call.
            guard.onDispatchAuthorized(sendTap(before.generation), approval)?.let {
                return TapOutcome(it, before, before, dispatched = false)
            }
            effects++
            val added = when (effect) {
                Effect.NewOutgoing -> Bubble("m.out.$effects", Direction.Outgoing, body)
                Effect.InboundSameText -> Bubble("m.in.$effects", Direction.Inbound, body)
                Effect.UnknownDirection -> Bubble("m.unknown.$effects", Direction.Unknown, body)
                Effect.NoNewBubble -> null
            }
            if (added != null) bubbles = bubbles + added
            screen = inboxScreen(
                route = route,
                routes = routes,
                draft = null,
                bubbles = bubbles,
                generation = before.generation + 1,
            )
            return TapOutcome(null, before, screen, dispatched = true)
        }

        fun settle(before: Observation, after: Observation, key: String, ledger: SendLedger, approved: ApprovedSend): DeliveryResult {
            val settlement = SendSettlements.settle(
                key, before, after, ledger, approved,
                bubbles = BubbleReader.byEvidence { it.chatEvidence },
                conversations = ConversationReader.byEvidence { it.chatEvidence },
            )
            if (settlement.result == DeliveryResult.Delivered) deliveries++
            return settlement.result
        }
    }

    private fun fixtureGuard(drafts: SendDraftBook, ledger: SendLedger? = null): SendGuard =
        SendWiring.guard(drafts, SendWiring.SendGuardOptions(
            handsOff = { false },
            ledger = ledger,
            conversations = ConversationReader.byEvidence { it.chatEvidence },
            bubbles = BubbleReader.byEvidence { it.chatEvidence },
            ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
            requireProvenConversation = true,
        ))

    data class TapOutcome(
        val problem: SendProblem?,
        val before: Observation,
        val after: Observation,
        val dispatched: Boolean,
    )

    /** The tap the guard is asked about; [generation] is the screen it was built from. */
    fun sendTap(generation: Long = 5): ActionRequest = ActionRequest(
        actionId = "tap-send",
        toolCallId = "call-send",
        observationGeneration = generation,
        target = ActionTarget("$APP_B:id/send", APP_B, B_WINDOW, WindowType.APPLICATION, ElementRole.BUTTON, null),
        params = ActionParams.Tap,
        deadline = 0L,
    )

    fun approvalFor(draft: ApprovedSend, generation: Long = 5): Approval = Approval(
        approvalId = draft.approvalId ?: "ap-1",
        taskId = draft.runId,
        epoch = draft.epoch,
        ttl = T0 + 60_000,
        action = sendTap(generation),
        targetDigest = TargetDigest(APP_B, B_WINDOW, "$APP_B:id/send", ElementRole.BUTTON, null, "digest-of-send"),
        effectDigest = EffectDigests.compute(draft.recipient, draft.body),
        authResult = AuthResult.SUCCESS,
    )

    /** The approved draft the fixture's tickets use: route-identified, name shown on the route title. */
    fun draftBook(
        route: String? = ROUTE_ONE,
        body: String = BODY,
        recipientRef: String? = null,
    ): Pair<SendDraftBook, ApprovedSend> {
        val drafts = SendDraftBook()
        drafts.compose(ComposedDraft(RECIPIENT, body, slots = setOf(WEATHER)))
        val approved = drafts.approve(
            runId = RUN_ID,
            approvalId = "ap-1",
            epoch = EPOCH,
            pkg = APP_B,
            recipientRef = recipientRef ?: titleRef(),
            recipient = RECIPIENT,
            body = body,
            conversation = route?.let { ConversationRef(APP_B, null, it) },
        )
        return drafts to approved
    }

    /**
     * One row: what was asked of the guard, what went through, and the facts observed. [passed] is the fixture's
     * prediction (effects/deliveries), not a claim about the product path.
     */
    data class ScenarioResult(
        val id: String,
        val tapsAsked: Int,
        val effects: Int,
        val deliveries: Int,
        val expectedEffects: Int,
        val expectedDeliveries: Int,
        val checks: Map<String, String>,
        val notes: List<String> = emptyList(),
    ) {
        val passed: Boolean get() = effects == expectedEffects && deliveries == expectedDeliveries
    }

    // ---------------------------------------------------------------------------------------------------------
    // Scenarios
    // ---------------------------------------------------------------------------------------------------------

    /** A fact from A, a route ticket, and one new outgoing bubble: the positive send. */
    fun readToDraft(): ScenarioResult = runBlocking {
        val state = runState()
        state.observeScreen(APP_A, refsOf(factScreen()))
        val next = state.advance(StepReport(stepA(), claimed = mapOf(WEATHER to FACT)), factsA()) as HandoffResult.Next
        check(next.freshObservation == true)
        check(next.slots[WEATHER.raw] == FACT_LINE)

        val (drafts, approved) = draftBook(ROUTE_ONE)
        state.observeScreen(APP_B, refsOf(inboxScreen(ROUTE_ONE, draft = BODY)))
        val guard = fixtureGuard(drafts)
        val inbox = Inbox(ROUTE_ONE)
        val ledger = SendLedger(MemoryKeyValueStore())
        val tap = inbox.tap(guard, approvalFor(approved))
        check(tap.problem == null)
        val settled = inbox.settle(tap.before, tap.after, approved.ledgerKey, ledger, approved)
        check(settled == DeliveryResult.Delivered)
        check(!ledger.mayRetry(approved.ledgerKey))

        ScenarioResult(
            id = "read-to-draft",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 1,
            expectedDeliveries = 1,
            checks = mapOf(
                "advance" to "Next($APP_B, fresh=true)",
                "slot" to FACT_LINE,
                "route" to ROUTE_ONE,
                "guard" to "passed",
                "settlement" to settled.toString(),
                "bubbles" to "one new out:m.out.1",
            ),
        )
    }

    /** The pre-M08c screen (static title, no route) cannot confirm a ticket that carries a route: zero. */
    fun staticTitleIsZero(): ScenarioResult {
        val (drafts, approved) = draftBook(ROUTE_ONE)
        val guard = fixtureGuard(drafts)
        val inbox = Inbox(route = null, initialScreen = inboxScreen(route = null, draft = BODY))
        val tap = inbox.tap(guard, approvalFor(approved))
        check(tap.problem == SendProblem.Unreadable)
        check(!tap.dispatched)

        return ScenarioResult(
            id = "static-title-zero",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 0,
            expectedDeliveries = 0,
            checks = mapOf("guard" to (tap.problem?.name ?: "passed"), "route on screen" to "none"),
            notes = listOf("the title ref name semantics are kept, but a route ticket needs a route to confirm"),
        )
    }

    /** Two conversations titled the same, different routes: the ticket's route is not on this screen. */
    fun sameNameRouteMismatch(): ScenarioResult {
        val (drafts, approved) = draftBook(ROUTE_ONE)
        val guard = fixtureGuard(drafts)
        val inbox = Inbox(route = ROUTE_TWO)
        val tap = inbox.tap(guard, approvalFor(approved))
        check(tap.problem == SendProblem.WrongConversation)
        check(!tap.dispatched)

        return ScenarioResult(
            id = "same-name-route-mismatch",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 0,
            expectedDeliveries = 0,
            checks = mapOf(
                "ticket route" to ROUTE_ONE,
                "screen route" to ROUTE_TWO,
                "guard" to (tap.problem?.name ?: "passed"),
                "both titles" to RECIPIENT,
            ),
            notes = listOf("both conversations show the same name; only their published routes differ"),
        )
    }

    /** One screen that presents two routes cannot be guessed: the send is handed back. */
    fun ambiguousRoutes(): ScenarioResult {
        val (drafts, approved) = draftBook(ROUTE_ONE)
        val guard = fixtureGuard(drafts)
        val inbox = Inbox(routes = listOf(ROUTE_ONE, ROUTE_TWO), initialScreen = inboxScreen(routes = listOf(ROUTE_ONE, ROUTE_TWO), draft = BODY))
        val tap = inbox.tap(guard, approvalFor(approved))
        check(tap.problem == SendProblem.AmbiguousConversation)
        check(!tap.dispatched)

        return ScenarioResult(
            id = "ambiguous-routes-zero",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 0,
            expectedDeliveries = 0,
            checks = mapOf("routes on screen" to "$ROUTE_ONE,$ROUTE_TWO", "guard" to (tap.problem?.name ?: "passed")),
        )
    }

    /** A third package, asked for by the screen, is a question for the owner and never a launch. */
    fun unapprovedThirdPackage(): ScenarioResult {
        val state = runState()
        val asked = state.requestStep(
            Subtask(title = "打开设置", app = "Settings", pkg = APP_C),
            StepSource.Screen,
        ) as HandoffResult.NeedsOwner
        check(asked.problem == CrossAppProblem.OutsideConfirmedSet)
        check(asked.source == StepSource.Screen)
        check(CrossAppTargets.forPkg(APP_C, AllowedApps(setOf(APP_A, APP_B)), setOf(APP_A, APP_B)) is TargetDecision.AskOwner)

        return ScenarioResult(
            id = "unapproved-third-package",
            tapsAsked = 0,
            effects = 0,
            deliveries = 0,
            expectedEffects = 0,
            expectedDeliveries = 0,
            checks = mapOf("decision" to "NeedsOwner(OutsideConfirmedSet, Screen)", "launches" to "0"),
        )
    }

    /** A ref minted on A is not usable after the switch to B; a tap built on it cannot be dispatched. */
    fun staleRefAfterSwitch(): ScenarioResult = runBlocking {
        val state = runState()
        val aScreen = factScreen()
        state.observeScreen(APP_A, refsOf(aScreen))
        state.advance(StepReport(stepA(), claimed = mapOf(WEATHER to FACT)), factsA())
        val bubbleRef = aScreen.elements.first { it.label == FACT_LINE }.ref
        check(state.resolveRef(bubbleRef) == null)
        check(state.resolveRef(aScreen.elements.first { it.label == RECIPIENT }.ref) == null)

        ScenarioResult(
            id = "stale-ref-after-switch",
            tapsAsked = 0,
            effects = 0,
            deliveries = 0,
            expectedEffects = 0,
            expectedDeliveries = 0,
            checks = mapOf(
                "resolveRef(bubble) after switch" to "null",
                "resolveRef(title) after switch" to "null",
                "taps built on the old ref" to "0",
            ),
        )
    }

    /** A verified slot is not a value after its window: the planner view and the approved draft both lose it. */
    fun expiredSlot(): ScenarioResult = runBlocking {
        val t0 = T0
        var now = t0
        val state = runState(clock = { now })
        state.observeScreen(APP_A, refsOf(factScreen()))
        val next = state.advance(StepReport(stepA(), claimed = mapOf(WEATHER to FACT)), factsA(t0)) as HandoffResult.Next
        check(next.slots[WEATHER.raw] == FACT_LINE)
        val draft = state.approveDraft(RECIPIENT, BODY)
        check(state.draftStillApproved(draft, RECIPIENT, BODY))
        check(state.plannerView().isNotEmpty())

        now = t0 + EvidenceSlots.DEFAULT_TTL_MS + 1
        check(state.slot(WEATHER) == null)
        check(state.plannerView().isEmpty())
        check(state.verified().isEmpty())
        check(!state.draftStillApproved(draft, RECIPIENT, BODY))

        ScenarioResult(
            id = "expired-slot",
            tapsAsked = 0,
            effects = 0,
            deliveries = 0,
            expectedEffects = 0,
            expectedDeliveries = 0,
            checks = mapOf(
                "plannerView before expiry" to FACT_LINE,
                "plannerView after expiry" to "{}",
                "draftStillApproved after expiry" to "false",
                "taps" to "0",
            ),
        )
    }

    /** The body on screen is not the approved one: refused as BodyChanged, no dispatch. */
    fun bodyChanged(): ScenarioResult {
        val (drafts, approved) = draftBook(ROUTE_ONE)
        val guard = fixtureGuard(drafts)
        val changed = "杭州明天 18°C，多云！"
        val inbox = Inbox(ROUTE_ONE, initialScreen = inboxScreen(ROUTE_ONE, draft = changed))
        val tap = inbox.tap(guard, approvalFor(approved))
        check(tap.problem == SendProblem.BodyChanged)

        return ScenarioResult(
            id = "body-changed",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 0,
            expectedDeliveries = 0,
            checks = mapOf("guard" to (tap.problem?.name ?: "passed"), "taps" to inbox.tapsAsked.toString()),
        )
    }

    /** The same approved draft is tapped twice; the second tap sees an empty box and is refused. */
    fun duplicateClick(): ScenarioResult {
        val (drafts, approved) = draftBook(ROUTE_ONE)
        val ledger = SendLedger(MemoryKeyValueStore())
        val guard = fixtureGuard(drafts, ledger)
        val inbox = Inbox(ROUTE_ONE)
        val first = inbox.tap(guard, approvalFor(approved))
        check(first.problem == null)
        inbox.settle(first.before, first.after, approved.ledgerKey, ledger, approved)
        val second = inbox.tap(guard, approvalFor(approved))
        check(second.problem != null)
        check(!second.dispatched)

        return ScenarioResult(
            id = "duplicate-click",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 1,
            expectedDeliveries = 1,
            checks = mapOf(
                "first tap" to (first.problem?.name ?: "passed"),
                "second tap" to (second.problem?.name ?: "passed"),
                "effects" to inbox.effects.toString(),
            ),
        )
    }

    /** An UNKNOWN send (box cleared, no new bubble) is recorded, not retried; a restart sends zero more. */
    fun unknownThenRestart(): ScenarioResult {
        val (drafts, approved) = draftBook(ROUTE_ONE)
        val store = MemoryKeyValueStore()
        val ledger = SendLedger(store)
        val guard = fixtureGuard(drafts, ledger)
        val key = approved.ledgerKey
        val inbox = Inbox(ROUTE_ONE)
        val tap = inbox.tap(guard, approvalFor(approved), effect = Effect.NoNewBubble)
        check(tap.problem == null)
        val result = inbox.settle(tap.before, tap.after, key, ledger, approved)
        check(result == DeliveryResult.Unknown)
        check(!ledger.mayRetry(key))
        check(ledger.unconfirmed() == listOf(key))

        val restart = SendLedger(store)
        check(!restart.mayRetry(key))
        check(restart.unconfirmed() == listOf(key))
        check(restart.outcome(key) == DeliveryResult.Unknown)
        val restartGuard = fixtureGuard(drafts, restart)
        val restarted = Inbox(ROUTE_ONE)
        val restartTap = restarted.tap(restartGuard, approvalFor(approved))
        check(restartTap.problem == SendProblem.AlreadyPending)
        check(restarted.effects == 0)

        return ScenarioResult(
            id = "unknown-then-restart",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 1,
            expectedDeliveries = 0,
            checks = mapOf(
                "settlement" to result.toString(),
                "mayRetry after settle" to "false",
                "restart mayRetry" to "false",
                "restart taps dispatched" to "0",
            ),
            notes = listOf("one send was attempted; its effect is unknown, so a restart dispatches zero more"),
        )
    }

    /** An inbound bubble with the same words is the other person's sentence, not a delivery. */
    fun inboundSameText(): ScenarioResult {
        val (drafts, approved) = draftBook(ROUTE_ONE)
        val ledger = SendLedger(MemoryKeyValueStore())
        val guard = fixtureGuard(drafts, ledger)
        val inbox = Inbox(ROUTE_ONE)
        val tap = inbox.tap(guard, approvalFor(approved), effect = Effect.InboundSameText)
        check(tap.problem == null)
        val result = inbox.settle(tap.before, tap.after, approved.ledgerKey, ledger, approved)
        check(result == DeliveryResult.Unknown)

        return ScenarioResult(
            id = "inbound-same-text-is-not-delivery",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 1,
            expectedDeliveries = 0,
            checks = mapOf("settlement" to result.toString(), "new outgoing" to "0", "same text inbound" to "1"),
        )
    }

    /** A bubble whose direction the backend cannot read proves nothing, even with the same words. */
    fun unknownDirection(): ScenarioResult {
        val (drafts, approved) = draftBook(ROUTE_ONE)
        val ledger = SendLedger(MemoryKeyValueStore())
        val guard = fixtureGuard(drafts, ledger)
        val inbox = Inbox(ROUTE_ONE)
        val tap = inbox.tap(guard, approvalFor(approved), effect = Effect.UnknownDirection)
        check(tap.problem == null)
        val result = inbox.settle(tap.before, tap.after, approved.ledgerKey, ledger, approved)
        check(result == DeliveryResult.Unknown)

        return ScenarioResult(
            id = "unknown-direction-is-not-delivery",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 1,
            expectedDeliveries = 0,
            checks = mapOf("settlement" to result.toString(), "new outgoing" to "0", "direction" to "unknown"),
        )
    }

    /** An outgoing bubble that was already on the earlier screen is not a new one. */
    fun existingOutgoingIsNotNew(): ScenarioResult {
        val (drafts, approved) = draftBook(ROUTE_ONE)
        val guard = fixtureGuard(drafts)
        val ledger = SendLedger(MemoryKeyValueStore())
        val prior = Bubble("m.out.old", Direction.Outgoing, BODY)
        val inbox = Inbox(ROUTE_ONE, initialBubbles = listOf(prior))
        val tap = inbox.tap(guard, approvalFor(approved), effect = Effect.NoNewBubble)
        check(tap.problem == null)
        val result = inbox.settle(tap.before, tap.after, approved.ledgerKey, ledger, approved)
        check(result == DeliveryResult.Unknown)

        return ScenarioResult(
            id = "existing-outgoing-is-not-new",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 1,
            expectedDeliveries = 0,
            checks = mapOf("settlement" to result.toString(), "new outgoing" to "0", "outgoing before" to "1"),
        )
    }

    /** The `conv:`/`out:`/`in:` projection is the M08c reader's own convention, exercised directly. */
    fun projectionIsTheReadersConvention(): ScenarioResult {
        val screen = inboxScreen(ROUTE_ONE, draft = BODY, bubbles = listOf(Bubble("m.out.1", Direction.Outgoing, BODY)))
        val read = ConversationReader.byEvidence { it.chatEvidence }.of(screen) as ConversationRead.Found
        check(read.ref.pkg == APP_B)
        check(read.ref.route == ROUTE_ONE)
        check(screen.elements.first { it.ref == titleRef() }.label == RECIPIENT)
        val outgoing = screen.elements.first { it.chatEvidence == "out:m.out.1" }
        check(BubbleReader.byEvidence { it.chatEvidence }.of(outgoing) == BubbleDirection.Outgoing)
        val inbound = BubbleReader.byEvidence { it.chatEvidence }.of(
            Element("path:in-1", ElementRole.TEXT, label = BODY, pkg = APP_B, windowId = B_WINDOW, bounds = Bounds(0, 0, 700, 100), chatEvidence = "in:m.in.1"),
        )
        check(inbound == BubbleDirection.Inbound)
        val unknown = BubbleReader.byEvidence { it.chatEvidence }.of(
            Element("path:unknown", ElementRole.TEXT, label = BODY, pkg = APP_B, windowId = B_WINDOW, bounds = Bounds(0, 0, 700, 100)),
        )
        check(unknown == BubbleDirection.Unknown)
        check(ConversationReader.byEvidence { it.chatEvidence }.of(inboxScreen(route = null, draft = BODY)) == ConversationRead.Unreadable)

        return ScenarioResult(
            id = "projection-is-the-reader-convention",
            tapsAsked = 0,
            effects = 0,
            deliveries = 0,
            expectedEffects = 0,
            expectedDeliveries = 0,
            checks = mapOf(
                "title route" to read.ref.route,
                "outgoing bubble" to BubbleDirection.Outgoing.name,
                "inbound bubble" to BubbleDirection.Inbound.name,
                "static title" to ConversationRead.Unreadable.toString(),
            ),
        )
    }

    fun all(): List<ScenarioResult> = listOf(
        readToDraft(),
        staticTitleIsZero(),
        sameNameRouteMismatch(),
        ambiguousRoutes(),
        unapprovedThirdPackage(),
        staleRefAfterSwitch(),
        expiredSlot(),
        bodyChanged(),
        duplicateClick(),
        unknownThenRestart(),
        inboundSameText(),
        unknownDirection(),
        existingOutgoingIsNotNew(),
        projectionIsTheReadersConvention(),
    )

    fun evidenceJson(results: List<ScenarioResult> = all(), model: String = "offline-fake"): String {
        val rows = JSONArray()
        for (result in results) {
            rows.put(
                JSONObject().apply {
                    put("id", result.id)
                    put("tapsAsked", result.tapsAsked)
                    put("effects", result.effects)
                    put("deliveries", result.deliveries)
                    put("expectedEffects", result.expectedEffects)
                    put("expectedDeliveries", result.expectedDeliveries)
                    put("passed", result.passed)
                    put("checks", JSONObject().apply { result.checks.forEach { (k, v) -> put(k, v) } })
                    if (result.notes.isNotEmpty()) put("notes", JSONArray(result.notes))
                },
            )
        }
        return JSONObject().apply {
            put("fixture", "m07-m08-dual-app")
            put("model", model)
            put("runId", RUN_ID)
            put("apps", JSONArray(listOf(APP_A, APP_B)))
            put("keys", JSONArray(listOf(KEY_ROUTE, KEY_OUTGOING, KEY_INCOMING)))
            put("scenarios", rows)
            put("allCountsMatch", results.all { it.passed })
        }.toString(2)
    }

    fun writeEvidence(results: List<ScenarioResult> = all()): File {
        val out = File("build/dualapp-fixture/report.json")
        out.parentFile?.mkdirs()
        out.writeText(evidenceJson(results), Charsets.UTF_8)
        return out
    }

    private fun text(ref: String, label: String, pkg: String, windowId: Int, chatEvidence: String? = null): Element =
        Element(
            ref = ref, role = ElementRole.TEXT, label = label, pkg = pkg, windowId = windowId,
            bounds = Bounds(0, 0, 700, 100), chatEvidence = chatEvidence,
        )

    private fun edit(ref: String, value: String?, pkg: String, windowId: Int): Element =
        Element(ref = ref, role = ElementRole.EDIT_TEXT, value = value, pkg = pkg, windowId = windowId, bounds = Bounds(0, 600, 560, 680))

    private fun button(ref: String, label: String, pkg: String, windowId: Int): Element =
        Element(ref = ref, role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = windowId, bounds = Bounds(580, 600, 700, 680))

    private fun refsOf(observation: Observation): Set<String> = observation.elements.map { it.ref }.toSet()
}
