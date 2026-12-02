package dev.pocketagent.agent.mika

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Reasons taken from the 11-30 emulator traces (Settings > Bluetooth). */
class PlanCursorTest {
    private val plan = listOf("打开设置应用", "点顶部搜索框", "输入蓝牙", "查看蓝牙开关状态")

    @Test
    fun theFirstStepStaysWhereItIs() = assertNull(PlanCursor.advance(plan, 0, "打开设置应用"))

    @Test
    fun aReasonNamingALaterStepMovesThere() = assertEquals(1, PlanCursor.advance(plan, 0, "点顶部搜索框"))

    @Test
    fun aLooseWordingStillMatches() = assertEquals(3, PlanCursor.advance(plan, 2, "打开蓝牙设置页查看开关状态"))

    @Test
    fun itNeverMovesBack() = assertNull(PlanCursor.advance(plan, 2, "点顶部搜索框"))

    @Test
    fun anUnrelatedReasonMovesNothing() = assertNull(PlanCursor.advance(plan, 0, "清空搜索框"))

    @Test
    fun noReasonMovesNothing() = assertNull(PlanCursor.advance(plan, 0, null))

    @Test
    fun verifiedAdvanceNeverTicksOnFailedOrNoEffectWrite() {
        val jdPlan = listOf("打开京东", "搜索 Mac mini M4", "搜索 Mac mini M6", "比较价格和性能并给出结论")
        // Refused tap on JD search box must never advance the plan.
        assertNull(
            PlanCursor.advanceVerified(
                jdPlan,
                current = 1,
                StepEvidence(tool = "phone_tap", succeeded = false, effectKind = null, reason = "搜索 Mac mini M4"),
            ),
        )
        // Tap that had no_effect on screen must never advance the plan.
        assertNull(
            PlanCursor.advanceVerified(
                jdPlan,
                current = 1,
                StepEvidence(tool = "phone_tap", succeeded = true, effectKind = "no_effect", reason = "搜索 Mac mini M4"),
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
                    reason = "搜索 Mac mini M4 和 Mac mini M6 并比较价格和性能",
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
                StepEvidence(tool = "phone_launch_app", succeeded = true, actionText = "com.jingdong.app.mall"),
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
                    reason = "搜索 Mac mini M4 并比较价格和性能",
                    actionText = "Mac mini M4",
                    screenText = "Mac mini M4 搜索结果 Apple Mac mini M4 价格 3999",
                ),
            ),
        )
    }
}
