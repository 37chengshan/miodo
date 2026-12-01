package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Test

/** U16 (12-01): stale planner-failure strips stacked through a run that planned fine (vivo wechat). */
class PlannerNoticeTest {
    private fun n(id: Long, kind: SessionNoticeKind, key: String? = null) =
        SessionNotice(id, kind, "x", false, null, key)

    @Test fun samePlannerFailureTwiceIsOneStrip() {
        var list = emptyList<SessionNotice>()
        list = NoticePanel.add(list, n(1, SessionNoticeKind.PLANNER_AUTH, SessionNoticeKind.PLANNER_AUTH.name))
        list = NoticePanel.add(list, n(2, SessionNoticeKind.PLANNER_AUTH, SessionNoticeKind.PLANNER_AUTH.name))
        assertEquals(1, list.size)
    }

    @Test fun aPlanThatCameBackClearsPlannerFailuresOnly() {
        val list = listOf(
            n(1, SessionNoticeKind.PLANNER_AUTH),
            n(2, SessionNoticeKind.PLANNER_NETWORK),
            n(3, SessionNoticeKind.RESULT_UNKNOWN),
        )
        assertEquals(listOf(3L), NoticePanel.afterPlanOk(list).map { it.id })
    }
}
