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
}
