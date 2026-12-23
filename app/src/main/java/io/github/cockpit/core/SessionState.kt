package io.github.cockpit.core

import io.github.cockpit.headunit.ProfileBlockReason
import io.github.cockpit.settings.VideoReceiverTarget
import io.github.cockpit.settings.VideoSourceStatus

private const val LOG_KEEP_LINES = 1600

/**
 * 会话状态模型 —— UI（Compose）与 Orchestrator 之间的唯一契约。
 *
 * 本项目只保留 CarPlay 一条链路：蓝牙 iAP2 协商 → AirPlay 会话 → 屏幕/音频推流。
 * 车机上的画面由本机自绘界面（自采自编）产生。
 */
sealed interface LinkState {
    /** 未连接（首页大卡：待机态）。 */
    data object Idle : LinkState

    /** 协商进行中，[step] 为当前步骤的人话描述（秒连链路的可视化）。 */
    data class Negotiating(val step: String) : LinkState

    /** 控制会话已激活；媒体通道需独立检查，不表示车机已显示或喇叭已出声。 */
    data class Connected(val carName: String, val sinceMillis: Long, val fallbackProfileId: String? = null) : LinkState

    /** 失败：[reason] 人话原因，[recoverable] 是否可自动重试。 */
    data class Failed(val reason: String, val recoverable: Boolean = true, val profileBlock: ProfileBlockReason? = null) : LinkState

    data object Stopping : LinkState
}

/** 视频通路统计（自绘界面自采自编，帧率 = 我们的编码帧率）。 */
data class VideoStats(
    val fps: Int = 0,
    val frames: Long = 0,
    val kbps: Long = 0,
    val resolution: String = "",
)

/** 音频通路统计。 */
data class AudioStats(
    val playing: Boolean = false,
    val ducking: Boolean = false,
)

data class ReceiverPairingRecovery(val attempt: Long, val receiver: String?, val name: String?) {
    companion object {
        internal fun isIdentityFailure(reason: String) =
            reason == "invalid receiver identity proof" || reason == "pair-setup: saved receiver public key mismatch"
    }
}

/** 闪断自愈告警卡的蓝牙 SDP 刷新来源状态。 */
enum class BluetoothBounceRefreshState {
    NONE,
    AUTO_INITIATED,
    MANUAL_INITIATED,
}

/** 车机蓝牙短时连续闪断自愈与防误删提醒。 */
data class BluetoothBounceAlert(
    val attempt: Long,
    val peer: String,
    val name: String,
    val count: Int,
    val refreshState: BluetoothBounceRefreshState = BluetoothBounceRefreshState.NONE,
)

/** UI 快照：Repo 每次变更推送给 Compose。 */
data class SessionSnapshot(
    /** Connection attempt rendered by the UI; stop actions must target this exact attempt. */
    val connectionAttemptId: Long = 0L,
    /** Connection attempt origin (e.g. "manual", "acl", "retry", "wifi-loss-retry"). */
    val connectionAttemptSource: String = "",
    val pipeline: PipelineDiagnostics = PipelineDiagnostics(),
    val link: LinkState = LinkState.Idle,
    val video: VideoStats = VideoStats(),
    val videoSourceStatus: VideoSourceStatus? = null,
    val receiverVideoTarget: VideoReceiverTarget? = null,
    val audio: AudioStats = AudioStats(),
    /** 当前已绑定车机热点的 Wi-Fi 频率（MHz，如 5785 / 2462；未绑定时为 null）。 */
    val wifiFrequencyMhz: Int? = null,
    /** 仪表地图显示源是否已发现并就绪（OPPO Car+ / CarWith / CarLife+）。 */
    val clusterMapReady: Boolean = false,
    /** 当前会话是否启用了仪表地图通道。 */
    val clusterMapEnabled: Boolean = false,
    val shizukuReady: Boolean = false,
    val targetCar: String? = null,

    // ---- 无 Shizuku 降级模式的引导状态（shizukuReady=true 时全部忽略）----
    /** 降级模式下连车机热点所需的运行时权限是否已授予（12/12L=定位，13+=附近设备）。 */
    val degradedPermissionGranted: Boolean = true,
    /** 降级模式下系统定位服务是否开启（仅 12/12L 相关；13+ 恒 true）。 */
    val degradedLocationOn: Boolean = true,
    /** 降级模式下是否已完成过一次前台首连（系统确认框已批准）。 */
    val degradedFirstConnectDone: Boolean = false,

    /** 调试日志记录开关（关 = 暂停写入环形缓冲，不丢既有内容）。 */
    val logRecording: Boolean = true,
    /** 最近一次导出的绝对路径（null = 尚未导出）。 */
    val lastExportPath: String? = null,
    /** 最近日志（环形缓冲，供「诊断」页展示，无需 adb）。 */
    val recentLogs: List<String> = emptyList(),
    val receiverPairingRecovery: ReceiverPairingRecovery? = null,
    val bluetoothBounceAlert: BluetoothBounceAlert? = null,
    /** BMW 等待车机邀请/蓝牙配对期间允许用户在首页手动重开系统可发现窗口。 */
    val manualDiscoverableEligible: Boolean = false,
    /** 最新一行的序号。清空或环形淘汰时不复用，重复文本也能独立定位。 */
    val lastLogId: Long = 0L,
    private val logClearId: Long = 0L,
) {
    internal fun clearLogsThrough(id: Long): SessionSnapshot =
        if (id <= logClearId) this else copy(logClearId = id, recentLogs = emptyList(), lastExportPath = null)

    internal fun appendLogs(lines: List<String>): SessionSnapshot = copy(
        recentLogs = (recentLogs + lines).takeLast(LOG_KEEP_LINES),
        lastLogId = lastLogId + lines.size,
    )

    internal fun canResetPairing(recovery: ReceiverPairingRecovery): Boolean =
        (link is LinkState.Idle || link is LinkState.Failed) && recovery.receiver != null &&
            connectionAttemptId == recovery.attempt && receiverPairingRecovery == recovery

    internal fun receiverTargetFor(source: String): VideoReceiverTarget? =
        receiverVideoTarget?.takeIf { it.source == source && (link is LinkState.Connected || link is LinkState.Negotiating) }

    internal fun videoSourceStatusFor(source: String?, peer: String?): VideoSourceStatus? =
        videoSourceStatus?.takeIf {
            peer != null && peer.equals(it.peer, ignoreCase = true) && source == it.source && link is LinkState.Connected
        }

    internal fun clearVideoAssessment() = copy(videoSourceStatus = null, receiverVideoTarget = null)
}
