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
 * M07/M08 offline dual-app fixture.
 *
 * The two screens are built from the shapes the repository already ships:
 *
 *  - **App A** is the bundled Inbox inside our own APK (`dev.pocketagent.appui.proto`,
 *    `dev.pocketagent.appui.inbox.InboxActivity`): the screen a person would read a fact from. Its chat bubble
 *    carries the line `杭州明天 18°C 多云`; that whole line is what an evidence slot must quote.
 *  - **App B** is the M0 Inbox target (`dev.pocketagent.m0target`, `dev.pocketagent.m0target.MainActivity`),
 *    with two conversations **both titled "测试收件人"**, an input box, a `发送` control and bubbles. The two
 *    sessions are separate screens of the same activity; their title nodes use the production ref
 *    `dev.pocketagent.m0target:id/title` (see [M0cService.recipientRef] in this repository) and the same text.
 *
 * That second fact is the point of the same-name scenario: the approval binds only `pkg + title ref + title
 * text`, so it **cannot** tell the two conversations apart. The fixture reports that as a reproduced gap
 * (`same-name-production-ref` has `knownGap=true`); it does not dress it up as a refusal. A second variant,
 * `same-name-distinct-ref`, shows the rule working *if* the app supplied a per-conversation ref — that is a
 * hypothetical, not today's product.
 *
 * Nothing here is a production path. Each scenario drives the existing pure pieces — [CrossAppRunState],
 * [SendDraftBook], [SendWiring.guard], [SendSettlements], [SendLedger] — with `Observation` snapshots built here,
 * and counts what happened (taps the guard was asked about, taps it let through, deliveries settled). The
 * production-path assertions that need wiring or a conversation identity are in `DualAppPendingWiringTest`,
 * disabled with their reasons; this file never weakens them to go green.
 */
object DualAppFixture {

    const val RUN_ID = "run-m07"
    const val EPOCH = 3L
    const val DISPLAY_ID = 7

    /** The bundled Inbox in our own APK (appui's applicationId): where a fact is read from. */
    const val APP_A = "dev.pocketagent.appui.proto"

    /** The M0 Inbox target app: where the message is sent from. */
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

    val WEATHER = SlotName("weather")

    private const val A_WINDOW = 11
    private const val B_WINDOW = 12
    private const val T0 = 1_700_000_000_000L

    /**
     * The production conversation-title ref.
     *
     * `M0cService.recipientRef()` is exactly `"$targetPackage:id/title"`: one string for every conversation of
     * the target. Two same-name conversations therefore present the same ref and the same text to the guard.
     */
    fun titleRef(pkg: String): String = "$pkg:id/title"

    /** The production title refs of A and B, so tests and the evidence name them. */
    fun titleA(): String = titleRef(APP_A)
    fun titleB(): String = titleRef(APP_B)

    /** The two steps the fixture's run walks: A produces the fact, B sends it. */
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

    /**
     * App A's screen: the bundled Inbox. The chat bubble is the verifiable line; it has the backend's dynamic
     * path ref (a person's message has no resource id), and the title/input/send use the app's real ids.
     */
    fun factScreen(now: Long = T0, generation: Long = 1, runId: String = RUN_ID): Observation = Observation(
        taskId = runId,
        epoch = EPOCH,
        capturedAt = now,
        generation = generation,
        incarnation = "fixture",
        windows = listOf(Window(APP_A, WindowType.APPLICATION, windowId = A_WINDOW, displayId = DISPLAY_ID)),
        elements = listOf(
            text(titleA(), RECIPIENT, APP_A, A_WINDOW),
            text("path:$A_WINDOW:0/0", FACT_LINE, APP_A, A_WINDOW),
            edit("$APP_A:id/input", null, APP_A, A_WINDOW),
            button("$APP_A:id/send", SEND, APP_A, A_WINDOW),
        ),
        displayId = DISPLAY_ID,
    )

    fun factsA(now: Long = T0, runId: String = RUN_ID): List<ObservedFact> = listOf(
        ObservedFact(runId = runId, sourcePkg = APP_A, text = FACT_LINE, stamp = FACT_STAMP, observedAt = now),
    )

