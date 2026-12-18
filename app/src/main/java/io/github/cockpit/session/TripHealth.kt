package io.github.cockpit.session

import io.github.cockpit.core.ClusterStreamState
import io.github.cockpit.core.LinkState
import io.github.cockpit.core.SessionSnapshot
import io.github.cockpit.headunit.HeadUnitProfiles
import io.github.cockpit.shizuku.ShellBrokerKind
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 单趟行程健康评级（严格对应四色语义：绿 / 琥珀 / 红）。 */
enum class TripOutcome {
    NORMAL,
    DEGRADED,
    FAILED,
}

/** 轻量级单趟行程体检记录（不含任何位置坐标、蓝牙 MAC 或热点 SSID）。 */
data class TripHealthRecord(
    val id: Long,
    val attemptId: Long = 0L,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val durationSec: Long,
    val carName: String,
    val profileId: String,
    val brokerKind: String,
    val connectLatencyMs: Long?,
    val wifiBand: String,
    val wifiFrequencyMhz: Int?,
    val had24GhzDegrade: Boolean,
    val clusterStreamingSec: Long,
    val clusterStandbySec: Long,
    val audioBoundaryFlushes: Int,
    val audioRecoveryEvents: Int,
    val videoRebuilds: Long,
    val maxTcpRetransmissions: Long,
    val timingErrors: Long,
    val quickConnectAction: String,
    val outcome: TripOutcome,
    val disconnectReason: String,
    val highlights: List<String>,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("attemptId", attemptId)
        put("startedAtMs", startedAtMs)
        put("endedAtMs", endedAtMs)
        put("durationSec", durationSec)
        put("carName", carName)
        put("profileId", profileId)
        put("brokerKind", brokerKind)
        if (connectLatencyMs != null) put("connectLatencyMs", connectLatencyMs) else put("connectLatencyMs", JSONObject.NULL)
        put("wifiBand", wifiBand)
        if (wifiFrequencyMhz != null) put("wifiFrequencyMhz", wifiFrequencyMhz) else put("wifiFrequencyMhz", JSONObject.NULL)
        put("had24GhzDegrade", had24GhzDegrade)
        put("clusterStreamingSec", clusterStreamingSec)
        put("clusterStandbySec", clusterStandbySec)
        put("audioBoundaryFlushes", audioBoundaryFlushes)
        put("audioRecoveryEvents", audioRecoveryEvents)
        put("videoRebuilds", videoRebuilds)
        put("maxTcpRetransmissions", maxTcpRetransmissions)
        put("timingErrors", timingErrors)
        put("quickConnectAction", quickConnectAction)
        put("outcome", outcome.name)
        put("disconnectReason", disconnectReason)
        put("highlights", JSONArray().apply { highlights.forEach { put(it) } })
    }

    companion object {
        fun fromJson(obj: JSONObject): TripHealthRecord? = runCatching {
            val outcomeName = obj.optString("outcome", TripOutcome.NORMAL.name)
            val outcome = TripOutcome.entries.firstOrNull { it.name == outcomeName } ?: TripOutcome.NORMAL
            val highlightsArr = obj.optJSONArray("highlights")
            val highlights = buildList {
                if (highlightsArr != null) {
                    for (i in 0 until highlightsArr.length()) {
                        val item = TripHealthFormatter.sanitizeSingleLine(highlightsArr.optString(i, ""), 64)
                        if (item.isNotBlank()) add(item)
                    }
                }
            }.take(5)
            TripHealthRecord(
                id = obj.getLong("id"),
                attemptId = obj.optLong("attemptId", 0L).coerceAtLeast(0L),
                startedAtMs = obj.optLong("startedAtMs", 0L),
                endedAtMs = obj.optLong("endedAtMs", 0L),
                durationSec = obj.optLong("durationSec", 0L).coerceAtLeast(0L),
                carName = TripHealthFormatter.sanitizeSingleLine(obj.optString("carName", "车机"), 40).ifBlank { "车机" },
                profileId = TripHealthFormatter.sanitizeSingleLine(obj.optString("profileId", ""), 32),
                brokerKind = obj.optString("brokerKind", ShellBrokerKind.None.name),
                connectLatencyMs = if (obj.isNull("connectLatencyMs")) null else obj.optLong("connectLatencyMs"),
                wifiBand = obj.optString("wifiBand", "未知"),
                wifiFrequencyMhz = if (obj.isNull("wifiFrequencyMhz")) null else obj.optInt("wifiFrequencyMhz"),
                had24GhzDegrade = obj.optBoolean("had24GhzDegrade", false),
                clusterStreamingSec = obj.optLong("clusterStreamingSec", 0L).coerceAtLeast(0L),
                clusterStandbySec = obj.optLong("clusterStandbySec", 0L).coerceAtLeast(0L),
                audioBoundaryFlushes = obj.optInt("audioBoundaryFlushes", 0).coerceAtLeast(0),
                audioRecoveryEvents = obj.optInt("audioRecoveryEvents", 0).coerceAtLeast(0),
                videoRebuilds = obj.optLong("videoRebuilds", 0L).coerceAtLeast(0L),
                maxTcpRetransmissions = obj.optLong("maxTcpRetransmissions", 0L).coerceAtLeast(0L),
                timingErrors = obj.optLong("timingErrors", 0L).coerceAtLeast(0L),
                quickConnectAction = TripHealthFormatter.sanitizeSingleLine(obj.optString("quickConnectAction", "未触发"), 32),
                outcome = outcome,
                disconnectReason = TripHealthFormatter.sanitizeSingleLine(obj.optString("disconnectReason", "正常结束"), 64)
                    .ifBlank { "正常结束" },
                highlights = highlights,
            )
        }.getOrNull()
    }
}

