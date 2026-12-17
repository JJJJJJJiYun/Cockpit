package io.github.hypercar.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hypercar.R
import io.github.hypercar.core.AudioStats
import io.github.hypercar.core.ClusterStreamState
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.core.VideoOutputMode
import io.github.hypercar.core.VideoStats
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.shizuku.ShellBrokerHub
import io.github.hypercar.shizuku.ShellBrokerKind
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.LocalAppPalette
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.MonoMetric
import io.github.hypercar.ui.theme.TextSecondary
import java.util.Locale

/**
 * 同心双层液态玻璃遥测面板（外层 22dp 玻璃壳 + 10dp 内边距 → 12dp 同心内砖）：
 * - 第一行：中控画面（FPS + 分辨率/直通转码/码率）│ 仪表地图（真实三态：推流中 / 待命复用 / 等待切入）
 * - 第二行：音频链路（编码 + 码率）│ 车机链路（5GHz / 2.4GHz 降级与重传预警）
 * - 底部整宽条：Shizuku 与 OPPO 设备快连避让状态
 */
@Composable
fun StatGrid(
    snapshot: SessionSnapshot,
    modifier: Modifier = Modifier,
    onOpenShizuku: (() -> Unit)? = null,
    /** 降级模式说明（无 Shizuku 时提示）。 */
    degradedHint: String? = null,
) {
    val clusterState = if (snapshot.pipeline.active) snapshot.pipeline.clusterStreamState else ClusterStreamState.OFF
    val showLiveTelemetry = snapshot.link is LinkState.Connected ||
        snapshot.wifiFrequencyMhz != null ||
        snapshot.clusterMapReady ||
        clusterState != ClusterStreamState.OFF

    GlassPanel(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 22.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        if (showLiveTelemetry) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VideoTile(snapshot.video, snapshot.pipeline, Modifier.weight(1f))
                ClusterMapTile(
                    enabled = snapshot.clusterMapEnabled,
                    ready = snapshot.clusterMapReady,
                    streamState = clusterState,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AudioTile(snapshot.audio, snapshot.pipeline, Modifier.weight(1f))
                WifiBandTile(snapshot.wifiFrequencyMhz, snapshot.pipeline, Modifier.weight(1f))
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VideoTile(snapshot.video, snapshot.pipeline, Modifier.weight(1f))
                AudioTile(snapshot.audio, snapshot.pipeline, Modifier.weight(1f))
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        ShizukuQuickConnectStrip(
            ready = snapshot.shizukuReady,
            refreshKey = snapshot.lastLogId,
            onClick = onOpenShizuku,
            degradedHint = degradedHint,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/* ---------- 同心遥测内砖 ---------- */

@Composable
private fun TelemetryTile(
    label: String,
    value: String,
    unit: String? = null,
    detail: String,
    dotColor: Color,
    valueColor: Color? = null,
    detailColor: Color? = null,
    activeProgress: Float? = null,
    progressColor: Color = dotColor,
    warningBorder: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    val tileBg = if (palette.dark) Color(0x0EFFFFFF) else Color(0x090D0F14)
    val tileRim = if (warningBorder) {
        AmberWarning.copy(alpha = if (palette.dark) 0.45f else 0.50f)
    } else if (palette.dark) Color(0x16FFFFFF) else Color(0x100D0F14)
    val shape = RoundedCornerShape(12.dp)

    Column(
        modifier = modifier
            .clip(shape)
            .background(tileBg, shape)
            .border(0.75.dp, tileRim, shape)
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (warningBorder) AmberWarning else TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(dotColor, CircleShape),
            )
        }
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = value,
                style = MonoMetric.copy(
                    fontSize = 17.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.3).sp,
                ),
                color = valueColor ?: palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!unit.isNullOrBlank()) {
                Text(
                    text = unit,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = TextSecondary,
                    maxLines = 1,
                    modifier = Modifier.padding(bottom = 1.dp),
                )
            }
        }
        Text(
            text = detail,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
            color = detailColor ?: TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (activeProgress != null) {
            val trackBg = if (palette.dark) Color(0x1FFFFFFF) else Color(0x180D0F14)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp)
                    .height(2.dp)
                    .clip(CircleShape)
                    .background(trackBg),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(activeProgress.coerceIn(0.08f, 1f))
                        .height(2.dp)
                        .clip(CircleShape)
                        .background(progressColor),
                )
            }
        }
    }
}

/* ---------- 各链路状态 → 遥测砖 ---------- */

