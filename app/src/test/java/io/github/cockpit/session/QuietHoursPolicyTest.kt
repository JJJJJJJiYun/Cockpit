package io.github.cockpit.session

import io.github.cockpit.session.QuietHoursPolicy.QuietHoursRule
import io.github.cockpit.session.QuietHoursPolicy.RepeatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime

class QuietHoursPolicyTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")

    private fun zdt(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): ZonedDateTime =
        ZonedDateTime.of(year, month, day, hour, minute, second, 0, shanghai)

    @Test
    fun lunchNapCnWorkdayHonorsBoundariesMakeupWorkdaysAndSpringFestival() {
        val lunch = listOf(
            QuietHoursRule(
                id = "lunch",
                enabled = true,
                startMinute = 12 * 60,
                endMinute = 14 * 60,
                repeatMode = RepeatMode.CN_WORKDAY,
                label = "午休",
            ),
        )

        // 普通周一 11:59 -> 未生效，下一次翻转指向当日 12:00
        val beforeLunch = QuietHoursPolicy.evaluate(lunch, zdt(2026, 12, 21, 11, 59))
        assertFalse(beforeLunch.active)
        assertNull(beforeLunch.activeUntilEpochMillis)
        assertEquals(zdt(2026, 12, 21, 12, 0).toInstant().toEpochMilli(), beforeLunch.nextTransitionEpochMillis)

        // 普通周一 12:00 边界 -> 立即生效至 14:00
        val atStart = QuietHoursPolicy.evaluate(lunch, zdt(2026, 12, 21, 12, 0))
        assertTrue(atStart.active)
        assertEquals(zdt(2026, 12, 21, 14, 0).toInstant().toEpochMilli(), atStart.activeUntilEpochMillis)
        assertEquals(zdt(2026, 12, 21, 14, 0).toInstant().toEpochMilli(), atStart.nextTransitionEpochMillis)

        // 普通周一 14:00 边界 -> 已结束，下一次翻转指向周二 12:00
        val atEnd = QuietHoursPolicy.evaluate(lunch, zdt(2026, 12, 21, 14, 0))
        assertFalse(atEnd.active)
        assertEquals(zdt(2026, 12, 22, 12, 0).toInstant().toEpochMilli(), atEnd.nextTransitionEpochMillis)

        // 调休补班周六 2026-02-14 12:30 -> 命中免打扰
        val makeupSat = QuietHoursPolicy.evaluate(lunch, zdt(2026, 2, 14, 12, 30))
        assertTrue(makeupSat.active)
        assertEquals(zdt(2026, 2, 14, 14, 0).toInstant().toEpochMilli(), makeupSat.activeUntilEpochMillis)

        // 春节法定假期周一 2026-02-16 12:30 -> 不命中免打扰，且直接跳过 9 天长假指向 2026-02-24 12:00
        val springFestival = QuietHoursPolicy.evaluate(lunch, zdt(2026, 2, 16, 12, 30))
        assertFalse(springFestival.active)
        assertEquals(zdt(2026, 2, 24, 12, 0).toInstant().toEpochMilli(), springFestival.nextTransitionEpochMillis)
    }

    @Test
    fun overnightRuleUsesStartDateAsAnchor() {
        val night = listOf(
            QuietHoursRule(
                id = "night",
                enabled = true,
                startMinute = 23 * 60,
                endMinute = 7 * 60,
                repeatMode = RepeatMode.CN_WORKDAY,
            ),
        )

        // 周五 2026-12-18 23:30 -> 命中，截止周六 07:00
        val fridayNight = QuietHoursPolicy.evaluate(night, zdt(2026, 12, 18, 23, 30))
        assertTrue(fridayNight.active)
        assertEquals(zdt(2026, 12, 19, 7, 0).toInstant().toEpochMilli(), fridayNight.activeUntilEpochMillis)
        assertEquals(
            "明日 07:00",
            QuietHoursPolicy.formatUntil(fridayNight.activeUntilLocal!!, zdt(2026, 12, 18, 23, 30), "明日"),
        )

        // 周六 2026-12-19 02:30（承接周五晚）-> 仍命中，截止当日 07:00
        val satEarly = QuietHoursPolicy.evaluate(night, zdt(2026, 12, 19, 2, 30))
        assertTrue(satEarly.active)
        assertEquals(zdt(2026, 12, 19, 7, 0).toInstant().toEpochMilli(), satEarly.activeUntilEpochMillis)
        assertEquals(
            "07:00",
            QuietHoursPolicy.formatUntil(satEarly.activeUntilLocal!!, zdt(2026, 12, 19, 2, 30), "明日"),
        )

        // 周日 2026-12-20 02:30（周六非工作日）-> 不命中，下一次指向周一 23:00
        val sunEarly = QuietHoursPolicy.evaluate(night, zdt(2026, 12, 20, 2, 30))
        assertFalse(sunEarly.active)
        assertEquals(zdt(2026, 12, 21, 23, 0).toInstant().toEpochMilli(), sunEarly.nextTransitionEpochMillis)
    }

    @Test
    fun overlappingAndAdjacentRulesMergeContinuously() {
        val rules = listOf(
            QuietHoursRule(id = "r1", enabled = true, startMinute = 12 * 60, endMinute = 13 * 60 + 30, repeatMode = RepeatMode.EVERY_DAY),
            QuietHoursRule(id = "r2", enabled = true, startMinute = 13 * 60, endMinute = 14 * 60, repeatMode = RepeatMode.EVERY_DAY),
            QuietHoursRule(id = "r3", enabled = true, startMinute = 14 * 60, endMinute = 15 * 60, repeatMode = RepeatMode.EVERY_DAY),
        )
        val mid = QuietHoursPolicy.evaluate(rules, zdt(2026, 12, 21, 12, 15))
        assertTrue(mid.active)
        assertEquals(zdt(2026, 12, 21, 15, 0).toInstant().toEpochMilli(), mid.activeUntilEpochMillis)
        assertEquals(zdt(2026, 12, 21, 15, 0).toInstant().toEpochMilli(), mid.nextTransitionEpochMillis)
    }

    @Test
    fun customDaysDisabledAndInvalidRulesBehaveSafely() {
        val wedOnly = QuietHoursPolicy.dayBit(DayOfWeek.WEDNESDAY)
        val rules = listOf(
            QuietHoursRule(id = "custom", enabled = true, startMinute = 12 * 60, endMinute = 13 * 60, repeatMode = RepeatMode.CUSTOM_DAYS, customDaysMask = wedOnly),
            QuietHoursRule(id = "disabled", enabled = false, startMinute = 0, endMinute = 23 * 60, repeatMode = RepeatMode.EVERY_DAY),
            QuietHoursRule(id = "same", enabled = true, startMinute = 720, endMinute = 720, repeatMode = RepeatMode.EVERY_DAY),
            QuietHoursRule(id = "emptyMask", enabled = true, startMinute = 600, endMinute = 700, repeatMode = RepeatMode.CUSTOM_DAYS, customDaysMask = 0),
        )
        // 2026-12-21 周一不命中，下一次为 2026-12-23 周三 12:00
        val mon = QuietHoursPolicy.evaluate(rules, zdt(2026, 12, 21, 12, 30))
        assertFalse(mon.active)
        assertEquals(zdt(2026, 12, 23, 12, 0).toInstant().toEpochMilli(), mon.nextTransitionEpochMillis)

        // 2026-12-23 周三 12:30 命中
        val wed = QuietHoursPolicy.evaluate(rules, zdt(2026, 12, 23, 12, 30))
        assertTrue(wed.active)
        assertEquals(zdt(2026, 12, 23, 13, 0).toInstant().toEpochMilli(), wed.activeUntilEpochMillis)
    }

    @Test
    fun encodeDecodeRoundTripAndCorruptionResilience() {
        val input = listOf(
            QuietHoursRule(id = "a", enabled = true, startMinute = 720, endMinute = 840, repeatMode = RepeatMode.CN_WORKDAY, label = "午休"),
            QuietHoursRule(id = "b", enabled = false, startMinute = 1380, endMinute = 420, repeatMode = RepeatMode.CUSTOM_DAYS, customDaysMask = 0b0100001),
            QuietHoursRule(id = "invalid", enabled = true, startMinute = 600, endMinute = 600, repeatMode = RepeatMode.EVERY_DAY),
        )
        val encoded = QuietHoursPolicy.encodeRules(input)
        val decoded = QuietHoursPolicy.decodeRules(encoded)
        assertEquals(2, decoded.size)
        assertEquals("a", decoded[0].id)
        assertEquals("午休", decoded[0].label)
        assertEquals(RepeatMode.CN_WORKDAY, decoded[0].repeatMode)
        assertFalse(decoded[1].enabled)
        assertEquals(0b0100001, decoded[1].customDaysMask)

        assertTrue(QuietHoursPolicy.decodeRules("").isEmpty())
        assertTrue(QuietHoursPolicy.decodeRules("not-json").isEmpty())
        assertEquals("", QuietHoursPolicy.encodeRules(emptyList()))
    }
}