/** `CARPLUS-QC:` 日志事件解析结果（精确对齐 [OppoColorOsController] 真实输出）。 */
internal enum class QuickConnectLogEventKind {
    PAUSED,
    RESTORED,
    ALREADY_OFF,
    SKIPPED_OR_FAILED,
}

internal data class QuickConnectLogEvent(
    val attemptId: Long?,
    val kind: QuickConnectLogEventKind,
)

/** 格式化工具、输入脱敏与结构化诊断报告生成器（纯逻辑，支持 JVM 单元测试）。 */
object TripHealthFormatter {
    private val macRegex = Regex("""(?i)\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\b""")
    private val whitespaceRegex = Regex("""[\r\n\t\s]+""")

    /** 单行化、MAC 地址脱敏并限制长度，保证导出报告恒为紧凑单行字段且不超过 20 行。 */
    fun sanitizeSingleLine(raw: String, maxLen: Int): String {
        val masked = macRegex.replace(raw, "[MAC]")
        val collapsed = whitespaceRegex.replace(masked, " ").trim()
        return if (collapsed.length <= maxLen) collapsed else collapsed.take(maxLen)
    }

    internal fun parseQuickConnectLog(line: String): QuickConnectLogEvent? {
        if (!line.contains("CARPLUS-QC:")) return null
        val attemptId = parsePositiveLongAfter(line, "attempt=")
        return when {
            line.contains("已确认恢复 ") -> {
                val restored = parseLeadingCountAfter(line, "已确认恢复 ")
                if (restored > 0) QuickConnectLogEvent(attemptId, QuickConnectLogEventKind.RESTORED) else null
            }
            line.contains("已确认暂停 ") -> {
                val changed = parseLeadingCountAfter(line, "已确认暂停 ")
                val kind = if (changed > 0) QuickConnectLogEventKind.PAUSED else QuickConnectLogEventKind.SKIPPED_OR_FAILED
                QuickConnectLogEvent(attemptId, kind)
            }
            line.contains("当前已关闭") -> QuickConnectLogEvent(attemptId, QuickConnectLogEventKind.ALREADY_OFF)
            line.contains("跳过暂停") || line.contains("暂停超时") || line.contains("恢复异常") ->
                QuickConnectLogEvent(attemptId, QuickConnectLogEventKind.SKIPPED_OR_FAILED)
            else -> null
        }
    }

    private fun parseLeadingCountAfter(line: String, marker: String): Int {
        val idx = line.indexOf(marker)
        if (idx < 0) return 0
        val start = idx + marker.length
        var end = start
        while (end < line.length && line[end].isDigit()) end++
        if (end == start) return 0
        return line.substring(start, end).toIntOrNull()?.coerceAtLeast(0) ?: 0
    }

    private fun parsePositiveLongAfter(line: String, marker: String): Long? {
        val idx = line.indexOf(marker)
        if (idx < 0) return null
        val start = idx + marker.length
        var end = start
        while (end < line.length && line[end].isDigit()) end++
        if (end == start) return null
        return line.substring(start, end).toLongOrNull()?.takeIf { it > 0L }
    }

    fun outcomeLabel(outcome: TripOutcome): String = when (outcome) {
        TripOutcome.NORMAL -> "状态正常"
        TripOutcome.DEGRADED -> "存在降级"
        TripOutcome.FAILED -> "异常中断"
    }

    fun brokerLabel(brokerKind: String): String = when (brokerKind) {
        ShellBrokerKind.BuiltIn.name -> "内置引擎"
        "ExternalShizuku" -> "外部 Shizuku（历史）"
        else -> "未启用"
    }

    fun formatDuration(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val hours = safe / 3600L
        val minutes = (safe % 3600L) / 60L
        val secs = safe % 60L
        return when {
            hours > 0L -> "${hours}小时${minutes}分"
            minutes > 0L -> "${minutes}分${secs}秒"
            else -> "${secs}秒"
        }
    }

