package dev.pocketagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M07b: an unanswered cross-app card is a wait on the owner, so the field is not free.
 */
class AgentUiStateBusyTest {

    private fun prompt(state: CrossAppPrompt.State) = CrossAppPrompt(
        requestId = "req-1",
        runId = "run-1",
        epoch = 1L,
        apps = listOf(CrossAppApp("App A", "dev.pocket.a"), CrossAppApp("App B", "dev.pocket.b")),
        state = state,
    )

    @Test
    fun crossAppAwaitingOwnerCountsBusy() {
        assertTrue(AgentUiState(crossApp = prompt(CrossAppPrompt.State.AwaitingOwner)).busy)
        assertFalse("a settled card does not hold the field", AgentUiState(crossApp = prompt(CrossAppPrompt.State.Denied)).busy)
        assertFalse(AgentUiState(crossApp = null).busy)
    }
}