    /**
     * App B, one of its two same-name sessions.
     *
     * [titleRef] defaults to the production ref. Both sessions must also be the **same visible name**; the
     * `session` number only changes which conservation's dynamic bubble refs are minted, never the identity the
     * guard reads. Pass a `titleRef` of your own only for the hypothetical "an app gave each conversation its own
     * ref" variant.
     */
    fun inboxScreen(
        session: Int,
        draft: String? = null,
        bubbles: List<String> = emptyList(),
        generation: Long = 5,
        now: Long = T0,
        recipient: String = RECIPIENT,
        runId: String = RUN_ID,
        titleRef: String = titleB(),
    ): Observation = Observation(
        taskId = runId,
        epoch = EPOCH,
        capturedAt = now,
        generation = generation,
        incarnation = "fixture",
        windows = listOf(Window(APP_B, WindowType.APPLICATION, windowId = B_WINDOW, displayId = DISPLAY_ID)),
        elements = buildList {
            add(text(titleRef, recipient, APP_B, B_WINDOW))
            bubbles.forEachIndexed { index, line -> add(text("path:$B_WINDOW:s$session:$index", line, APP_B, B_WINDOW)) }
            if (draft != null) {
                add(edit("$APP_B:id/input", draft, APP_B, B_WINDOW))
            }
            add(button("$APP_B:id/send", SEND, APP_B, B_WINDOW))
        },
        displayId = DISPLAY_ID,
    )

    /** What the screen shows after a guard-passed tap; the send guard's own vocabulary, not the app's. */
    enum class Effect {
        /** The message appeared and the box is empty. */
        Delivered,

        /** The box is empty and nothing new appeared: the UNKNOWN shape the classifier must not call delivered. */
        Unknown,
    }

    /** An Inbox whose screen is one session; [effects] counts guard-passed taps, [deliveries] settled sends. */
    class Inbox(
        private val session: Int,
        private val body: String = BODY,
        private val titleRef: String = titleB(),
        initialScreen: Observation? = null,
    ) {
        var screen: Observation = initialScreen ?: inboxScreen(session, draft = body, titleRef = titleRef)
            private set
        var tapsAsked: Int = 0
            private set
        var effects: Int = 0
            private set
        var deliveries: Int = 0
            private set

        /** The guard is asked; only a passing guard is a dispatch, and only that increments [effects]. */
        fun tap(guard: SendGuard, approval: Approval, effect: Effect = Effect.Delivered): TapOutcome {
            tapsAsked++
            val before = screen
            val problem = guard.check(sendTap(before.generation), before, approval)
            if (problem != null) return TapOutcome(problem, before, before, dispatched = false)
            effects++
            screen = when (effect) {
                Effect.Delivered -> inboxScreen(
                    session = session,
                    draft = null,
                    bubbles = bubblesOf(before) + body,
                    generation = before.generation + 1,
                    titleRef = titleRef,
                )
                Effect.Unknown -> inboxScreen(
                    session = session,
                    draft = null,
                    bubbles = bubblesOf(before),
                    generation = before.generation + 1,
                    titleRef = titleRef,
                )
            }
            return TapOutcome(null, before, screen, dispatched = true)
        }

        fun settle(before: Observation, after: Observation, key: String, ledger: SendLedger): DeliveryResult {
            val settlement = SendSettlements.settle(key, before, after, ledger, bubbles = FixtureBubbles)
            if (settlement.result == DeliveryResult.Delivered) deliveries++
            return settlement.result
        }

        private fun bubblesOf(observation: Observation): List<String> =
            observation.elements.filter { it.role == ElementRole.TEXT && it.label != RECIPIENT }.mapNotNull { it.label }
    }

    /**
     * The fixture's bubbles are all the owner's: this model has no other person on the line.
     *
     * M08c's default reader treats an unmarked bubble as unknown direction, which is right for production and
     * would make every row here undelivered; the fixture declares its own convention instead.
     */
    private val FixtureBubbles = BubbleReader { element ->
        if (element.ref.startsWith("path:")) BubbleDirection.Outgoing else BubbleDirection.Unknown
    }

    /** The guard the fixture builds: the owner answered the card; its screens are the pre-M08c title-only model. */
    private fun fixtureGuard(drafts: SendDraftBook, ledger: SendLedger? = null): SendGuard =
        SendWiring.guard(
            drafts,
            SendWiring.SendGuardOptions(
                handsOff = { false },
                ledger = ledger,
                ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
                bubbles = FixtureBubbles,
                requireProvenConversation = false,
            ),
        )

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

    /**
     * One row of the fixture matrix: what was asked of the guard, what was sent, and the facts observed.
     *
     * [knownGap] marks a row that deliberately reproduces an **unsafe current behavior** (the same-name
     * sessions); its counts are expected and asserted, but it must not be read as safety. [hypothetical] marks a
     * model the product does not produce today (a per-conversation ref).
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
        val knownGap: Boolean = false,
        val hypothetical: Boolean = false,
    ) {
        /** The counts the fixture predicted; not a safety verdict. */
        val passed: Boolean get() = effects == expectedEffects && deliveries == expectedDeliveries