    fun formatLatency(latencyMs: Long?): String = when {
        latencyMs == null -> "未完成"
        latencyMs < 1_000L -> "${latencyMs}ms"
        else -> String.format(Locale.US, "%.1fs", latencyMs / 1000.0)
    }

    fun formatTimestamp(epochMs: Long): String {
        if (epochMs <= 0L) return "--"
        return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
    }

    fun formatDiagnosticReport(record: TripHealthRecord): String = buildString {
        appendLine("【Cockpit 单趟行程体检报告】")
        appendLine("时间：${formatTimestamp(record.startedAtMs)} ~ ${formatTimestamp(record.endedAtMs)}（耗时 ${formatDuration(record.durationSec)}）")
        appendLine("车机：${sanitizeSingleLine(record.carName, 40)}（档案=${sanitizeSingleLine(record.profileId.ifBlank { "default" }, 32)}）")
        appendLine("结论：${outcomeLabel(record.outcome)}（结束原因：${sanitizeSingleLine(record.disconnectReason, 64)}）")
        appendLine("建链耗时：${formatLatency(record.connectLatencyMs)} | 增强引擎：${brokerLabel(record.brokerKind)}")
        val freqText = record.wifiFrequencyMhz?.let { "${it}MHz" } ?: "未知"
        appendLine("Wi-Fi 频段：${record.wifiBand}（$freqText${if (record.had24GhzDegrade) "，曾降级2.4GHz" else ""}）")
        appendLine("仪表地图：推流 ${formatDuration(record.clusterStreamingSec)} / 待命复用 ${formatDuration(record.clusterStandbySec)}")
        appendLine("音频与画面：切App边界冲洗 ${record.audioBoundaryFlushes} 次 / 音频异常恢复 ${record.audioRecoveryEvents} 次 / 视频重建 ${record.videoRebuilds} 次")
        appendLine("链路健康：TCP 最大重传 ${record.maxTcpRetransmissions} / 车机心跳错误 ${record.timingErrors}")
        appendLine("OPPO 快连守卫：${sanitizeSingleLine(record.quickConnectAction, 32)}")
        if (record.highlights.isNotEmpty()) {
            val cleanHighlights = record.highlights.take(5).map { sanitizeSingleLine(it, 64) }.filter { it.isNotBlank() }
            if (cleanHighlights.isNotEmpty()) {
                appendLine("关注项：${cleanHighlights.joinToString("；")}")
            }
        }
    }.trimEnd()
}

internal data class SuppressedRetryEnd(
    val attemptId: Long,
    val endedAtMonoMs: Long,
    val quickConnectRestored: Boolean,
)

/**
 * 纯逻辑单趟行程状态机（支持本地 JVM 单元测试）：
 * - 以只读方式消费 `SessionSnapshot` 变更与轻量日志行，不介入核心投屏控制；
 * - 使用单调时钟累计时长与仪表推流时间，单次增量钳位至 15s 防止系统休眠漂移；
 * - 精准区分可恢复视频重建与最终 `videoStream == "FAILED"` / `activationFailure` / 心跳超时中断；
 * - 显式处理快速重试时 `connectionAttemptId` 变更（即使 `StateFlow` 合并了中间 `Idle` 也不混账）；
 * - 后台自动重试（`retry` / `wifi-loss-retry`）若从未建链成功，不单独生成失败行程卡，仅透传给快连回填协调器。
 */
