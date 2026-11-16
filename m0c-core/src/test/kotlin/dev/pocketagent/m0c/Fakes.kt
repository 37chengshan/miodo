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

class FakeInputBackend(
    var behavior: (ActionRequest) -> ActionResult = {
        ActionResult(ActionStatus.COMPLETED, "fake")
    },
) : InputBackend {
    val requests = mutableListOf<ActionRequest>()
    var physicalInjections: Int = 0
    var disallowedEnqueues: Int = 0

    override fun dispatch(
        request: ActionRequest,
        sensitive: Boolean,
        policy: InputPolicy,
        canEnqueue: () -> Boolean,
    ): ActionResult {
        if (!canEnqueue()) {
            disallowedEnqueues++
            return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_enqueue")
        }
        requests += request
        if (sensitive) {
            physicalInjections++
            if (policy.allowReinjectOnMissingAck) {
                // Mutation: model the old double-injection bug.
                physicalInjections++
            }
        }
        return behavior(request)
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
