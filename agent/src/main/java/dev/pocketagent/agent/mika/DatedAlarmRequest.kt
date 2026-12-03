package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.SystemAction
import dev.pocketagent.sysintent.SystemIntent
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A standalone one-time alarm with an owner-specified date. Never infers a time or a repeat schedule. */
internal data class DatedAlarmRequest(val date: LocalDate, val time: LocalTime, val label: String?) {
    val displayTime: String get() = date.atTime(time).format(DISPLAY_TIME)

    fun intent() = SystemIntent.SetAlarm(
        hour = time.hour, minute = time.minute, label = label, targetDate = date.toString(),
    )

    fun action() = SystemAction.SetAlarm(
        hour = time.hour, minute = time.minute, label = label, date = date.toString(),
    )

    companion object {
        private val DISPLAY_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
        private val DATE = """\d{4}-\d{2}-\d{2}"""
        private val DATE_WORD_ZH = """今天|今早|明天|明日|明早|后天|${DATE}""" // i18n-allow: matched owner vocabulary
        private val CREATE_ZH = """(?:(?:请|麻烦)?\s*(?:帮我|给我)?\s*(?:设(?:置)?|定|建(?:立)?|创建|加)(?:\s*(?:一个|个))?)""" // i18n-allow: matched owner vocabulary
        private val CHINESE = Regex(
            """(?:${CREATE_ZH}\s*)?(${DATE_WORD_ZH})\s*(早上|上午|中午|下午|晚上)?\s*(\d{1,2})\s*(?:[:：]\s*(\d{2})|[点时]\s*(?:(半)|(\d{1,2})\s*分?)?)\s*(?:的)?(?:一次性)?闹钟(?:\s*[,，]\s*(?:备注|标签)\s*(?:为|是|[:：])?\s*([^,，;；。！？\n]+?))?[。！？.!?]?""", // i18n-allow: matched owner vocabulary
        )
        private val ENGLISH = Regex(
            """(?:please\s+)?(?:set|create)\s+(?:(?:an?|one)\s+)?(?:one-time\s+)?alarm\s+for\s+(today|tomorrow|${DATE})\s+(?:at\s+)?(\d{1,2}):(\d{2})(?:\s*(am|pm))?(?:,?\s+(?:called|labell?ed)\s+([^,;.!?\n]+?))?[.!?]?""",
            RegexOption.IGNORE_CASE,
        )
        private val DATE_CUE_ZH = """(?:${DATE_WORD_ZH}|(?:下|本)(?:周|星期)|下月|\d{1,2}月\d{1,2}[日号])""" // i18n-allow: matched owner vocabulary
        private val DATED_ZH = Regex("""${CREATE_ZH}[^。！？\n]{0,40}(?:${DATE_CUE_ZH}[^。！？\n]{0,40}闹钟|闹钟[^。！？\n]{0,40}${DATE_CUE_ZH})""") // i18n-allow: matched owner vocabulary
        private val DATED_EN = Regex(
            """\b(?:set|create)\b[^.!?\n]{0,40}\balarm\b[^.!?\n]{0,60}\b(?:today|tomorrow|next\s+(?:mon|tues|wednes|thurs|fri|satur|sun)day|${DATE})\b""",
            RegexOption.IGNORE_CASE,
        )

        /** Date-directed alarm commands outside the supported grammar should be clarified before any write. */
        fun looksDated(goal: String): Boolean =
            DATED_ZH.containsMatchIn(goal) || DATED_EN.containsMatchIn(goal)

        fun parse(goal: String, today: LocalDate): DatedAlarmRequest? {
            val text = goal.trim()
            val zh = CHINESE.matchEntire(text)
            if (zh != null) {
                val (_, day, period, hours, colonMinutes) = zh.groupValues
                val half = zh.groupValues[5]
                val pointMinutes = zh.groupValues[6]
                val label = zh.groupValues[7]
                val minute = if (half.isNotEmpty()) 30 else (colonMinutes + pointMinutes).toIntOrNull() ?: 0
                val meridiem = when (period) {
                    "早上", "上午" -> "am" // i18n-allow: matched owner vocabulary
                    "中午", "下午", "晚上" -> "pm" // i18n-allow: matched owner vocabulary
                    else -> if (day in setOf("今早", "明早")) "am" else "" // i18n-allow: matched owner vocabulary
                }
                // At noon only 12 is unambiguous. In Chinese a period may also precede a 24-hour time.
                val hour = hours.toInt()
                if ((period == "中午" && hour != 12) || (meridiem == "am" && hour == 12)) return null // i18n-allow: matched owner vocabulary
                val clock = if (hour in 13..23 && meridiem == "pm") time(hour, minute, "") else time(hour, minute, meridiem)
                return create(day, clock, label, today)
            }
            val en = ENGLISH.matchEntire(text) ?: return null
            val (_, day, hour, minute, meridiem) = en.groupValues
            return create(day, time(hour.toInt(), minute.toInt(), meridiem.lowercase(Locale.ROOT)), en.groupValues[5], today)
        }

        private fun time(hour: Int, minute: Int, meridiem: String): LocalTime? {
            val h = if (meridiem.isEmpty()) hour else {
                if (hour !in 1..12) return null
                hour % 12 + if (meridiem == "pm") 12 else 0
            }
            return runCatching { LocalTime.of(h, minute) }.getOrNull()
        }

        private fun create(day: String, time: LocalTime?, label: String, today: LocalDate): DatedAlarmRequest? {
            if (time == null) return null
            val date = when (day.lowercase(Locale.ROOT)) {
                "今天", "今早", "today" -> today // i18n-allow: matched owner vocabulary
                "明天", "明日", "明早", "tomorrow" -> today.plusDays(1) // i18n-allow: matched owner vocabulary
                "后天" -> today.plusDays(2) // i18n-allow: matched owner vocabulary
                else -> runCatching { LocalDate.parse(day) }.getOrNull() ?: return null
            }
            return DatedAlarmRequest(date, time, label.trim().takeIf { it.isNotEmpty() })
        }
    }
}
