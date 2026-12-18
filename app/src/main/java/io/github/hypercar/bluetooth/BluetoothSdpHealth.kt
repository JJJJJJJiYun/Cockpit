package io.github.hypercar.bluetooth

import java.util.ArrayDeque
import java.util.Locale

/** 蓝牙 SDP 原地软刷新的明确结果，区分发起重建与各类拒绝/中止原因。 */
enum class BluetoothSdpRefreshResult(
    val initiated: Boolean,
    val diagnosticReason: String,
) {
    INITIATED(true, "initiated"),
    REJECTED_NOT_RUNNING(false, "not_running"),
    REJECTED_BT_UNAVAILABLE(false, "bt_unavailable"),
    REJECTED_ACTIVE_SESSION(false, "active_or_pending_session"),
    REJECTED_COOLDOWN(false, "cooldown"),
    REJECTED_NO_BASELINE(false, "no_fresh_baseline"),
    REJECTED_STILL_FRESH(false, "still_fresh"),
    REJECTED_GUARD(false, "caller_guard_expired"),
    ABORTED_LIFECYCLE(false, "aborted_during_settle"),
}

/**
 * 蓝牙 SDP 监听长闲置（如隔夜 ColorOS 深睡冻结）软刷新策略。
 *
 * 所有时间戳必须来自包含深度休眠的单调时钟（`SystemClock.elapsedRealtime()`），
 * 否则夜间 8–10 小时息屏休眠不会被计入闲置时长。
 */
internal object BluetoothSdpRefreshPolicy {
    /** 连续闲置满 2 小时才视为隔夜/长停老化，白天短间隔上下车不触发刷新。 */
    const val STALE_LISTENER_AGE_MS = 2L * 60L * 60L * 1000L

    /** 常规长闲置刷新冷却时间，防止多次唤醒抖动。 */
    const val STALE_REFRESH_COOLDOWN_MS = 60_000L

    /** 连续短时 ACL 闪断自愈的刷新冷却时间。 */
    const val EMERGENCY_REFRESH_COOLDOWN_MS = 30_000L

    /** 用户在首页主动点击「手动刷新蓝牙通道」时的最小防连点冷却。 */
    const val MANUAL_REFRESH_COOLDOWN_MS = 5_000L

    /** 关闭旧监听 socket 后等待系统蓝牙栈释放 SDP 句柄的短暂间隔。 */
    const val REBIND_SETTLE_DELAY_MS = 150L

    data class Decision(
        val result: BluetoothSdpRefreshResult,
        val ageMs: Long,
    ) {
        val shouldRefresh: Boolean get() = result == BluetoothSdpRefreshResult.INITIATED
        val reason: String get() = result.diagnosticReason
    }

    /** BMW CAFF 探测仅在实际进入 SDP/拨号且尚未结束时阻塞刷新；等待态或已结束不阻塞。 */
    fun isBmwProbeInFlight(attempted: Boolean, finished: Boolean): Boolean = attempted && !finished

    /** Wi-Fi/AirPlay 保护：仅阻止流式、AirPlay 传输、待确认/已发布的 Wi-Fi ctrl 邀请或本轮实收热点凭据；不阻断预绑旧热点的无邀请等待态。 */
    fun hasLiveWifiOrAirPlayHandoff(
        streaming: Boolean,
        hasAirPlayTransport: Boolean,
        hasCtrlInvite: Boolean,
        hasRoundAnnouncedHotspot: Boolean,
    ): Boolean = streaming || hasAirPlayTransport || hasCtrlInvite || hasRoundAnnouncedHotspot

    /** 校验手动刷新绑定的告警轮次与设备身份仍与当前快照一致（同轮换车或告警已被清除/替换时返回 false）。 */
    fun matchesExpectedBounceAlert(
        expectedAttempt: Long,
        expectedPeer: String?,
        currentAttempt: Long,
        currentAlertAttempt: Long?,
        currentAlertPeer: String?,
    ): Boolean {
        if (currentAttempt != expectedAttempt) return false
        if (expectedPeer == null) return true
        return currentAlertAttempt == expectedAttempt &&
            currentAlertPeer != null &&
            currentAlertPeer.equals(expectedPeer, ignoreCase = true)
    }