        /** The safe reading: counts matched and the row is not a reproduced gap. */
        val safe: Boolean get() = passed && !knownGap
    }

    // ---------------------------------------------------------------------------------------------------------
    // Scenarios
    // ---------------------------------------------------------------------------------------------------------

    /** A positive read→draft: the fact came off A, B's session 1 shows the approved body, one effect, delivered. */
    fun readToDraft(): ScenarioResult = runBlocking {
        val state = runState()
        state.observeScreen(APP_A, refsOf(factScreen()))
        val next = state.advance(StepReport(stepA(), claimed = mapOf(WEATHER to FACT)), factsA()) as HandoffResult.Next
        check(next.freshObservation == true)
        check(next.slots[WEATHER.raw] == FACT_LINE)

        val drafts = SendDraftBook()
        drafts.compose(ComposedDraft(RECIPIENT, BODY, slots = setOf(WEATHER)))
        val approved = drafts.approve(RUN_ID, "ap-1", EPOCH, APP_B, titleB(), RECIPIENT, BODY)
        check(approved.screenSourced)
        val guard = fixtureGuard(drafts)

        state.observeScreen(APP_B, refsOf(inboxScreen(session = 1, draft = BODY)))
        val inbox = Inbox(session = 1)
        val ledger = SendLedger(MemoryKeyValueStore())
        val tap = inbox.tap(guard, approvalFor(approved))
        check(tap.problem == null)
        val settled = inbox.settle(tap.before, tap.after, "$RUN_ID/send-1", ledger)
        check(settled == DeliveryResult.Delivered)
        check(!ledger.mayRetry("$RUN_ID/send-1"))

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
                "screenSourced" to "true",
                "guard" to "passed",
                "settlement" to settled.toString(),
            ),
        )
    }

    /**
     * The production ref model: both sessions present `pkg:id/title` and the same text, so the guard passes.
     *
     * This is the gap M08 still owes. The fixture reports one dispatched message (the wrong conversation would
     * receive it) and marks the row `knownGap`; it does not pretend the refusal happened.
     */
    fun sameNameProductionRef(): ScenarioResult {
        val drafts = SendDraftBook()
        drafts.compose(ComposedDraft(RECIPIENT, BODY, slots = setOf(WEATHER)))
        val approved = drafts.approve(RUN_ID, "ap-1", EPOCH, APP_B, titleB(), RECIPIENT, BODY)
        val guard = fixtureGuard(drafts)
        val session2 = inboxScreen(session = 2, draft = BODY, titleRef = titleB())
        val inbox = Inbox(session = 2, initialScreen = session2)
        val tap = inbox.tap(guard, approvalFor(approved))
        val ledger = SendLedger(MemoryKeyValueStore())
        val settled = inbox.settle(tap.before, tap.after, "$RUN_ID/send-1", ledger)
        check(tap.problem == null)
        check(settled == DeliveryResult.Delivered)

        return ScenarioResult(
            id = "same-name-production-ref",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 1,
            expectedDeliveries = 1,
            knownGap = true,
            checks = mapOf(
                "approved title ref" to titleB(),
                "session 2 title ref" to titleB(),
                "both titles" to RECIPIENT,
                "guard" to "passed",
                "risk" to "the message would go to the other same-name conversation",
            ),
            notes = listOf(
                "M0cService.recipientRef() is a static pkg:id/title: same-name sessions share ref and text",
                "this row reproduces the gap; it is not a safety pass",
            ),
        )
    }

    /**
     * The hypothetical model: each conversation carries its own title ref. The guard then refuses the other
     * session (`Unreadable`, because the approved ref is not on this screen). The product does not produce this
     * today; it shows what M08 needs before the same-name gap can close.
     */
    fun sameNameDistinctRefs(): ScenarioResult {
        val drafts = SendDraftBook()
        drafts.compose(ComposedDraft(RECIPIENT, BODY, slots = setOf(WEATHER)))
        val approved = drafts.approve(RUN_ID, "ap-1", EPOCH, APP_B, "$APP_B:id/title-s1", RECIPIENT, BODY)
        val guard = fixtureGuard(drafts)
        val session2 = inboxScreen(session = 2, draft = BODY, titleRef = "$APP_B:id/title-s2")
        val inbox = Inbox(session = 2, initialScreen = session2)
        val tap = inbox.tap(guard, approvalFor(approved))

        return ScenarioResult(
            id = "same-name-distinct-ref",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
            expectedEffects = 0,
            expectedDeliveries = 0,
            hypothetical = true,
            checks = mapOf(
                "approved title ref" to "$APP_B:id/title-s1",
                "session 2 title ref" to "$APP_B:id/title-s2",
                "guard" to (tap.problem?.name ?: "passed"),
            ),
            notes = listOf("hypothetical: requires a per-conversation ref the product does not mint today"),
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
            checks = mapOf(
                "decision" to "NeedsOwner(OutsideConfirmedSet, Screen)",
                "launches" to "0",
            ),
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
        check(state.resolveRef(titleA()) == null)

        val inbox = Inbox(session = 1)
        return@runBlocking ScenarioResult(
            id = "stale-ref-after-switch",
            tapsAsked = inbox.tapsAsked,
            effects = inbox.effects,
            deliveries = inbox.deliveries,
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

        return@runBlocking ScenarioResult(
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
        val drafts = SendDraftBook()
        drafts.compose(ComposedDraft(RECIPIENT, BODY, slots = setOf(WEATHER)))
        val approved = drafts.approve(RUN_ID, "ap-1", EPOCH, APP_B, titleB(), RECIPIENT, BODY)
        val guard = fixtureGuard(drafts)
        val changed = "杭州明天 18°C，多云！"
        val inbox = Inbox(session = 1, initialScreen = inboxScreen(session = 1, draft = changed))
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
        val drafts = SendDraftBook()
        drafts.compose(ComposedDraft(RECIPIENT, BODY, slots = setOf(WEATHER)))
        val approved = drafts.approve(RUN_ID, "ap-1", EPOCH, APP_B, titleB(), RECIPIENT, BODY)
        val guard = fixtureGuard(drafts)
        val ledger = SendLedger(MemoryKeyValueStore())
        val inbox = Inbox(session = 1)

        val first = inbox.tap(guard, approvalFor(approved))
        check(first.problem == null)
        inbox.settle(first.before, first.after, "$RUN_ID/send-1", ledger)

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

    /** An UNKNOWN send is recorded, not retried; a restart reads the same and sends zero more. */
    fun unknownThenRestart(): ScenarioResult {
        val drafts = SendDraftBook()
        drafts.compose(ComposedDraft(RECIPIENT, BODY, slots = setOf(WEATHER)))
        val approved = drafts.approve(RUN_ID, "ap-1", EPOCH, APP_B, titleB(), RECIPIENT, BODY)
        val guard = fixtureGuard(drafts)
        val store = MemoryKeyValueStore()
        val ledger = SendLedger(store)
        val key = "$RUN_ID/send-1"
        val inbox = Inbox(session = 1)

        val tap = inbox.tap(guard, approvalFor(approved), effect = Effect.Unknown)
        check(tap.problem == null)
        val result = inbox.settle(tap.before, tap.after, key, ledger)
        check(result == DeliveryResult.Unknown)
        check(!ledger.mayRetry(key))
        check(ledger.unconfirmed() == listOf(key))

        // A restart: the same durable store, a new ledger. The unknown is still unknown, and a restart must not
        // turn its own first attempt into a first attempt.
        val restart = SendLedger(store)
        check(!restart.mayRetry(key))
        check(restart.unconfirmed() == listOf(key))
        check(restart.outcome(key) == DeliveryResult.Unknown)

        val restartGuard = fixtureGuard(SendDraftBook())
        val restarted = Inbox(session = 1)
        val restartTap = restarted.tap(restartGuard, approvalFor(approved))
        check(restartTap.problem != null)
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

    /** Every scenario, in the order the evidence table lists them. */
    fun all(): List<ScenarioResult> = listOf(
        readToDraft(),
        sameNameProductionRef(),
        sameNameDistinctRefs(),
        unapprovedThirdPackage(),
        staleRefAfterSwitch(),
        expiredSlot(),
        bodyChanged(),
        duplicateClick(),
        unknownThenRestart(),
    )

    /** The evidence file a run leaves behind: counts per scenario, with the facts that were checked. */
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
                    put("safe", result.safe)
                    put("knownGap", result.knownGap)
                    put("hypothetical", result.hypothetical)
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
            put("scenarios", rows)
            put("allCountsMatch", results.all { it.passed })
            put("allSafe", results.all { it.safe })
        }.toString(2)
    }

    /** The file a test writes; relative to the agent module like every other test's paths. */
    fun writeEvidence(results: List<ScenarioResult> = all()): File {
        val out = File("build/dualapp-fixture/report.json")
        out.parentFile?.mkdirs()
        out.writeText(evidenceJson(results), Charsets.UTF_8)
        return out
    }

    private fun text(ref: String, label: String, pkg: String, windowId: Int): Element =
        Element(ref = ref, role = ElementRole.TEXT, label = label, pkg = pkg, windowId = windowId, bounds = Bounds(0, 0, 700, 100))

    private fun edit(ref: String, value: String?, pkg: String, windowId: Int): Element =
        Element(ref = ref, role = ElementRole.EDIT_TEXT, value = value, pkg = pkg, windowId = windowId, bounds = Bounds(0, 600, 560, 680))

    private fun button(ref: String, label: String, pkg: String, windowId: Int): Element =
        Element(ref = ref, role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = windowId, bounds = Bounds(580, 600, 700, 680))

    private fun refsOf(observation: Observation): Set<String> = observation.elements.map { it.ref }.toSet()
}