internal class TripHealthTracker(
    private val onSuppressedRetryEnded: (SuppressedRetryEnd) -> Unit = {},
    private val onTripFinalized: (TripHealthRecord) -> Unit,
) {
    private class ActiveTrip(
        val id: Long,
        var attemptId: Long,
        var attemptSource: String,
        val startedAtWallMs: Long,
        val startedAtMonoMs: Long,
        var carName: String,
        var profileId: String,
        var brokerKind: ShellBrokerKind,
    ) {
        var everConnected: Boolean = false
        var connectLatencyMs: Long? = null
        var wifiFrequencyMhz: Int? = null
        var had24GhzDegrade: Boolean = false
        var clusterStreamingMs: Long = 0L
        var clusterStandbyMs: Long = 0L
        var lastClusterState: ClusterStreamState = ClusterStreamState.OFF
        var lastClusterSampleMonoMs: Long? = null

        var lastPipelineGen: Long = 0L
        var lastWrittenFrames: Long = 0L
        var accumVideoRebuilds: Long = 0L
        var currentGenVideoRebuilds: Long = 0L
        var accumTimingErrors: Long = 0L
        var currentGenTimingErrors: Long = 0L
        var maxTcpRetransmissions: Long = 0L
        var videoProjectionFailed: Boolean = false
        var endedWithVideoFailure: Boolean = false
        var videoFailureGen: Long = 0L
        var videoFailureWrittenFrames: Long = 0L
        var activationFailure: String? = null

        var audioBoundaryFlushes: Int = 0
        var audioRecoveryEvents: Int = 0
        val audioSkippedFramesByStream = HashMap<String, Long>()
        var quickConnectAction: String = "未触发"
        var disconnectHint: String? = null
    }

    private val lock = Any()
    private var active: ActiveTrip? = null
    private var lastTripId: Long = 0L

    private fun nextTripIdLocked(nowWallMs: Long): Long {
        val candidate = if (nowWallMs > lastTripId) nowWallMs else lastTripId + 1L
        lastTripId = candidate
        return candidate
    }

    fun hasActiveTrip(): Boolean = synchronized(lock) { active != null }

    fun activeAttemptId(): Long? = synchronized(lock) { active?.attemptId }

    fun onSnapshot(
        snapshot: SessionSnapshot,
        brokerKind: ShellBrokerKind,
        profileId: String,
        nowWallMs: Long,
        nowMonoMs: Long,
    ) {
        var suppressed: SuppressedRetryEnd? = null
        val finalized: TripHealthRecord? = synchronized(lock) {
            when (val link = snapshot.link) {
                is LinkState.Negotiating -> {
                    val cur = active
                    if (cur == null) {
                        active = newTripLocked(snapshot, brokerKind, profileId, nowWallMs, nowMonoMs, carName = null)
                        null
                    } else if (snapshot.connectionAttemptId > 0L && cur.attemptId > 0L &&
                        snapshot.connectionAttemptId != cur.attemptId
                    ) {
                        // 快速重试可能让 StateFlow 合并掉中间 Idle，按 attemptId 变更明确切分两趟
                        val elapsedMs = (nowMonoMs - cur.startedAtMonoMs).coerceAtLeast(0L)
                        val done = if (shouldSuppressUnconnectedRetryLocked(cur)) {
                            suppressed = suppressedRetryOfLocked(cur, nowMonoMs)
                            null
                        } else if (cur.everConnected || elapsedMs >= MIN_UNCONNECTED_DURATION_MS) {
                            finalizeLocked(cur, nowWallMs, nowMonoMs, failedReason = null)
                        } else {
                            null
                        }
                        active = newTripLocked(snapshot, brokerKind, profileId, nowWallMs, nowMonoMs, carName = null)
                        done
                    } else {
                        if (brokerKind != ShellBrokerKind.None) cur.brokerKind = brokerKind
                        if (snapshot.connectionAttemptId > 0L) cur.attemptId = snapshot.connectionAttemptId
                        if (cur.attemptSource.isBlank() && snapshot.connectionAttemptSource.isNotBlank()) {
                            cur.attemptSource = snapshot.connectionAttemptSource
                        }
                        null
                    }
                }

                is LinkState.Connected -> {
                    var done: TripHealthRecord? = null
                    val existing = active
                    val cur = if (existing == null) {
                        newTripLocked(snapshot, brokerKind, profileId, nowWallMs, nowMonoMs, carName = link.carName)
                            .also { active = it }
                    } else if (snapshot.connectionAttemptId > 0L && existing.attemptId > 0L &&
                        snapshot.connectionAttemptId != existing.attemptId
                    ) {
                        val elapsedMs = (nowMonoMs - existing.startedAtMonoMs).coerceAtLeast(0L)
                        if (shouldSuppressUnconnectedRetryLocked(existing)) {
                            suppressed = suppressedRetryOfLocked(existing, nowMonoMs)
                        } else if (existing.everConnected || elapsedMs >= MIN_UNCONNECTED_DURATION_MS) {
                            done = finalizeLocked(existing, nowWallMs, nowMonoMs, failedReason = null)
                        }
                        newTripLocked(snapshot, brokerKind, profileId, nowWallMs, nowMonoMs, carName = link.carName)
                            .also { active = it }
                    } else {
                        existing
                    }

                    if (!cur.everConnected) {
                        cur.everConnected = true
                        cur.connectLatencyMs = (nowMonoMs - cur.startedAtMonoMs).coerceAtLeast(0L)
                    }
                    if (link.carName.isNotBlank()) cur.carName = sanitizeCarName(link.carName, profileId)
                    if (brokerKind != ShellBrokerKind.None) cur.brokerKind = brokerKind
                    if (cur.attemptSource.isBlank() && snapshot.connectionAttemptSource.isNotBlank()) {
                        cur.attemptSource = snapshot.connectionAttemptSource
                    }
                    updateTelemetryLocked(cur, snapshot, nowMonoMs)
                    done
                }

                is LinkState.Stopping -> {
                    active?.let { cur ->
                        val p = snapshot.pipeline
                        if (p.videoStream == "FAILED") {
                            markVideoFailureLocked(cur, p.generation, maxOf(cur.lastWrittenFrames, p.writtenFrames))
                        }
                        if (!p.activationFailure.isNullOrBlank()) {
                            cur.activationFailure = p.activationFailure
                            recordFailureBaselineLocked(cur, p.generation, maxOf(cur.lastWrittenFrames, p.writtenFrames))
                        }
                        if (p.videoProjectionFailed) {
                            cur.videoProjectionFailed = true
                            recordFailureBaselineLocked(cur, p.generation, maxOf(cur.lastWrittenFrames, p.writtenFrames))
                        }
                        flushClusterLocked(cur, nowMonoMs, nextState = ClusterStreamState.OFF)
                    }
                    null
                }

                is LinkState.Failed -> {
                    val cur = active
                    if (cur != null) {
                        active = null
                        if (shouldSuppressUnconnectedRetryLocked(cur)) {
                            suppressed = suppressedRetryOfLocked(cur, nowMonoMs)
                            null
                        } else {
                            finalizeLocked(cur, nowWallMs, nowMonoMs, failedReason = link.reason)
                        }
                    } else {
                        null
                    }
                }

                is LinkState.Idle -> {
                    val cur = active
                    if (cur != null) {
                        active = null
                        val elapsedMs = (nowMonoMs - cur.startedAtMonoMs).coerceAtLeast(0L)
                        if (shouldSuppressUnconnectedRetryLocked(cur)) {
                            suppressed = suppressedRetryOfLocked(cur, nowMonoMs)
                            null
                        } else if (!cur.everConnected && elapsedMs < MIN_UNCONNECTED_DURATION_MS) {
                            null
                        } else {
                            finalizeLocked(cur, nowWallMs, nowMonoMs, failedReason = null)
                        }
                    } else {
                        null
                    }
                }
            }
        }
        if (suppressed != null) {
            onSuppressedRetryEnded(suppressed!!)
        }
        if (finalized != null) {
            onTripFinalized(finalized)
        }
    }

    fun onLogLine(line: String, nowMonoMs: Long = 0L): Boolean {
        if (line.isEmpty()) return false
        synchronized(lock) {
            val cur = active ?: return false
            val qcEvent = TripHealthFormatter.parseQuickConnectLog(line)
            if (qcEvent != null) {
                val matchesAttempt = qcEvent.attemptId == null || cur.attemptId <= 0L || qcEvent.attemptId == cur.attemptId
                if (matchesAttempt) {
                    when (qcEvent.kind) {
                        QuickConnectLogEventKind.RESTORED -> {
                            cur.quickConnectAction = when (cur.quickConnectAction) {
                                "已是关闭" -> "原已关闭，断连已开启"
                                else -> "已避让并恢复"
                            }
                        }
                        QuickConnectLogEventKind.PAUSED -> {
                            if (cur.quickConnectAction != "已避让并恢复") cur.quickConnectAction = "已避让"
                        }
                        QuickConnectLogEventKind.ALREADY_OFF -> {
                            if (cur.quickConnectAction == "未触发") cur.quickConnectAction = "已是关闭"
                        }
                        QuickConnectLogEventKind.SKIPPED_OR_FAILED -> {
                            if (cur.quickConnectAction == "未触发") cur.quickConnectAction = "未避让（跳过/失败）"
                        }
                    }
                }
                return matchesAttempt
            }

            when {
                line.contains("VIDEO: write failed:") ||
                    line.contains("VIDEO: keepAlive failed:") ||
                    line.contains("屏幕流写失败") ||
                    line.contains("屏幕保活写失败") -> {
                    markVideoFailureLocked(cur)
                }

                line.contains("AAC-REALTIME-FLUSH:") ||
                    line.contains("media boundary", ignoreCase = true) ||
                    line.contains("MEDIA-BOUNDARY") ||
                    line.contains("notifyMediaBoundary") -> {
                    cur.audioBoundaryFlushes++
                }

                line.contains("AUDIO-PACING:") -> {
                    // 仅统计真正影响听感的丢帧/入口过期/显著切帧（>=480帧=10ms）；
                    // 常态 recoveries 微调节拍（dropped=0, skipped=0）不计入异常。
                    val droppedDelta = parseNonNegativeLongField(line, "dropped_media_frames_delta=")
                    val expiredIngressDelta = parseNonNegativeLongField(line, "expired_media_ingress_frames_delta=")
                    val skippedTotal = parseNonNegativeLongField(line, "skipped_source_frames=")
                    val rtspKey = parseTokenField(line, "RTSP#") ?: "0"
                    val streamId = parseTokenField(line, "streamConnectionID=") ?: "default"
                    val streamKey = "$rtspKey|$streamId"
                    val prevSkipped = cur.audioSkippedFramesByStream[streamKey] ?: 0L
                    val skippedDelta = when {
                        skippedTotal > prevSkipped -> skippedTotal - prevSkipped
                        skippedTotal < prevSkipped -> skippedTotal // 同键计数器重建归零后按新值计
                        else -> 0L
                    }
                    cur.audioSkippedFramesByStream[streamKey] = skippedTotal
                    if (droppedDelta > 0L || expiredIngressDelta > 0L || skippedDelta >= AUDIO_AUDIBLE_SKIP_THRESHOLD_FRAMES) {
                        cur.audioRecoveryEvents++
                    }
                }

                line.contains("AUDIO-REOPEN") ||
                    line.contains("AUDIO-SILENCE") ||
                    line.contains("AAC-RECOVERY") ||
                    (line.contains("zeroFillTicks=") && parseNonNegativeLongField(line, "zeroFillTicks=") > 0L) -> {
                    cur.audioRecoveryEvents++
                }

                line.contains("用户断开") -> cur.disconnectHint = "主动断开"
                line.contains("下车") || line.contains("ACL 断开") -> cur.disconnectHint = "下车蓝牙断开"
                line.contains("控制保活失败") || line.contains("FeedbackFailed") -> cur.disconnectHint = "车机心跳超时"
                line.contains("Wi-Fi") && line.contains("断开") && cur.disconnectHint == null -> {
                    cur.disconnectHint = "Wi-Fi 热点断开"
                }
            }
            @Suppress("UNUSED_EXPRESSION")
            nowMonoMs
            return true
        }
    }

    private fun newTripLocked(
        snapshot: SessionSnapshot,
        brokerKind: ShellBrokerKind,
        profileId: String,
        nowWallMs: Long,
        nowMonoMs: Long,
        carName: String?,
    ): ActiveTrip = ActiveTrip(
        id = nextTripIdLocked(nowWallMs),
        attemptId = snapshot.connectionAttemptId,
        attemptSource = snapshot.connectionAttemptSource,
        startedAtWallMs = nowWallMs,
        startedAtMonoMs = nowMonoMs,
        carName = sanitizeCarName(carName ?: snapshot.targetCar, profileId),
        profileId = profileId,
        brokerKind = brokerKind,
    )

    private fun shouldSuppressUnconnectedRetryLocked(cur: ActiveTrip): Boolean =
        !cur.everConnected && isBackgroundReconnectSource(cur.attemptSource)

    private fun suppressedRetryOfLocked(cur: ActiveTrip, nowMonoMs: Long): SuppressedRetryEnd =
        SuppressedRetryEnd(
            attemptId = cur.attemptId,
            endedAtMonoMs = nowMonoMs,
            quickConnectRestored = cur.quickConnectAction == "已避让并恢复" ||
                cur.quickConnectAction == "原已关闭，断连已开启",
        )

    private fun recordFailureBaselineLocked(
        cur: ActiveTrip,
        generation: Long = cur.lastPipelineGen,
        writtenFrames: Long = cur.lastWrittenFrames,
    ) {
        val gen = maxOf(cur.lastPipelineGen, generation)
        if (gen > cur.videoFailureGen) {
            cur.videoFailureGen = gen
            cur.videoFailureWrittenFrames = writtenFrames.coerceAtLeast(0L)
        } else if (gen == cur.videoFailureGen) {
            cur.videoFailureWrittenFrames = maxOf(cur.videoFailureWrittenFrames, writtenFrames)
        }
    }

    private fun markVideoFailureLocked(
        cur: ActiveTrip,
        generation: Long = cur.lastPipelineGen,
        writtenFrames: Long = cur.lastWrittenFrames,
    ) {
        cur.endedWithVideoFailure = true
        recordFailureBaselineLocked(cur, generation, writtenFrames)
    }

    private fun updateTelemetryLocked(cur: ActiveTrip, snapshot: SessionSnapshot, nowMonoMs: Long) {
        val freq = snapshot.wifiFrequencyMhz
        if (freq != null && freq > 0) {
            cur.wifiFrequencyMhz = freq
            if (freq < 5000) cur.had24GhzDegrade = true
        }
        val p = snapshot.pipeline
        val effectiveFrames = if (p.generation == cur.lastPipelineGen || cur.lastPipelineGen == 0L) {
            maxOf(cur.lastWrittenFrames, p.writtenFrames)
        } else {
            p.writtenFrames
        }
        if (p.videoStream == "FAILED") {
            markVideoFailureLocked(cur, p.generation, effectiveFrames)
        }
        if (!p.activationFailure.isNullOrBlank()) {
            cur.activationFailure = p.activationFailure
            recordFailureBaselineLocked(cur, p.generation, effectiveFrames)
        }
        if (p.videoProjectionFailed) {
            cur.videoProjectionFailed = true
            recordFailureBaselineLocked(cur, p.generation, effectiveFrames)
        }
        if (p.active) {
            if (p.generation > 0L) {
                if (cur.lastPipelineGen > 0L && p.generation != cur.lastPipelineGen) {
                    cur.accumVideoRebuilds += cur.currentGenVideoRebuilds
                    cur.accumTimingErrors += cur.currentGenTimingErrors
                    cur.currentGenVideoRebuilds = 0L
                    cur.currentGenTimingErrors = 0L
                    cur.lastWrittenFrames = 0L
                }
                cur.lastPipelineGen = p.generation
                cur.currentGenVideoRebuilds = maxOf(cur.currentGenVideoRebuilds, p.rebuilds)
                cur.currentGenTimingErrors = maxOf(cur.currentGenTimingErrors, p.timingSendErrors + p.timingReceiveErrors)
            }
            val recoveredLiveVideo = p.videoStream == "READY" &&
                !p.videoProjectionFailed &&
                p.activationFailure.isNullOrBlank() && (
                (p.generation > cur.videoFailureGen) ||
                    (p.generation == cur.videoFailureGen && p.writtenFrames > cur.videoFailureWrittenFrames)
                )
            if (recoveredLiveVideo) {
                // 新代次或同代次后续写出新帧确认已恢复正常推流时，清除此前可恢复的旧失败标记（保留重建/错误计数）
                cur.endedWithVideoFailure = false
                cur.activationFailure = null
                cur.videoProjectionFailed = false
            }
            cur.lastWrittenFrames = maxOf(cur.lastWrittenFrames, p.writtenFrames)
            val retrans = p.tcpRetransmissions ?: 0L
            if (retrans > cur.maxTcpRetransmissions) cur.maxTcpRetransmissions = retrans
            flushClusterLocked(cur, nowMonoMs, nextState = p.clusterStreamState)
        } else {
            flushClusterLocked(cur, nowMonoMs, nextState = ClusterStreamState.OFF)
        }
    }

    private fun flushClusterLocked(cur: ActiveTrip, nowMonoMs: Long, nextState: ClusterStreamState) {
        val prevSample = cur.lastClusterSampleMonoMs
        if (prevSample != null && nowMonoMs > prevSample) {
            val delta = (nowMonoMs - prevSample).coerceAtMost(MAX_CLUSTER_SAMPLE_DELTA_MS)
            when (cur.lastClusterState) {
                ClusterStreamState.STREAMING -> cur.clusterStreamingMs += delta
                ClusterStreamState.STANDBY -> cur.clusterStandbyMs += delta
                else -> Unit
            }
        }
        cur.lastClusterState = nextState
        cur.lastClusterSampleMonoMs = nowMonoMs
    }

    private fun finalizeLocked(
        cur: ActiveTrip,
        nowWallMs: Long,
        nowMonoMs: Long,
        failedReason: String?,
    ): TripHealthRecord {
        flushClusterLocked(cur, nowMonoMs, nextState = ClusterStreamState.OFF)
        val durationSec = ((nowMonoMs - cur.startedAtMonoMs).coerceAtLeast(0L) + 500L) / 1_000L
        val totalVideoRebuilds = cur.accumVideoRebuilds + cur.currentGenVideoRebuilds
        val totalTimingErrors = cur.accumTimingErrors + cur.currentGenTimingErrors
        val wifiBand = when {
            cur.wifiFrequencyMhz == null -> "未知"
            cur.wifiFrequencyMhz!! > 5925 -> "6GHz"
            cur.wifiFrequencyMhz!! >= 5000 -> "5GHz"
            else -> "2.4GHz"
        }

        val fatalVideoFailure = cur.videoProjectionFailed || cur.endedWithVideoFailure
        val fatalActivation = !cur.activationFailure.isNullOrBlank()
        val fatalHeartbeat = cur.disconnectHint == "车机心跳超时"

        val highlights = buildList {
            if (!cur.everConnected) add("未完成车机建链")
            if (fatalVideoFailure) add("视频推流通道异常中断")
            if (fatalActivation) add("激活失败：${TripHealthFormatter.sanitizeSingleLine(cur.activationFailure.orEmpty(), 48)}")
            if (cur.had24GhzDegrade) add("出现 2.4GHz 频段降级")
            if (totalTimingErrors > 0L || fatalHeartbeat) {
                add(if (totalTimingErrors > 0L) "车机心跳异常 $totalTimingErrors 次" else "车机心跳保活超时")
            }
            if (cur.maxTcpRetransmissions >= TCP_RETRANS_WARN_THRESHOLD) {
                add("Wi-Fi TCP 重传偏高（${cur.maxTcpRetransmissions}）")
            }
            if (totalVideoRebuilds >= VIDEO_REBUILD_WARN_THRESHOLD) {
                add("视频通道重建 $totalVideoRebuilds 次")
            }
            if (cur.audioRecoveryEvents >= AUDIO_RECOVERY_WARN_THRESHOLD) {
                add("音频异常恢复 ${cur.audioRecoveryEvents} 次")
            }
            if (cur.brokerKind == ShellBrokerKind.None && cur.profileId == HeadUnitProfiles.BMW_ID85.id) {
                add("未启用增强引擎（无仪表/快连守卫）")
            }
        }.map { TripHealthFormatter.sanitizeSingleLine(it, 64) }.filter { it.isNotBlank() }.take(5)

        val outcome = when {
            !cur.everConnected || failedReason != null || fatalVideoFailure || fatalActivation || fatalHeartbeat ->
                TripOutcome.FAILED
            cur.had24GhzDegrade ||
                totalTimingErrors > 0L ||
                cur.maxTcpRetransmissions >= TCP_RETRANS_WARN_THRESHOLD ||
                totalVideoRebuilds >= VIDEO_REBUILD_WARN_THRESHOLD ||
                cur.audioRecoveryEvents >= AUDIO_RECOVERY_WARN_THRESHOLD ||
                (cur.brokerKind == ShellBrokerKind.None && cur.profileId == HeadUnitProfiles.BMW_ID85.id) ->
                TripOutcome.DEGRADED
            else -> TripOutcome.NORMAL
        }

        val rawReason = when {
            !failedReason.isNullOrBlank() -> failedReason
            fatalActivation -> cur.activationFailure!!
            fatalVideoFailure -> "视频推流异常中断"
            !cur.everConnected -> cur.disconnectHint ?: "建链中途取消"
            cur.disconnectHint != null -> cur.disconnectHint!!
            else -> "正常结束"
        }
        val disconnectReason = TripHealthFormatter.sanitizeSingleLine(rawReason, 64).ifBlank { "正常结束" }

        return TripHealthRecord(
            id = cur.id,
            attemptId = cur.attemptId.coerceAtLeast(0L),
            startedAtMs = cur.startedAtWallMs,
            endedAtMs = nowWallMs.coerceAtLeast(cur.startedAtWallMs),
            durationSec = durationSec,
            carName = sanitizeCarName(cur.carName, cur.profileId),
            profileId = TripHealthFormatter.sanitizeSingleLine(cur.profileId, 32),
            brokerKind = cur.brokerKind.name,
            connectLatencyMs = cur.connectLatencyMs,
            wifiBand = wifiBand,
            wifiFrequencyMhz = cur.wifiFrequencyMhz,
            had24GhzDegrade = cur.had24GhzDegrade,
            clusterStreamingSec = cur.clusterStreamingMs / 1_000L,
            clusterStandbySec = cur.clusterStandbyMs / 1_000L,
            audioBoundaryFlushes = cur.audioBoundaryFlushes,
            audioRecoveryEvents = cur.audioRecoveryEvents,
            videoRebuilds = totalVideoRebuilds,
            maxTcpRetransmissions = cur.maxTcpRetransmissions,
            timingErrors = totalTimingErrors,
            quickConnectAction = cur.quickConnectAction,
            outcome = outcome,
            disconnectReason = disconnectReason,
            highlights = highlights,
        )
    }

    private fun sanitizeCarName(raw: String?, profileId: String): String {
        val clean = raw?.let { TripHealthFormatter.sanitizeSingleLine(it, 40) }.orEmpty()
        return clean.ifBlank { defaultCarLabel(profileId) }
    }

    private fun parseNonNegativeLongField(line: String, prefix: String): Long {
        val idx = line.indexOf(prefix)
        if (idx < 0) return 0L
        val start = idx + prefix.length
        var end = start
        while (end < line.length && line[end].isDigit()) end++
        if (end == start) return 0L
        return line.substring(start, end).toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    }

    private fun parseTokenField(line: String, prefix: String): String? {
        val idx = line.indexOf(prefix)
        if (idx < 0) return null
        val start = idx + prefix.length
        var end = start
        while (end < line.length && !line[end].isWhitespace()) end++
        return if (end > start) line.substring(start, end) else null
    }

    private fun defaultCarLabel(profileId: String): String =
        if (profileId == HeadUnitProfiles.BMW_ID85.id) "BMW iDrive 8.5" else "车机"

    internal companion object {
        const val MIN_UNCONNECTED_DURATION_MS = 2_000L
        const val MAX_CLUSTER_SAMPLE_DELTA_MS = 15_000L
        const val TCP_RETRANS_WARN_THRESHOLD = 10L
        const val VIDEO_REBUILD_WARN_THRESHOLD = 3L
        const val AUDIO_RECOVERY_WARN_THRESHOLD = 3
        /** 单窗口跳过源帧达到 480 帧（48kHz 下 10ms）才计为一次可感知音频切帧事件。 */
        const val AUDIO_AUDIBLE_SKIP_THRESHOLD_FRAMES = 480L

        fun isBackgroundReconnectSource(source: String): Boolean =
            source == "retry" || source == "wifi-loss-retry"
    }
}