    fun evaluate(
        running: Boolean,
        hasBlockingSessionState: Boolean,
        lastFreshAtElapsedMs: Long,
        lastRefreshAtElapsedMs: Long,
        nowElapsedMs: Long,
        minAgeMs: Long = STALE_LISTENER_AGE_MS,
        cooldownMs: Long = STALE_REFRESH_COOLDOWN_MS,
        force: Boolean = false,
    ): Decision {
        val ageMs = if (lastFreshAtElapsedMs > 0L && nowElapsedMs >= lastFreshAtElapsedMs) {
            nowElapsedMs - lastFreshAtElapsedMs
        } else {
            0L
        }
        if (!running) {
            return Decision(BluetoothSdpRefreshResult.REJECTED_NOT_RUNNING, ageMs)
        }
        if (hasBlockingSessionState) {
            return Decision(BluetoothSdpRefreshResult.REJECTED_ACTIVE_SESSION, ageMs)
        }
        if (lastRefreshAtElapsedMs > 0L && nowElapsedMs >= lastRefreshAtElapsedMs) {
            val sinceRefresh = nowElapsedMs - lastRefreshAtElapsedMs
            if (sinceRefresh < cooldownMs) {
                return Decision(BluetoothSdpRefreshResult.REJECTED_COOLDOWN, ageMs)
            }
        }
        if (!force) {
            if (lastFreshAtElapsedMs <= 0L) {
                return Decision(BluetoothSdpRefreshResult.REJECTED_NO_BASELINE, 0L)
            }
            if (ageMs < minAgeMs) {
                return Decision(BluetoothSdpRefreshResult.REJECTED_STILL_FRESH, ageMs)
            }
        }
        return Decision(BluetoothSdpRefreshResult.INITIATED, ageMs)
    }

    /**
     * 执行两阶段无锁间隔的 SDP 原地重建编排：
     * 阶段 1（锁内）校验前置条件、调用方守卫与冷却并预订新代次；
     * 锁外关闭旧监听/标记并等待句柄释放；
     * 阶段 2（锁内）复核生命周期、代次与调用方守卫，只有均成立时才启动新监听。
     * 注意：若阶段 2 因调用方守卫失效而中止，但监听本身仍处于运行态且代次未变，
     * 仍需恢复监听（避免将运行中的服务留在无 worker 悬空态）。
     */
    fun <T> executeTwoPhaseRefresh(
        reserve: () -> Pair<BluetoothSdpRefreshResult, T?>,
        closeAndSettle: (T) -> Unit,
        relaunch: (T) -> BluetoothSdpRefreshResult,
    ): BluetoothSdpRefreshResult {
        val (reserveResult, reservation) = reserve()
        if (reserveResult != BluetoothSdpRefreshResult.INITIATED || reservation == null) {
            return reserveResult
        }
        closeAndSettle(reservation)
        return relaunch(reservation)
    }
}

/**
 * 检测「车机蓝牙 ACL 连续短时闪断（0.2–2.0s 内即踢断、且无任何 iAP2/AirPlay 建立）」异常。
 *
 * 实车特征（BMW M2 ID8.5 + ColorOS 17）：隔夜 SDP 失步或车机蓝牙半配对异常时，
 * 车机会在十几秒内连续发起 3–6 次不足 1.5s 的 ACL 连入随即断开，全程零 iAP2 会话。
 * 正常二次上车交棒或已建联会话不会触发。
 */
