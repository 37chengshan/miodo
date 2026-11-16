package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend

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
) : InputPreparation {
    override val description: String = "fake:${request.actionId}"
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
    var onPrepare: ((ActionRequest) -> Unit)? = null
    var prepareFailure: ((ActionRequest) -> ActionResult?)? = null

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
        prepareFailure?.invoke(request)?.let { failure ->
            return InputPreparationResult.Failed(failure)
        }
        prepared += request
        return InputPreparationResult.Ready(FakePreparation(request, sensitive))
    }

    override fun commit(
        preparation: InputPreparation,
        policy: InputPolicy,
        guard: () -> Boolean,
    ): ActionResult {
        val fake = preparation as FakePreparation
        if (!guard()) {
            disallowedEnqueues++
            return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_at_commit")
        }
        requests += fake.request
        if (fake.sensitive) {
            physicalInjections++
            if (policy.allowReinjectOnMissingAck) {
                physicalInjections++
            }
        }
        return behavior(fake.request)
    }
}

class FakeObservationBackend(
    var behavior: () -> Observation,
) : ObservationBackend {
    var calls: Int = 0

    override fun observe(taskId: String, epoch: Long): Observation {
        calls++
        return behavior()
    }
}

class SimulatedCrash(message: String) : RuntimeException(message)
