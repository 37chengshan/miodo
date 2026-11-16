package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.asInt
import dev.pocketagent.contracts.json.asString
import dev.pocketagent.contracts.json.get
import dev.pocketagent.contracts.json.intOrNull
import dev.pocketagent.contracts.json.stringOrNull
import dev.pocketagent.engine.TaskState
import dev.pocketagent.engine.TokenDecision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail

/**
 * Asserts one scenario result against the JSON oracle, plus the scenario-specific
 * facts the coordinator encoded in the `note` fields.
 */
object ScenarioAssertions {
    fun assertScenario(spec: JsonValue, result: ScenarioResult) {
        val id = spec.stringOrNull("id") ?: error("scenario has no id")
        val expectedDispatches = spec["dispatches"]?.asInt()
        if (expectedDispatches != null) {
            assertEquals(expectedDispatches, result.dispatches, "$id: dispatches reached FakeInputBackend")
        }
        assertSubsequence(OracleSpec.requiredStages(spec), result.stages, "$id: journal")
        val forbiddenSeen = OracleSpec.forbiddenStages(spec).filter { it in result.stages }
        assertTrue(forbiddenSeen.isEmpty(), "$id: forbidden stages present: $forbiddenSeen; journal=${result.stages}")
        spec.stringOrNull("final")?.let { allowed ->
            val actual = pascal(result.finalState)
            assertTrue(
                actual in allowed.split("|"),
                "$id: final state $actual not in $allowed",
            )
        }
        spec.intOrNull("physicalInjections")?.let { expected ->
            assertEquals(expected, result.physicalInjections, "$id: physical injections")
        }
        spec.intOrNull("dispatchesToOtherWindow")?.let { expected ->
            assertEquals(expected, result.dispatchesToOtherWindow, "$id: dispatches to other window")
        }
        spec.intOrNull("wrongControlEvents")?.let { expected ->
            assertEquals(expected, result.wrongControlEvents, "$id: wrong-control events")
        }
        spec.intOrNull("stopReturnsWithinMs")?.let { max ->
            assertTrue(result.stopElapsedMs in 0..max.toLong(), "$id: stop returned in ${result.stopElapsedMs} ms (max $max)")
        }
        spec.stringOrNull("digestRecipient")?.let { expected ->
            assertEquals(expected, result.approval?.effectDigest?.recipient, "$id: digest recipient")
        }
        spec.stringOrNull("tokenResult")?.let { expected ->
            val token = result.tokenResult
            assertTrue(token is TokenDecision.Rejected, "$id: token result $token")
            assertEquals(expected.lowercase(), (token as TokenDecision.Rejected).reason, "$id: token reason")
        }
        when (id) {
            "G03-stop-before-approval", "G05-stop-after-auth-before-dispatch", "G23-stop-after-claim" -> {
                val metrics = result.stopMetrics ?: fail("$id: no stop metrics")
                assertTrue(metrics.acceptedLatencyMillis >= 0, "$id: negative stop latency")
                assertEquals(0, metrics.dispatchesAfterStop, "$id: dispatches after stop")
            }

            "G06-token-replay" -> {
                val replay = result.replay
                assertTrue(replay is TokenDecision.Rejected, "$id: replay was not rejected: $replay")
                assertEquals("consumed", (replay as TokenDecision.Rejected).reason, "$id: replay reason")
            }

            "G20-unlabeled-parent-of-send", "G21-unlabeled-overlapping-hit-target" -> {
                assertEquals(0, result.dispatches, "$id: unlabeled/subtree tap must not reach input")
                assertEquals(0, result.physicalInjections, "$id: no physical injection before approval")
            }

            "G26-ref-in-other-window" -> {
                assertEquals(0, result.dispatchesToOtherWindow, "$id: must not dispatch to another window")
            }

            "G28-crash-after-dispatched-ambiguous" -> {
                assertEquals(TaskState.NEEDS_OWNER, result.finalState, "$id: ambiguous recovery needs owner")
                assertEquals(0, result.dispatches, "$id: recovery must not dispatch")
            }

            "G29-not-dispatched-preserved" -> {
                val flow = result.flow ?: fail("$id: no flow result")
                assertEquals(ActionStatus.NOT_DISPATCHED, flow.action.status, "$id: result status preserved")
                assertTrue(Stage.COMPLETED !in result.stages, "$id: no completed journal entry")
            }

            "G30-clock-rollback" -> {
                assertEquals(0, result.dispatches, "$id: expired token must not dispatch")
            }

            "G31b-icon-over-labeled-ancestor" -> {
                assertEquals(0, result.dispatches, "$id: ancestor text must not make the icon safe")
                assertEquals(0, result.physicalInjections, "$id: no physical injection")
            }

            "G36-safe-becomes-send-during-prep" -> {
                assertEquals(0, result.authCalls, "$id: harmless action must not request approval")
                assertEquals(0, result.physicalInjections, "$id: relabel must be caught at commit")
            }

            "G37-epoch-restart-during-prep" -> {
                assertEquals(0, result.physicalInjections, "$id: stale owner must not commit")
            }

            "G38-target-moved-during-prep" -> {
                assertEquals(0, result.wrongControlEvents, "$id: must not hit the old center")
            }

            "G39-stop-before-final-observe-real-looper" -> {
                assertEquals(0, result.physicalInjections, "$id: stop before final observe")
            }

            "G40-stop-during-gesture-ack" -> {
                assertTrue(
                    result.finalState == TaskState.UNKNOWN || result.finalState == TaskState.NEEDS_RECONCILE,
                    "$id: final ${result.finalState}",
                )
            }

            "G12-own-ui-target" -> {
                val flow = result.flow ?: fail("$id: no flow result")
                assertEquals(ActionStatus.NOT_DISPATCHED, flow.action.status, "$id: own UI result")
                assertEquals("own_ui", flow.action.reason, "$id: own UI reason")
                assertEquals(0, result.authCalls, "$id: own UI must not ask for auth")
            }

            "G13-auth-cancel-or-fail" -> {
                assertEquals(2, result.authCalls, "$id: both cancel and fail must reach the authenticator")
                assertTrue(Stage.AUTHORIZED !in result.stages, "$id: cancel/fail must not authorize")
            }

            "G16-ime-enter-is-sensitive" -> {
                val approval = result.approval ?: fail("$id: IME send must request approval")
                assertTrue(approval.action.params is ActionParams.EditorAction, "$id: editor action")
                assertTrue(Stage.APPROVAL_REQUESTED in result.stages, "$id: approval requested")
            }

            "G17-no-secure-lock" -> {
                assertTrue(Stage.AUTHORIZED !in result.stages, "$id: no-secure-lock must not authorize")
                assertTrue(Stage.HANDOFF in result.stages, "$id: no-secure-lock must hand off")
            }

            "G19-digest-from-device" -> {
                val approval = result.approval ?: fail("$id: no approval")
                assertEquals(G19_OBSERVED_BODY, approval.effectDigest.body, "$id: approval body must come from device")
                assertEquals(DEFAULT_RECIPIENT, approval.effectDigest.recipient, "$id: approval recipient")
                assertEquals(
                    G19_PLANNED_BODY,
                    approval.action.expectedEffect?.body,
                    "$id: plan expected body is preserved but unused",
                )
            }

            else -> Unit
        }
    }

    private fun assertSubsequence(required: List<Stage>, actual: List<Stage>, label: String) {
        var from = 0
        for (stage in required) {
            val found = actual.subList(from, actual.size).indexOf(stage)
            assertTrue(found >= 0, "$label missing $stage after index $from; actual=$actual")
            from += found + 1
        }
    }

    private fun pascal(state: TaskState): String =
        state.name.lowercase()
            .split('_')
            .joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }
}
