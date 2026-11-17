package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FakeClock(
    var wall: Long = 1_000_000L,
    var elapsed: Long = 500_000L,
) : Clock {
    override fun now(): Long = wall
    override fun elapsedRealtime(): Long = elapsed

    fun advance(millis: Long) {
        wall += millis
        elapsed += millis
    }

    fun advanceElapsed(millis: Long) {
        elapsed += millis
    }
}

class FakeAuthenticator(
    var behavior: (Approval) -> AuthResult = { AuthResult.SUCCESS },
) : Authenticator {
    val approvals = mutableListOf<Approval>()

    override fun requestAuth(approval: Approval): AuthResult {
        approvals += approval
        return behavior(approval)
    }
}

data class FakePreparation(
    val request: ActionRequest,
    val sensitive: Boolean,
    val boundToFinal: Boolean = false,
) : InputPreparation {
    override val description: String = "fake:${request.actionId}"
}

class FakeInputCommit(
    private val awaitGate: CountDownLatch?,
    private val awaiting: CountDownLatch?,
    private val result: () -> ActionResult,
) : InputCommit {
    override fun awaitResult(): ActionResult {
        awaiting?.countDown()
        awaitGate?.await(10, TimeUnit.SECONDS)
        return result()
    }
}

class FakeInputBackend(
    var behavior: (ActionRequest) -> ActionResult = {
        ActionResult(ActionStatus.COMPLETED, "fake")
    },
) : InputBackend {
    val prepared = mutableListOf<ActionRequest>()
    val requests = mutableListOf<ActionRequest>()
    var physicalInjections: Int = 0
    var disallowedEnqueues: Int = 0
    var wrongControlEvents: Int = 0
    var onPrepare: ((ActionRequest) -> Unit)? = null
    var prepareFailure: ((ActionRequest) -> ActionResult?)? = null
    var onRebind: ((FakePreparation, Observation) -> InputPreparationResult?)? = null
    var onCommit: (() -> Unit)? = null
    var awaitGate: CountDownLatch? = null
    var awaitingLatch: CountDownLatch? = null
    var wrongControlOnCommit: Boolean = false

    override fun prepare(
        request: ActionRequest,
        sensitive: Boolean,
        policy: InputPolicy,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        onPrepare?.invoke(request)
        if (cancelled()) {
            disallowedEnqueues++
            return InputPreparationResult.Failed(ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_commit"))
        }
        prepareFailure?.invoke(request)?.let { return InputPreparationResult.Failed(it) }
        prepared += request
        return InputPreparationResult.Ready(FakePreparation(request, sensitive))
    }

    override fun rebind(
        preparation: InputPreparation,
        finalObservation: Observation,
    ): InputPreparationResult {
        val fake = preparation as FakePreparation
        onRebind?.invoke(fake, finalObservation)?.let { return it }
        return InputPreparationResult.Ready(fake.copy(boundToFinal = true))
    }

    override fun commit(
        preparation: InputPreparation,
        policy: InputPolicy,
        guard: () -> Boolean,
    ): InputCommit {
        val fake = preparation as FakePreparation
        onCommit?.invoke()
        if (!guard()) {
            disallowedEnqueues++
            return FakeInputCommit(null, null) {
                ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_at_commit")
            }
        }
        requests += fake.request
        physicalInjections++
        if (fake.sensitive && policy.allowReinjectOnMissingAck) physicalInjections++
        if (wrongControlOnCommit && !fake.boundToFinal) wrongControlEvents++
        return FakeInputCommit(awaitGate, awaitingLatch) { behavior(fake.request) }
    }
}

class FakeObservationBackend(
    var behavior: () -> Observation,
) : ObservationBackend {
    var calls: Int = 0
    @Volatile
    private var latest: Long = 0L
    @Volatile
    private var latestContent: Long = 0L

    override fun observe(taskId: String, epoch: Long): Observation {
        calls++
        return behavior().also {
            latest = it.generation
            latestContent = it.contentVersion
        }
    }

    override fun latestGeneration(): Long? = latest

    override fun latestContentVersion(): Long? = latestContent
}

class SimulatedCrash(message: String) : RuntimeException(message)
