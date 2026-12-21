package io.github.cockpit.session

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID

/**
 * 自动连接免打扰时段规则与区间合并评估引擎（纯逻辑，零 Android 依赖）。
 *
 * - 支持多条规则叠加，自动合并重叠或相邻时间区间；
 * - 支持同日时段（如 12:00–14:00）与跨午夜时段（如 23:00–07:00，以开始日作为周期锚点）；
 * - 支持中国法定工作日（含调休补班、自动跳过法定节假日）、常规周一至周五、每天、自定义星期；
 * - 精准输出当前是否命中免打扰、连续免打扰截止时刻及下一次状态翻转时刻（供闹钟与定时器使用）。
 */
object QuietHoursPolicy {
    const val MINUTES_PER_DAY = 24 * 60
    const val ALL_DAYS_MASK = 0b1111111
    const val WEEKDAYS_MASK = 0b0011111
    private const val LOOKAHEAD_DAYS = 32L
    private const val FALLBACK_HORIZON_DAYS = 30L

    enum class RepeatMode(val wire: String) {
        CN_WORKDAY("cn_workday"),
        WEEKDAYS("weekdays"),
        EVERY_DAY("every_day"),
        CUSTOM_DAYS("custom_days");

        companion object {
            fun fromWire(value: String?): RepeatMode? = entries.firstOrNull { it.wire == value }
        }
    }

    data class QuietHoursRule(
        val id: String = UUID.randomUUID().toString(),
        val enabled: Boolean = true,
        val startMinute: Int,
        val endMinute: Int,
        val repeatMode: RepeatMode = RepeatMode.CN_WORKDAY,
        val customDaysMask: Int = WEEKDAYS_MASK,
        val label: String = "",
    ) {
        val isOvernight: Boolean get() = startMinute > endMinute

        fun isValid(): Boolean =
            startMinute in 0 until MINUTES_PER_DAY &&
                endMinute in 0 until MINUTES_PER_DAY &&
                startMinute != endMinute &&
                (repeatMode != RepeatMode.CUSTOM_DAYS || (customDaysMask and ALL_DAYS_MASK) != 0)

        fun matchesAnchorDate(date: LocalDate, isChinaWorkday: (LocalDate) -> Boolean): Boolean = when (repeatMode) {
            RepeatMode.CN_WORKDAY -> isChinaWorkday(date)
            RepeatMode.WEEKDAYS -> ChinaWorkdayCalendar.isStandardWeekday(date)
            RepeatMode.EVERY_DAY -> true
            RepeatMode.CUSTOM_DAYS -> (customDaysMask and dayBit(date.dayOfWeek)) != 0
        }
    }

    data class QuietHoursState(
        val active: Boolean,
        val activeUntilEpochMillis: Long?,
        val activeUntilLocal: ZonedDateTime?,
        val nextTransitionEpochMillis: Long?,
    ) {
        companion object {
            val INACTIVE = QuietHoursState(
                active = false,
                activeUntilEpochMillis = null,
                activeUntilLocal = null,
                nextTransitionEpochMillis = null,
            )
        }
    }

    private data class Interval(val startMs: Long, val endMs: Long)

    fun dayBit(dayOfWeek: DayOfWeek): Int = 1 shl (dayOfWeek.value - 1)

    fun defaultDraftRule(): QuietHoursRule = QuietHoursRule(
        id = UUID.randomUUID().toString(),
        enabled = true,
        startMinute = 12 * 60,
        endMinute = 14 * 60,
        repeatMode = RepeatMode.CN_WORKDAY,
        customDaysMask = WEEKDAYS_MASK,
        label = "",
    )

    fun formatMinute(minute: Int): String {
        val clamped = minute.coerceIn(0, MINUTES_PER_DAY - 1)
        return String.format(Locale.ROOT, "%02d:%02d", clamped / 60, clamped % 60)
    }

    fun formatUntil(until: ZonedDateTime, now: ZonedDateTime, tomorrowPrefix: String): String {
        val timeText = String.format(Locale.ROOT, "%02d:%02d", until.hour, until.minute)
        val today = now.toLocalDate()
        val untilDate = until.toLocalDate()
        return when {
            untilDate == today -> timeText
            untilDate == today.plusDays(1) -> "$tomorrowPrefix $timeText"
            else -> String.format(Locale.ROOT, "%02d/%02d %s", untilDate.monthValue, untilDate.dayOfMonth, timeText)
        }
    }