@Composable
private fun VideoTile(video: VideoStats, pipeline: PipelineDiagnostics, modifier: Modifier = Modifier) {
    val palette = LocalAppPalette.current
    val streaming = video.fps > 0
    val modeLabel = when (pipeline.currentVideoOutputMode) {
        VideoOutputMode.PASSTHROUGH -> "直通"
        VideoOutputMode.TRANSCODED -> "转码"
        VideoOutputMode.SELF_DRAWN -> "自绘"
        null -> null
    }
    val detail = if (!streaming) {
        stringResource(R.string.phone_no_stream)
    } else {
        listOfNotNull(
            video.resolution.takeIf { it.isNotEmpty() },
            modeLabel,
            video.kbps.takeIf { it > 0L }?.let(::formatBitrate),
        ).joinToString(" · ").ifEmpty { "H.264" }
    }
    val targetFps = (pipeline.displayMaxFps ?: 60).coerceAtLeast(1)
    val dot = if (streaming) MintGreen else TextSecondary.copy(alpha = 0.55f)
    TelemetryTile(
        label = stringResource(R.string.phone_video),
        value = if (streaming) video.fps.toString() else stringResource(R.string.phone_standby),
        unit = if (streaming) "FPS" else null,
        detail = detail,
        dotColor = dot,
        valueColor = if (streaming) palette.text else TextSecondary,
        activeProgress = if (streaming) (video.fps.toFloat() / targetFps.toFloat()).coerceIn(0.15f, 1f) else null,
        progressColor = dot,
        modifier = modifier,
    )
}

@Composable
private fun ClusterMapTile(
    enabled: Boolean,
    ready: Boolean,
    streamState: ClusterStreamState,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    val (value, detail, dot, valueTint, progress) = when (streamState) {
        ClusterStreamState.STREAMING -> ClusterUi("推流中", "实时仪表地图", MintGreen, palette.text, 1f)
        ClusterStreamState.STANDBY -> ClusterUi("待命复用", "单流低功耗保活", TextSecondary, palette.text, 0.45f)
        ClusterStreamState.WAITING -> ClusterUi(
            if (ready) "已就绪" else "等待切入",
            if (ready) "等待车机显示" else "等待高德地图源",
            if (ready) MintGreen else TextSecondary.copy(alpha = 0.55f),
            if (ready) palette.text else TextSecondary,
            null,
        )
        ClusterStreamState.OFF -> when {
            ready -> ClusterUi(stringResource(R.string.phone_cluster_map_ready), "仪表源已就绪", MintGreen, palette.text, null)
            enabled -> ClusterUi(stringResource(R.string.phone_cluster_map_waiting), "等待地图源", TextSecondary.copy(alpha = 0.55f), TextSecondary, null)
            else -> ClusterUi(stringResource(R.string.phone_off), "可在设置中开启", TextSecondary.copy(alpha = 0.45f), TextSecondary, null)
        }
    }
    TelemetryTile(
        label = stringResource(R.string.phone_cluster_map),
        value = value,
        detail = detail,
        dotColor = dot,
        valueColor = valueTint,
        activeProgress = progress,
        progressColor = dot,
        modifier = modifier,
    )
}

private data class ClusterUi(
    val value: String,
    val detail: String,
    val dot: Color,
    val valueColor: Color,
    val progress: Float?,
)

@Composable
private fun AudioTile(audio: AudioStats, pipeline: PipelineDiagnostics, modifier: Modifier = Modifier) {
    val palette = LocalAppPalette.current
    val active = pipeline.active && pipeline.audioReady
    val codec = pipeline.audioCodec.takeIf { active && it.isNotEmpty() }
    val stateText = when {
        !pipeline.active -> stringResource(R.string.phone_standby)
        audio.ducking -> stringResource(R.string.phone_ducking_for_navigation)
        audio.playing -> stringResource(R.string.phone_playing)
        else -> stringResource(R.string.phone_standby)
    }
    val rateText = pipeline.audioKbps?.takeIf { active && it > 0L }?.let(::formatBitrate)
    val detail = listOfNotNull(rateText, stateText).joinToString(" · ")
    val dot = when {
        !pipeline.active -> TextSecondary.copy(alpha = 0.55f)
        audio.ducking -> AmberWarning
        audio.playing || active -> MintGreen
        else -> TextSecondary.copy(alpha = 0.55f)
    }
    TelemetryTile(
        label = stringResource(R.string.phone_audio),
        value = codec ?: stateText,
        detail = if (codec != null) detail else if (active) "通道就绪" else "等待连接",
        dotColor = dot,
        valueColor = if (active) palette.text else TextSecondary,
        detailColor = if (audio.ducking) AmberWarning else null,
        modifier = modifier,
    )
}

