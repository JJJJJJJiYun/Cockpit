package io.github.cockpit.session

import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * 中国法定工作日 / 节假日 / 调休补班日历模型（纯逻辑，零 Android 依赖）。
 *
 * 判定优先级：
 * 1. 在线同步并验证通过的当年日历（兼容国务院临时调整及 2028+ 未来年份）；
 * 2. 内置国务院办公厅正式发布的 2026 / 2027 年表（完全离线可用）；
 * 3. 若某未来年份尚未同步且未内置，自动退化为常规周一至周五判定。
 */
object ChinaWorkdayCalendar {
    enum class Source { REMOTE_CACHE, BUILTIN }

    data class YearSchedule(
        val year: Int,
        val offDays: Set<LocalDate>,
        val workDays: Set<LocalDate>,
        val source: Source,
    ) {
        fun isWorkday(date: LocalDate): Boolean = when {
            date in workDays -> true
            date in offDays -> false
            else -> isStandardWeekday(date)
        }
    }

    /** 国务院办公厅 2026 年放假调休安排（国办发明电〔2025〕7号）。 */
    val BUILTIN_2026: YearSchedule = YearSchedule(
        year = 2026,
        offDays = buildSet {
            addRange(2026, 1, 1, 3)    // 元旦
            addRange(2026, 2, 15, 23)  // 春节
            addRange(2026, 4, 4, 6)    // 清明节
            addRange(2026, 5, 1, 5)    // 劳动节
            addRange(2026, 6, 19, 21)  // 端午节
            addRange(2026, 9, 25, 27)  // 中秋节
            addRange(2026, 10, 1, 7)   // 国庆节
        },
        workDays = setOf(
            LocalDate.of(2026, 1, 4),   // 元旦调休（周日）
            LocalDate.of(2026, 2, 14),  // 春节调休（周六）
            LocalDate.of(2026, 2, 28),  // 春节调休（周六）
            LocalDate.of(2026, 5, 9),   // 劳动节调休（周六）
            LocalDate.of(2026, 9, 20),  // 国庆调休（周日）
            LocalDate.of(2026, 10, 10), // 国庆调休（周六）
        ),
        source = Source.BUILTIN,
    )

    /** 国务院办公厅 2027 年放假调休安排（gov.cn 202611/content_7085102.htm）。 */
    val BUILTIN_2027: YearSchedule = YearSchedule(
        year = 2027,
        offDays = buildSet {
            addRange(2027, 1, 1, 3)    // 元旦
            addRange(2027, 2, 5, 13)   // 春节
            addRange(2027, 4, 3, 5)    // 清明节
            addRange(2027, 5, 1, 5)    // 劳动节
            add(LocalDate.of(2027, 6, 9))  // 端午节
            add(LocalDate.of(2027, 9, 15)) // 中秋节
            addRange(2027, 10, 1, 7)   // 国庆节
        },
        workDays = setOf(
            LocalDate.of(2027, 1, 31),  // 春节调休（周日）
            LocalDate.of(2027, 2, 14),  // 春节调休（周日）
            LocalDate.of(2027, 5, 8),   // 劳动节调休（周六）
            LocalDate.of(2027, 9, 26),  // 国庆调休（周日）
            LocalDate.of(2027, 10, 9),  // 国庆调休（周六）
        ),
        source = Source.BUILTIN,
    )

    val BUILTIN_SCHEDULES: Map<Int, YearSchedule> = mapOf(
        2026 to BUILTIN_2026,
        2027 to BUILTIN_2027,
    )

    fun isStandardWeekday(date: LocalDate): Boolean =
        date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY

    fun isChinaWorkday(date: LocalDate, remoteCache: Map<Int, YearSchedule> = emptyMap()): Boolean {
        val schedule = remoteCache[date.year] ?: BUILTIN_SCHEDULES[date.year]
        return schedule?.isWorkday(date) ?: isStandardWeekday(date)
    }

    /**
     * 解析 NateScarlet/holiday-cn 年表 JSON。
     * 严格校验年份、非空 `days` 数组及每条记录的 `date`（ISO 日期且归属当年）与布尔 `isOffDay`，
     * 防止代理返回错误页或半截 JSON 污染本地缓存。
     */
    fun parseHolidayCnJson(rawJson: String, expectedYear: Int): YearSchedule? = runCatching {
        val root = JSONObject(rawJson)
        if (!root.has("year") || root.optInt("year", -1) != expectedYear) return null
        val days = root.optJSONArray("days") ?: return null
        if (days.length() == 0) return null
        val offDays = LinkedHashSet<LocalDate>()
        val workDays = LinkedHashSet<LocalDate>()
        for (i in 0 until days.length()) {
            val item = days.optJSONObject(i) ?: return null
            val dateStr = item.optString("date", "").trim()
            if (dateStr.isEmpty()) return null
            val rawOff = item.opt("isOffDay") as? Boolean ?: return null
            val date = LocalDate.parse(dateStr)
            if (date.year !in (expectedYear - 1)..(expectedYear + 1)) return null
            if (date.year != expectedYear) continue
            if (rawOff) {
                workDays.remove(date)
                offDays.add(date)
            } else {
                offDays.remove(date)
                workDays.add(date)
            }
        }
        if (offDays.isEmpty() && workDays.isEmpty()) return null
        YearSchedule(
            year = expectedYear,
            offDays = offDays,
            workDays = workDays,
            source = Source.REMOTE_CACHE,
        )
    }.getOrNull()

    private fun MutableSet<LocalDate>.addRange(year: Int, month: Int, startDay: Int, endDay: Int) {
        for (day in startDay..endDay) add(LocalDate.of(year, month, day))
    }
}
