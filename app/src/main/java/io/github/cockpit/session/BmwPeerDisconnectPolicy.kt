package io.github.cockpit.session

import io.github.cockpit.headunit.HeadUnitProfiles

/**
 * 宝马 MGU（bmw_id85）对端主动关闭 RTSP 通道时的断连清理与重连抑制策略。
 *
 * - 仅在 bmw_id85、非手动优雅停机（!graceful）且非确认 Wi-Fi 丢失（!wifiLost）的前提下，
 *   对 Rust RtspEndCause 产出的 5 类对端关闭原因统一释放热点租约并跳过 2 秒自动反扑重连，
 *   保留被动蓝牙 SDP 待机监听；
 * - 行车途中确认 Wi-Fi 丢失（wifiLost == true）保持原有 wifi-loss-retry 恢复路径；
 * - 非宝马车型保持原有策略（仅「控制保活失败」强制重置热点租约，不抑制自动重连）。
 */
internal object BmwPeerDisconnectPolicy {
    data class Decision(
        val forceResetWifiLease: Boolean,
        val wifiLeaseResetCause: String?,
        val suppressAutoReconnect: Boolean,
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
        )
    }
}