@Composable
private fun WifiBandTile(
    frequencyMhz: Int?,
    pipeline: PipelineDiagnostics,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    val is6g = frequencyMhz != null && frequencyMhz > 5925
    val is5g = frequencyMhz != null && frequencyMhz in 5000..5925
    val is24g = frequencyMhz != null && frequencyMhz < 5000
    val retrans = pipeline.tcpRetransmissions ?: 0L
    val timingErrors = pipeline.timingSendErrors + pipeline.timingReceiveErrors
    val linkJitter = pipeline.active && (retrans >= 5L || timingErrors > 0L)

    val value: String
    val unit: String?
    if (frequencyMhz == null) {
        value = stringResource(R.string.phone_standby)
        unit = null
    } else {
        value = String.format(Locale.US, "%.1f", frequencyMhz / 1000.0)
        unit = "GHz"
    }

    val warning = is24g || linkJitter
    val dot = when {
        frequencyMhz == null -> TextSecondary.copy(alpha = 0.55f)
        warning -> AmberWarning
        else -> MintGreen
    }
    val detail = when {
        frequencyMhz == null -> "未绑定车机热点"
        is24g -> "2.4GHz 降级 · ${frequencyMhz}MHz"
        timingErrors > 0L && pipeline.active -> "心跳异常 · ${frequencyMhz}MHz"
        linkJitter -> "链路波动 · 重传 $retrans"
        is6g -> "6GHz 稳定 · ${frequencyMhz}MHz"
        is5g -> "5GHz 稳定 · ${frequencyMhz}MHz"
        else -> "${frequencyMhz}MHz"
    }
    TelemetryTile(
        label = stringResource(R.string.phone_wifi_band),
        value = value,
        unit = unit,
        detail = detail,
        dotColor = dot,
        valueColor = when {
            frequencyMhz == null -> TextSecondary
            is24g -> AmberWarning
            else -> palette.text
        },
        detailColor = if (warning) AmberWarning else null,
        warningBorder = warning,
        modifier = modifier,
    )
}

@Composable
private fun ShizukuQuickConnectStrip(
    ready: Boolean,
    refreshKey: Long = 0L,
    onClick: (() -> Unit)? = null,
    degradedHint: String? = null,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    val rev = SettingsRevision.value
    val quickConnectEnabled = remember(rev) { SettingsStore.oppoAutoPauseQuickConnect }
    val quickConnectSuppressed = remember(rev, refreshKey) { SettingsStore.oppoQuickConnectBackup.isNotBlank() }

    val shape = RoundedCornerShape(12.dp)
    val bg = if (palette.dark) Color(0x0EFFFFFF) else Color(0x090D0F14)
    val rim = if (palette.dark) Color(0x16FFFFFF) else Color(0x100D0F14)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && onClick != null) 0.985f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 520f),
        label = "shizuku-strip-press",
    )

    val brokerKind by ShellBrokerHub.activeKind.collectAsStateWithLifecycle()
    val engineName = if (brokerKind == ShellBrokerKind.BuiltIn) "内置引擎" else "Shizuku"
    val statusText = when {
        ready && quickConnectSuppressed -> "$engineName 已就绪 · 快连已避让"
        ready && quickConnectEnabled -> "$engineName 已就绪 · 快连守卫就绪"
        ready && brokerKind == ShellBrokerKind.BuiltIn -> "内置引擎已就绪"
        ready -> stringResource(R.string.phone_shizuku_enhanced_mode)
        !degradedHint.isNullOrBlank() -> degradedHint
        else -> "未启动内置增强引擎 · 点此设置"
    }
    val rightBadge = if (ready) "›" else "去设置 ›"
    val dotColor = if (ready) MintGreen else AmberWarning

    Row(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .heightIn(min = 42.dp)
            .clip(shape)
            .background(bg, shape)
            .border(0.75.dp, rim, shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                    )
                } else Modifier,
            )
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(dotColor, CircleShape),
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = if (ready) palette.text else TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = rightBadge,
            style = MonoMetric.copy(fontSize = 11.sp),
            color = TextSecondary,
            maxLines = 1,
        )
    }
}

/* ---------- 工具 ---------- */

private fun formatBitrate(kbps: Long): String = if (kbps >= 1000L) {
    String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
} else {
    "$kbps kbps"
}
