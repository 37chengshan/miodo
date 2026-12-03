package dev.pocketagent.agent.mika

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class DatedAlarmRequestTest {
    private val today = LocalDate.of(2026, 12, 3)

    @Test
    fun parsesTheOwnerDateAndTimeWithoutAddingARepeat() {
        val tomorrow = today.plusDays(1)
        assertEquals(
            DatedAlarmRequest(tomorrow, LocalTime.of(8, 30), "开会"),
            DatedAlarmRequest.parse("帮我定一个明天早上 8 点 30 分的闹钟，备注开会", today),
        )
        assertEquals(
            DatedAlarmRequest(tomorrow, LocalTime.of(8, 30), null),
            DatedAlarmRequest.parse("定一个明早8点半的闹钟", today),
        )
        assertEquals(
            DatedAlarmRequest(tomorrow, LocalTime.of(20, 30), "Meeting"),
            DatedAlarmRequest.parse("Set an alarm for 2026-12-04 at 8:30 pm labeled Meeting", today),
        )
    }

    @Test
    fun ambiguousDatedRequestsAskInsteadOfGuessingAndReadOnlyQueriesStayInTheLoop() {
        val ambiguous = "帮我定一个闹钟，明天早上开会前"
        assertTrue(DatedAlarmRequest.looksDated(ambiguous))
        assertNull(DatedAlarmRequest.parse(ambiguous, today))
        assertNull(DatedAlarmRequest.parse("定一个明天 08:70 的闹钟", today))
        assertNull(DatedAlarmRequest.parse("定一个明天上午12点的闹钟", today))
        assertNull(DatedAlarmRequest.parse("明天 08:30 的闹钟现在开着吗？", today))
        assertFalse(DatedAlarmRequest.looksDated("看看明天 08:30 的闹钟现在开着吗"))
    }
}
