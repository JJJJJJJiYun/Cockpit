package io.github.cockpit.session

import android.content.Context
import android.content.SharedPreferences
import io.github.cockpit.settings.SettingsRevision
import io.github.cockpit.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate

/**
 * 中国法定节假日与调休年表本地缓存与后台同步器。
 *
 * 复用零第三方依赖策略（`HttpURLConnection` + `org.json`），默认内置 2026 / 2027 年表，
 * 启用「中国法定工作日」免打扰规则时静默按年同步 `NateScarlet/holiday-cn` 当年与次年数据，
 * 失败完全静默不阻塞自动连接流程，并支持设置页一键手动刷新。
 */
object ChinaHolidaySync {
    private const val PREFS_NAME = "cockpit_china_holidays"
    private const val KEY_YEAR_PREFIX = "year_"
    private const val KEY_LAST_SYNC_AT = "last_sync_at_ms"
    private const val KEY_LAST_ATTEMPT_AT = "last_attempt_at_ms"
    private const val NORMAL_REFRESH_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000L
    private const val MISSING_YEAR_RETRY_INTERVAL_MS = 6L * 60 * 60 * 1000L
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val MAX_BODY_BYTES = 256 * 1024

    data class RefreshResult(
        val success: Boolean,
        val syncedYears: List<Int>,
        val availableYears: List<Int>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    @Volatile
    private var initialized = false

    @Volatile
    private var remoteCache: Map<Int, ChinaWorkdayCalendar.YearSchedule> = emptyMap()

    @Volatile
    private var lastSyncAtMillis: Long = 0L

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val prefs = prefs(context)
            val loaded = LinkedHashMap<Int, ChinaWorkdayCalendar.YearSchedule>()
            for ((key, value) in prefs.all) {
                if (!key.startsWith(KEY_YEAR_PREFIX)) continue
                val year = key.removePrefix(KEY_YEAR_PREFIX).toIntOrNull() ?: continue
                val raw = value as? String ?: continue
                ChinaWorkdayCalendar.parseHolidayCnJson(raw, year)?.let { loaded[year] = it }
            }
            remoteCache = loaded.toMap()
            lastSyncAtMillis = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
            initialized = true
        }
    }

    fun isChinaWorkday(date: LocalDate): Boolean =
        ChinaWorkdayCalendar.isChinaWorkday(date, remoteCache)

    fun availableYears(): List<Int> =
        (ChinaWorkdayCalendar.BUILTIN_SCHEDULES.keys + remoteCache.keys).sorted()

    fun syncedRemoteYears(): List<Int> = remoteCache.keys.sorted()

    fun lastSyncAt(): Long = lastSyncAtMillis

    fun syncIfStale(context: Context) {
        val app = context.applicationContext
        init(app)
        val hasCnRule = SettingsStore.quietHoursRules.any {
            it.enabled && it.repeatMode == QuietHoursPolicy.RepeatMode.CN_WORKDAY
        }
        if (!hasCnRule) return
        val now = System.currentTimeMillis()
        val targetYears = targetYearsFor(LocalDate.now())
        val prefs = prefs(app)
        val lastAttempt = prefs.getLong(KEY_LAST_ATTEMPT_AT, 0L)
        val missingAny = targetYears.any { it !in remoteCache && it !in ChinaWorkdayCalendar.BUILTIN_SCHEDULES }
        if (!isSyncDue(now, lastAttempt, lastSyncAtMillis, missingAny)) return
        if (!syncMutex.tryLock()) return
        scope.launch {
            try {
                performSync(app, targetYears, triggerReeval = true)
            } finally {
                syncMutex.unlock()
            }
        }
    }

    internal fun isSyncDue(now: Long, lastAttempt: Long, lastSyncAt: Long, missingAny: Boolean): Boolean {
        val retryReady = lastAttempt <= 0L || now < lastAttempt || now - lastAttempt >= MISSING_YEAR_RETRY_INTERVAL_MS
        if (!retryReady) return false
        return if (missingAny) {
            true
        } else {
            lastSyncAt <= 0L || now < lastSyncAt || now - lastSyncAt >= NORMAL_REFRESH_INTERVAL_MS
        }
    }

    suspend fun refreshNow(context: Context): RefreshResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        init(app)
        val targetYears = targetYearsFor(LocalDate.now())
        syncMutex.withLock {
            performSync(app, targetYears, triggerReeval = true)
        }
    }

    private fun targetYearsFor(today: LocalDate): List<Int> = listOf(today.year, today.year + 1)

    private fun performSync(app: Context, years: List<Int>, triggerReeval: Boolean): RefreshResult {
        val prefs = prefs(app)
        val now = System.currentTimeMillis()
        prefs.edit().putLong(KEY_LAST_ATTEMPT_AT, now).apply()

        val updated = LinkedHashMap(remoteCache)
        val syncedThisRun = ArrayList<Int>(years.size)
        val editor = prefs.edit()
        for (year in years) {
            val fetched = fetchYear(year) ?: continue
            updated[year] = fetched.second
            editor.putString(KEY_YEAR_PREFIX + year, fetched.first)
            syncedThisRun.add(year)
        }
        if (syncedThisRun.isNotEmpty()) {
            editor.putLong(KEY_LAST_SYNC_AT, now).apply()
            remoteCache = updated.toMap()
            lastSyncAtMillis = now
            SettingsRevision.bump()
            CockpitRepo.log("QUIET-HOLIDAY: 已同步中国法定节假日年表 years=${syncedThisRun.joinToString(",")}")
            if (triggerReeval && SettingsStore.autoConnect) {
                CockpitRepo.startAutomaticListening(app)
            }
        }
        return RefreshResult(
            success = syncedThisRun.isNotEmpty(),
            syncedYears = syncedThisRun,
            availableYears = availableYears(),
        )
    }

    private fun fetchYear(year: Int): Pair<String, ChinaWorkdayCalendar.YearSchedule>? {
        val urls = listOf(
            "https://cdn.jsdelivr.net/gh/NateScarlet/holiday-cn@master/$year.json",
            "https://fastly.jsdelivr.net/gh/NateScarlet/holiday-cn@master/$year.json",
            "https://raw.githubusercontent.com/NateScarlet/holiday-cn/master/$year.json",
        )
        for (url in urls) {
            val body = downloadBounded(url) ?: continue
            val parsed = ChinaWorkdayCalendar.parseHolidayCnJson(body, year) ?: continue
            return body to parsed
        }
        return null
    }

    private fun downloadBounded(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Cockpit-Android")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BODY_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
