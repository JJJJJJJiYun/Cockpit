package io.github.cockpit.session

import io.github.cockpit.headunit.HeadUnitProfiles

/**
 * 宝马 MGU（bmw_id85）对端主动关闭 RTSP 通道时的断连清理与重连抑制策略。
 *
 * - 仅在 bmw_id85、非手动优雅停机（!graceful）且非确认 Wi-Fi 丢失（!wifiLost）的前提下，
 *   对 Rust RtspEndCause 产出的 5 类对端关闭原因统一释放热点租约并跳过 2 秒自动反扑重连，
 *   保留被动蓝牙 SDP 待机监听；
 * - 若具体原因为「控制保活失败」（典型如进车库 5GHz 掉频黑洞），额外下发
 *   `skipPinnedApOnNextJoin = true`，指导下一轮短窗口重连跳过锁死旧 5GHz BSSID 的 4 秒盲等；
 * - 行车途中确认 Wi-Fi 丢失（wifiLost == true）保持原有 wifi-loss-retry 恢复路径；
 * - 非宝马车型保持原有策略（仅「控制保活失败」强制重置热点租约，不抑制自动重连）。
 */
internal object BmwPeerDisconnectPolicy {
    data class Decision(
        val forceResetWifiLease: Boolean,
        val wifiLeaseResetCause: String?,
        val suppressAutoReconnect: Boolean,
        val skipPinnedApOnNextJoin: Boolean = false,
    )

    private const val FEEDBACK_FAILED = "控制保活失败"

    private val BMW_PEER_END_REASONS = setOf(
        "事件通道关闭",
        "控制通道关闭",
        FEEDBACK_FAILED,
        "车机主动结束",
        "车机请求结束，应答未完成",
    )

    fun decide(
        profileId: String,
        reason: String,
        graceful: Boolean,
        wifiLost: Boolean,
    ): Decision {
        val isFeedbackFailed = reason == FEEDBACK_FAILED
        val isBmwPeerClose = profileId == HeadUnitProfiles.BMW_ID85.id &&
            !graceful &&
            !wifiLost &&
            reason in BMW_PEER_END_REASONS
        val forceResetWifiLease = isFeedbackFailed || isBmwPeerClose
        val wifiLeaseResetCause = when {
            !forceResetWifiLease -> null
            isFeedbackFailed -> "控制保活超时断连（车机 RTSP 疑似卡死）"
            else -> "宝马车机主动关闭通道（$reason）"
        }
        return Decision(
            forceResetWifiLease = forceResetWifiLease,
            wifiLeaseResetCause = wifiLeaseResetCause,
            suppressAutoReconnect = isBmwPeerClose,
            skipPinnedApOnNextJoin = isBmwPeerClose && isFeedbackFailed,
        )
    }

    /**
     * 「跳过锁死旧 5GHz BSSID」短窗口状态机。
     *
     * 仅由宝马「控制保活失败」断连触发登记，有效期 [TTL_MS]（120 秒）：
     * - 有效期内允许同一轮重连（含缓存抢跑让路后再走现场凭据入网）跳过锁死已掉频的旧 5GHz AP，
     *   避免白等 4 秒；
     * - 若登记时记录了车机 MAC，则不会影响其他车辆的入网；
     * - 过期、手动断开或成功入网绑定后立即 [clear]，绝不影响正常上车的 5GHz 定向秒连。
     */
    class PinnedApSkipWindow(private val ttlMs: Long = TTL_MS) {
        private var armedPeer: String? = null
        private var armedAtMonoMs: Long? = null

        @Synchronized
        fun arm(peer: String?, nowMonoMs: Long) {
            armedPeer = normalizePeer(peer)
            armedAtMonoMs = nowMonoMs
        }

        @Synchronized
        fun shouldSkip(peer: String?, nowMonoMs: Long): Boolean {
            val armedAt = armedAtMonoMs ?: return false
            val elapsed = nowMonoMs - armedAt
            if (elapsed !in 0L..ttlMs) {
                clear()
                return false
            }
            val expected = armedPeer
            val actual = normalizePeer(peer)
            return expected == null || actual == null || expected.equals(actual, ignoreCase = true)
        }

        @Synchronized
        fun clear() {
            armedPeer = null
            armedAtMonoMs = null
        }

        companion object {
            const val TTL_MS = 120_000L

            private val RECEIVER_KEY_REGEX = Regex("bt_[0-9a-f]{12}")

            internal fun normalizePeer(peer: String?): String? {
                val trimmed = peer?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                PairingEvidence.receiverKey(trimmed)?.let { return it }
                val lower = trimmed.lowercase(java.util.Locale.ROOT)
                val encoded = if (lower.contains(":bt_")) "bt_${lower.substringAfter(":bt_")}" else lower
                if (RECEIVER_KEY_REGEX.matches(encoded)) return encoded
                return lower
            }
        }
    }
}
