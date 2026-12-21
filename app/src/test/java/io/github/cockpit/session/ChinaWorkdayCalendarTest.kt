package io.github.cockpit.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class ChinaWorkdayCalendarTest {
    @Test
    fun builtin2026CoversHolidaysAndMakeupWorkdays() {
        // 法定节假日（工作日变休息日）
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 1, 1)))  // 元旦周四
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 2, 16))) // 春节周一
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 4, 6)))  // 清明周一
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 5, 5)))  // 劳动节周二
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 6, 19))) // 端午周五
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 9, 25))) // 中秋周五
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 10, 7))) // 国庆周三

        // 调休补班工作日（周末变工作日）
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 1, 4)))   // 周日调休
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 2, 14)))  // 周六调休
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 2, 28)))  // 周六调休
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 5, 9)))   // 周六调休
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 9, 20)))  // 周日调休
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 10, 10))) // 周六调休

        // 常规工作日与常规周末
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 12, 21)))  // 普通周一
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 12, 20))) // 普通周日
    }

    @Test
    fun builtin2027CoversHolidaysAndMakeupWorkdays() {
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2027, 2, 8)))   // 春节周一
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2027, 6, 9)))   // 端午周三
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2027, 9, 15)))  // 中秋周三
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2027, 1, 31)))   // 周日调休
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2027, 2, 14)))   // 周日调休
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2027, 5, 8)))    // 周六调休
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2027, 9, 26)))   // 周日调休
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2027, 10, 9)))   // 周六调休
    }

    @Test
    fun remoteCacheOverridesBuiltinAndUnlistedYearFallsBackToMonFri() {
        val override2026 = ChinaWorkdayCalendar.parseHolidayCnJson(
            """
            {
              "year": 2026,
              "days": [
                {"name": "临时放假", "date": "2026-12-21", "isOffDay": true},
                {"name": "临时补班", "date": "2026-12-26", "isOffDay": false}
              ]
            }
            """.trimIndent(),
            2026,
        )
        assertNotNull(override2026)
        val cache = mapOf(2026 to override2026!!)
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 12, 21), cache))
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2026, 12, 26), cache))

        // 2030 年未内置也未缓存 -> 回退周一至周五
        assertTrue(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2030, 1, 2), cache))  // 周三
        assertFalse(ChinaWorkdayCalendar.isChinaWorkday(LocalDate.of(2030, 1, 5), cache)) // 周六
    }

    @Test
    fun malformedOrMismatchedHolidayJsonIsRejected() {
        assertNull(ChinaWorkdayCalendar.parseHolidayCnJson("<html>502</html>", 2028))
        assertNull(ChinaWorkdayCalendar.parseHolidayCnJson("""{"year":2027,"days":[{"date":"2027-01-01","isOffDay":true}]}""", 2028))
        assertNull(ChinaWorkdayCalendar.parseHolidayCnJson("""{"year":2028,"days":[]}""", 2028))
        assertNull(ChinaWorkdayCalendar.parseHolidayCnJson("""{"year":2028,"days":[{"date":"2026-12-31","isOffDay":true}]}""", 2028))
        assertNull(ChinaWorkdayCalendar.parseHolidayCnJson("""{"year":2028,"days":[{"date":"2027-12-31","isOffDay":true}]}""", 2028))
        assertNull(ChinaWorkdayCalendar.parseHolidayCnJson("""{"year":2028,"days":[{"date":"2028-01-01","isOffDay":"true"}]}""", 2028))
        val parsed = ChinaWorkdayCalendar.parseHolidayCnJson(
            """{"year":2028,"days":[{"date":"2027-12-31","isOffDay":true},{"date":"2028-01-01","isOffDay":true},{"date":"2028-01-02","isOffDay":false}]}""",
            2028,
        )
        assertNotNull(parsed)
        assertEquals(setOf(LocalDate.of(2028, 1, 1)), parsed!!.offDays)
        assertEquals(setOf(LocalDate.of(2028, 1, 2)), parsed.workDays)
    }

    @Test
    fun syncCooldownBlocksImmediateOfflineRetriesEvenWhenBuiltinCoversTargetYears() {
        val t0 = 1_800_000_000_000L
        val oneHour = 60L * 60 * 1000
        val sixHours = 6L * oneHour
        val sevenDays = 7L * 24 * oneHour

        // 首次尚未尝试：无论是否缺年都允许同步
        assertTrue(ChinaHolidaySync.isSyncDue(t0, lastAttempt = 0L, lastSyncAt = 0L, missingAny = false))
        assertTrue(ChinaHolidaySync.isSyncDue(t0, lastAttempt = 0L, lastSyncAt = 0L, missingAny = true))

        // 离线尝试失败（lastSyncAt 仍为 0）后 6 小时内：内置年表已齐全也不得无冷却重试
        assertFalse(ChinaHolidaySync.isSyncDue(t0 + oneHour, lastAttempt = t0, lastSyncAt = 0L, missingAny = false))
        assertFalse(ChinaHolidaySync.isSyncDue(t0 + sixHours - 1, lastAttempt = t0, lastSyncAt = 0L, missingAny = false))
        assertTrue(ChinaHolidaySync.isSyncDue(t0 + sixHours, lastAttempt = t0, lastSyncAt = 0L, missingAny = false))

        // 同步成功后 7 天内不刷新，满 7 天后再刷新
        assertFalse(ChinaHolidaySync.isSyncDue(t0 + sixHours, lastAttempt = t0, lastSyncAt = t0, missingAny = false))
        assertFalse(ChinaHolidaySync.isSyncDue(t0 + sevenDays - 1, lastAttempt = t0, lastSyncAt = t0, missingAny = false))
        assertTrue(ChinaHolidaySync.isSyncDue(t0 + sevenDays, lastAttempt = t0, lastSyncAt = t0, missingAny = false))

        // 缺失目标年份时按 6 小时冷却重试
        assertFalse(ChinaHolidaySync.isSyncDue(t0 + sixHours - 1, lastAttempt = t0, lastSyncAt = t0, missingAny = true))
        assertTrue(ChinaHolidaySync.isSyncDue(t0 + sixHours, lastAttempt = t0, lastSyncAt = t0, missingAny = true))
    }
}
