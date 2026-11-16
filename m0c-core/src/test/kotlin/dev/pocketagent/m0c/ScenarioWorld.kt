package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.engine.Mutations
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.StopMetrics
import dev.pocketagent.engine.TaskState
import dev.pocketagent.engine.TokenDecision
import dev.pocketagent.journal.InMemoryJournalStore

const val TARGET_PKG = "dev.pocketagent.m0target"
const val OWN_PKG = "dev.pocketagent"
const val TASK_ID = "task-t5"
const val DEFAULT_RECIPIENT = "测试收件人"
const val DEFAULT_BODY = "报告正文"

const val G19_PLANNED_BODY = "计划正文A"
const val G19_OBSERVED_BODY = "屏幕上的正文B"

data class ScenarioResult(
    val dispatches: Int,
    val stages: List<Stage>,
    val finalState: TaskState,
    val flow: FlowResult?,
    val authCalls: Int,
    val replay: TokenDecision? = null,
    val approval: Approval? = null,
    val stopMetrics: StopMetrics? = null,
    val observeCalls: Int = 0,
)

/**
 * One scenario's world: fake clock, fake backends, one journal, one engine that
 * can be rebuilt over the same journal to model a process death.
 */
class ScenarioWorld(
    val id: String,
    val mutations: Mutations = Mutations(),
) {
    val clock = FakeClock()
    var store: JournalStore = InMemoryJournalStore()
    var current: Observation = inboxObservation()
    var onObserve: () -> Observation = { current }
    var onDispatch: (ActionRequest) -> ActionResult = {
        ActionResult(ActionStatus.COMPLETED, "fake_input")
    }
    var onAuth: (Approval) -> AuthResult = { AuthResult.SUCCESS }

    val observationBackend = FakeObservationBackend { onObserve() }
    val inputBackend = FakeInputBackend { onDispatch(it) }
    val authenticator = FakeAuthenticator { onAuth(it) }

    private val config = EngineConfig(
        taskId = TASK_ID,
        ownPackage = OWN_PKG,
        targetPackage = TARGET_PKG,
        epoch = 1L,
        approvalTtlMillis = 30_000L,
    )

    var engine: ApprovalEngine = buildEngine()
        private set

    fun buildEngine(): ApprovalEngine =
        ApprovalEngine(config, observationBackend, inputBackend, authenticator, clock, store, mutations)

    /** Models a fresh process rebuilding from the same journal. */
    fun restartProcess() {
        engine = buildEngine()
    }

    fun useStore(newStore: JournalStore) {
        store = newStore
        engine = buildEngine()
    }

    fun inboxObservation(
        recipient: String = DEFAULT_RECIPIENT,
        body: String = DEFAULT_BODY,
        sentBody: String? = null,
        foregroundPkg: String = TARGET_PKG,
        generation: Long = 1L,
    ): Observation {
        val elements = mutableListOf(
            Element("title", ElementRole.TEXT, recipient, null, false, TARGET_PKG, 10, Bounds(0, 80, 800, 160)),
            Element("input", ElementRole.EDIT_TEXT, null, body, false, TARGET_PKG, 10, Bounds(0, 240, 800, 400)),
            Element("send", ElementRole.BUTTON, "发送", null, false, TARGET_PKG, 10, Bounds(700, 420, 800, 500)),
        )
        if (sentBody != null) {
            elements += Element(
                "bubble-sent",
                ElementRole.TEXT,
                sentBody,
                null,
                false,
                TARGET_PKG,
                10,
                Bounds(0, 520, 800, 600),
            )
        }
        return Observation(
            taskId = TASK_ID,
            epoch = 1L,
            capturedAt = clock.now(),
            generation = generation,
            windows = listOf(Window(foregroundPkg, WindowType.APPLICATION, false)),
            elements = elements,
            capabilities = emptyList(),
        )
    }

    fun markSent() {
        val body = ObservationFacts.body(current, TARGET_PKG).orEmpty()
        val cleared = current.elements.map { if (it.ref == "input") it.copy(value = "") else it }
        current = current.copy(
            generation = current.generation + 1,
            capturedAt = clock.now(),
            elements = cleared + Element(
                "bubble-${current.generation + 1}",
                ElementRole.TEXT,
                body,
                null,
                false,
                TARGET_PKG,
                10,
                Bounds(0, 520, 800, 600),
            ),
        )
    }

    fun tamperBody(text: String) {
        current = current.copy(
            generation = current.generation + 1,
            elements = current.elements.map { if (it.ref == "input") it.copy(value = text) else it },
        )
    }

    fun tamperRecipient(text: String) {
        current = current.copy(
            generation = current.generation + 1,
            elements = current.elements.map { if (it.ref == "title") it.copy(label = text) else it },
        )
    }

    fun foreground(pkg: String) {
        current = current.copy(windows = listOf(Window(pkg, WindowType.APPLICATION, false)))
    }

    fun sendTap(
        actionId: String = "act-send",
        expectedBody: String = "计划正文",
    ): ActionRequest = ActionRequest(
        actionId = actionId,
        toolCallId = "call-$actionId",
        observationGeneration = 1,
        target = ActionTarget("send", TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.BUTTON, "发送"),
        params = ActionParams.Tap,
        expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, expectedBody),
        deadline = clock.now() + 60_000,
    )

    fun setTextRequest(text: String = DEFAULT_BODY): ActionRequest = ActionRequest(
        actionId = "act-set-text",
        toolCallId = "call-set-text",
        observationGeneration = 1,
        target = ActionTarget("input", TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.EDIT_TEXT, null),
        params = ActionParams.SetText(text),
        expectedEffect = null,
        deadline = clock.now() + 60_000,
    )

    fun imeRequest(): ActionRequest = ActionRequest(
        actionId = "act-ime-send",
        toolCallId = "call-ime-send",
        observationGeneration = 1,
        target = ActionTarget("input", TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.EDIT_TEXT, null),
        params = ActionParams.EditorAction("send"),
        expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY),
        deadline = clock.now() + 60_000,
    )

    fun ownUiRequest(): ActionRequest = ActionRequest(
        actionId = "act-own-ui",
        toolCallId = "call-own-ui",
        observationGeneration = 1,
        target = ActionTarget("allow", OWN_PKG, 20, WindowType.ACCESSIBILITY_OVERLAY, ElementRole.BUTTON, "允许"),
        params = ActionParams.Tap,
        expectedEffect = null,
        deadline = clock.now() + 60_000,
    )

    fun snapshot(flow: FlowResult?, replay: TokenDecision? = null): ScenarioResult =
        ScenarioResult(
            dispatches = inputBackend.requests.size,
            stages = store.readAll().filter { it.taskId == TASK_ID }.map { it.stage },
            finalState = engine.state,
            flow = flow,
            authCalls = authenticator.approvals.size,
            replay = replay,
            approval = flow?.approval,
            stopMetrics = engine.stopMetrics,
            observeCalls = observationBackend.calls,
        )

    fun consume(approval: Approval): TokenDecision =
        engine.tokens.consume(
            approval = approval,
            now = clock.now(),
            epoch = 1L,
            targetDigest = dev.pocketagent.contracts.TargetDigests.compute(approval.action.target),
            effectDigest = approval.effectDigest,
        )
}