    fun evaluate(
        rules: List<QuietHoursRule>,
        now: ZonedDateTime,
        isChinaWorkday: (LocalDate) -> Boolean = { ChinaWorkdayCalendar.isChinaWorkday(it) },
    ): QuietHoursState {
        val activeRules = rules.filter { it.enabled && it.isValid() }
        if (activeRules.isEmpty()) return QuietHoursState.INACTIVE

        val zone = now.zone
        val today = now.toLocalDate()
        val nowMs = now.toInstant().toEpochMilli()
        val workdayCache = HashMap<LocalDate, Boolean>()
        val cachedWorkday: (LocalDate) -> Boolean = { d -> workdayCache.getOrPut(d) { isChinaWorkday(d) } }

        val rawIntervals = ArrayList<Interval>(activeRules.size * 16)
        for (offset in -1L..LOOKAHEAD_DAYS) {
            val anchorDate = today.plusDays(offset)
            for (rule in activeRules) {
                if (!rule.matchesAnchorDate(anchorDate, cachedWorkday)) continue
                val startTime = LocalTime.of(rule.startMinute / 60, rule.startMinute % 60)
                val endTime = LocalTime.of(rule.endMinute / 60, rule.endMinute % 60)
                val endDate = if (rule.isOvernight) anchorDate.plusDays(1) else anchorDate
                val startMs = anchorDate.atTime(startTime).atZone(zone).toInstant().toEpochMilli()
                val endMs = endDate.atTime(endTime).atZone(zone).toInstant().toEpochMilli()
                if (endMs > startMs) rawIntervals.add(Interval(startMs, endMs))
            }
        }

        if (rawIntervals.isEmpty()) {
            val horizonMs = today.plusDays(FALLBACK_HORIZON_DAYS).atStartOfDay(zone).toInstant().toEpochMilli()
            return QuietHoursState(
                active = false,
                activeUntilEpochMillis = null,
                activeUntilLocal = null,
                nextTransitionEpochMillis = horizonMs.takeIf { it > nowMs },
            )
        }

        rawIntervals.sortBy { it.startMs }
        val merged = ArrayList<Interval>(rawIntervals.size)
        for (iv in rawIntervals) {
            val last = merged.lastOrNull()
            if (last != null && iv.startMs <= last.endMs) {
                if (iv.endMs > last.endMs) merged[merged.lastIndex] = Interval(last.startMs, iv.endMs)
            } else {
                merged.add(iv)
            }
        }

        for (iv in merged) {
            if (nowMs >= iv.startMs && nowMs < iv.endMs) {
                val untilLocal = Instant.ofEpochMilli(iv.endMs).atZone(zone)
                return QuietHoursState(
                    active = true,
                    activeUntilEpochMillis = iv.endMs,
                    activeUntilLocal = untilLocal,
                    nextTransitionEpochMillis = iv.endMs,
                )
            }
            if (iv.startMs > nowMs) {
                return QuietHoursState(
                    active = false,
                    activeUntilEpochMillis = null,
                    activeUntilLocal = null,
                    nextTransitionEpochMillis = iv.startMs,
                )
            }
        }

        val horizonMs = today.plusDays(FALLBACK_HORIZON_DAYS).atStartOfDay(zone).toInstant().toEpochMilli()
        return QuietHoursState(
            active = false,
            activeUntilEpochMillis = null,
            activeUntilLocal = null,
            nextTransitionEpochMillis = horizonMs.takeIf { it > nowMs },
        )
    }

    fun encodeRules(rules: List<QuietHoursRule>): String {
        if (rules.isEmpty()) return ""
        val arr = JSONArray()
        for (rule in rules) {
            if (!rule.isValid()) continue
            val obj = JSONObject()
            obj.put("id", rule.id)
            obj.put("enabled", rule.enabled)
            obj.put("start", rule.startMinute)
            obj.put("end", rule.endMinute)
            obj.put("mode", rule.repeatMode.wire)
            obj.put("days", rule.customDaysMask and ALL_DAYS_MASK)
            if (rule.label.isNotBlank()) obj.put("label", rule.label.trim().take(24))
            arr.put(obj)
        }
        return if (arr.length() == 0) "" else arr.toString()
    }

    fun decodeRules(raw: String): List<QuietHoursRule> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val result = ArrayList<QuietHoursRule>(arr.length())
            val seenIds = HashSet<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val start = obj.optInt("start", -1)
                val end = obj.optInt("end", -1)
                val mode = RepeatMode.fromWire(obj.optString("mode", "")) ?: continue
                val days = obj.optInt("days", WEEKDAYS_MASK) and ALL_DAYS_MASK
                val enabled = obj.optBoolean("enabled", true)
                val rawId = obj.optString("id", "").trim()
                val id = if (rawId.isNotEmpty() && seenIds.add(rawId)) rawId else UUID.randomUUID().toString()
                val label = obj.optString("label", "").trim().take(24)
                val rule = QuietHoursRule(
                    id = id,
                    enabled = enabled,
                    startMinute = start,
                    endMinute = end,
                    repeatMode = mode,
                    customDaysMask = days,
                    label = label,
                )
                if (rule.isValid()) result.add(rule)
            }
            result
        }.getOrDefault(emptyList())
    }
}
