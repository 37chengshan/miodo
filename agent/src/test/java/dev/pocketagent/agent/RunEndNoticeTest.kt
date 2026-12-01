package dev.pocketagent.agent

import dev.pocketagent.agent.display.LoopHandback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** U17 (vivo 12-01): what the chat still says once a run has failed. */
class RunEndNoticeTest {

    @Test
    fun aRunThatEndedTakesItsMuteStripAlongAndLeavesTheRest() {
        val list = listOf(
            SessionNotice(1, SessionNoticeKind.MUTE_NOT_WORKED, "mute"),
            SessionNotice(2, SessionNoticeKind.TERMINAL_FAILED, "failed"),
            SessionNotice(3, SessionNoticeKind.PLANNER_AUTH, "key"),
        )
        assertEquals(listOf(2L, 3L), NoticePanel.afterRunEnded(list).map { it.id })
    }

    @Test
    fun aCrashInsideTheLoopIsNotBlamedOnThePhone() {
        val internal = LoopOutcome.reasonKey(LoopHandback.INTERNAL)
        assertEquals(TextKey.ReasonInternal, internal)
        assertNotEquals(LoopOutcome.reasonKey(LoopHandback.ENGINE), internal)
    }
}