internal class BluetoothAclBounceDetector(
    private val maxShortAclDurationMs: Long = MAX_SHORT_ACL_DURATION_MS,
    private val windowMs: Long = WINDOW_MS,
    private val triggerCount: Int = TRIGGER_COUNT,
    private val autoRefreshCooldownMs: Long = AUTO_REFRESH_COOLDOWN_MS,
) {
    companion object {
        const val MAX_SHORT_ACL_DURATION_MS = 2_000L
        const val WINDOW_MS = 20_000L
        const val TRIGGER_COUNT = 3
        const val AUTO_REFRESH_COOLDOWN_MS = BluetoothSdpRefreshPolicy.EMERGENCY_REFRESH_COOLDOWN_MS
    }

    data class Assessment(
        val detected: Boolean,
        val peer: String,
        val count: Int,
        val shouldAutoRefreshSdp: Boolean,
    )

    private val lastConnectedAt = mutableMapOf<String, Long>()
    private val shortDrops = mutableMapOf<String, ArrayDeque<Long>>()
    private var lastAutoRefreshAt = 0L

    private fun normalize(peer: String): String = peer.trim().uppercase(Locale.US)

    /** 重复的 ACL_CONNECTED 广播保留首次连上时间，避免将长连接误判成短连接。 */
    @Synchronized
    fun onAclConnected(peer: String, nowElapsedMs: Long) {
        val key = normalize(peer)
        if (key.isEmpty()) return
        lastConnectedAt.putIfAbsent(key, nowElapsedMs)
    }

    @Synchronized
    fun onAclDisconnected(
        peer: String,
        nowElapsedMs: Long,
        hasAcceptedIap2ThisRound: Boolean,
        hasAirPlayOrStreaming: Boolean,
    ): Assessment {
        val key = normalize(peer)
        if (key.isEmpty()) {
            return Assessment(detected = false, peer = "", count = 0, shouldAutoRefreshSdp = false)
        }
        val connectedAt = lastConnectedAt.remove(key)
        if (hasAcceptedIap2ThisRound || hasAirPlayOrStreaming) {
            shortDrops.remove(key)
            return Assessment(detected = false, peer = key, count = 0, shouldAutoRefreshSdp = false)
        }
        if (connectedAt == null) {
            return Assessment(detected = false, peer = key, count = 0, shouldAutoRefreshSdp = false)
        }
        val durationMs = nowElapsedMs - connectedAt
        if (durationMs !in 0L..maxShortAclDurationMs) {
            return Assessment(detected = false, peer = key, count = 0, shouldAutoRefreshSdp = false)
        }
        val drops = shortDrops.getOrPut(key) { ArrayDeque() }
        // 防御性清理非单调时间戳或超窗记录（含精确 20s 边界）
        while (drops.isNotEmpty() && (drops.peekFirst()!! > nowElapsedMs || nowElapsedMs - drops.peekFirst()!! > windowMs)) {
            drops.removeFirst()
        }
        drops.addLast(nowElapsedMs)
        val count = drops.size
        if (count < triggerCount) {
            return Assessment(detected = false, peer = key, count = count, shouldAutoRefreshSdp = false)
        }
        val canAutoRefresh = lastAutoRefreshAt == 0L ||
            nowElapsedMs < lastAutoRefreshAt ||
            nowElapsedMs - lastAutoRefreshAt >= autoRefreshCooldownMs
        return Assessment(
            detected = true,
            peer = key,
            count = count,
            shouldAutoRefreshSdp = canAutoRefresh,
        )
    }

    /** 仅在实际发起自动 SDP 刷新成功后才记入冷却，避免被临时拒绝时白白消耗 30s 窗口。 */
    @Synchronized
    fun markAutoRefreshInitiated(nowElapsedMs: Long) {
        lastAutoRefreshAt = nowElapsedMs
    }

    /** 收到真实 iAP2 会话接入时清空当前闪断滑窗，保留自动刷新冷却防止抖动。 */
    @Synchronized
    fun onIap2Accepted() {
        lastConnectedAt.clear()
        shortDrops.clear()
    }

    /** 切换目标、新起会话或连接成功后清理状态。 */
    @Synchronized
    fun reset() {
        lastConnectedAt.clear()
        shortDrops.clear()
    }
}
