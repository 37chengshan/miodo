package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend

class FakeClock(var current: Long = 1_000_000L) : Clock {
    override fun now(): Long = current
    fun advance(millis: Long) {
        current += millis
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
        ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "fake")
    },
) : InputBackend {
    val requests = mutableListOf<ActionRequest>()

    override fun dispatch(request: ActionRequest): ActionResult {
        requests += request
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
