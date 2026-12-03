package dev.pocketagent.agent.mika

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Reasons taken from the 11-30 emulator traces (Settings > Bluetooth). */
class PlanCursorTest {
    @Test
    fun verifiedAdvanceNeverTicksOnFailedOrNoEffectWrite() {
        val jdPlan = listOf("打开京东", "搜索 Mac mini M4", "搜索 Mac mini M6", "比较价格和性能并给出结论")
        // Refused tap on JD search box must never advance the plan.
        assertNull(
            PlanCursor.advanceVerified(
                jdPlan,
                current = 1,
                StepEvidence(tool = "phone_tap", succeeded = false, effectKind = null, actionText = "搜索 Mac mini M4"),
            ),
        )
        // Tap that had no_effect on screen must never advance the plan.
        assertNull(
            PlanCursor.advanceVerified(
                jdPlan,
                current = 1,
                StepEvidence(tool = "phone_tap", succeeded = true, effectKind = "no_effect", actionText = "搜索 Mac mini M4"),
            ),
        )
    }

    @Test
    fun verifiedAdvanceNeverTicksAllStepsWhileStuckOnHomeScreen() {
        val jdPlan = listOf("打开京东", "搜索 Mac mini M4", "搜索 Mac mini M6", "比较价格和性能并给出结论")
        // Repeatedly observing/scrolling on JD home screen with a grand reason must NOT tick search/compare steps.
        assertNull(
            PlanCursor.advanceVerified(
                jdPlan,
                current = 1,
                StepEvidence(
                    tool = "phone_observe",
                    succeeded = true,
                    screenText = "com.jingdong.app.mall 首页 推荐 京东秒杀 分类 购物车 我的",
                ),
            ),
        )
        // A real successful launch advances step 0 ("打开京东") -> step 1.
        assertEquals(
            1,
            PlanCursor.advanceVerified(
                jdPlan,
                current = 0,
                StepEvidence(tool = "phone_launch_app", succeeded = true,
                    actionText = "com.jingdong.app.mall", expectedPackage = "com.jingdong.app.mall"),
            ),
        )
        // Real typing of "Mac mini M4" with screen change advances to step 2 (not jumping straight to step 3).
        assertEquals(
            2,
            PlanCursor.advanceVerified(
                jdPlan,
                current = 1,
                StepEvidence(
                    tool = "phone_type_text",
                    succeeded = true,
                    effectKind = "done",
                    actionText = "Mac mini M4",
                    screenText = "Mac mini M4 搜索结果 Apple Mac mini M4 价格 3999",
                ),
            ),
        )
    }

    @Test
    fun browsingM4DoesNotCompleteM6AndUnrelatedLaunchDoesNotCompleteJD() {
        val plan = listOf("打开京东", "搜索 Mac mini M4", "搜索 Mac mini M6", "比较价格和性能")
        assertNull(PlanCursor.advanceVerified(
            plan, 2, StepEvidence("phone_scroll", true, "done", actionText = "Mac mini M4",
                screenText = "Mac mini M4 搜索结果 ¥3999"),
        ))
        assertNull(PlanCursor.advanceVerified(
            plan, 0, StepEvidence("phone_launch_app", true, actionText = "com.xunmeng.pinduoduo",
                expectedPackage = "com.jingdong.app.mall"),
        ))
        assertNull(PlanCursor.advanceVerified(
            plan, 1, StepEvidence("phone_tap", true, "small_change", actionText = "搜索 Mac mini M4"),
        ))
    }
}
