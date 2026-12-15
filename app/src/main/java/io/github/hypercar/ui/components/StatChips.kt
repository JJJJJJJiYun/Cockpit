package io.github.hypercar.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hypercar.R
import io.github.hypercar.core.AudioStats
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.core.VideoStats
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.MonoMetric
import io.github.hypercar.ui.theme.SurfaceInset
import io.github.hypercar.ui.theme.TextSecondary
import java.util.Locale

/**
 * 统计芯片：视频 / 音频 / Shizuku。
 *
 * 布局（现场 2026-10-24 两轮反馈后定稿）：
 *  - 第一行两枚等分：视频 │ 音频；
 *  - Shizuku 单独一行、整宽（与上面两枚总宽对齐），因此可以写完整说明文字；
 *  - 三枚统一装进一张 GlassPanel，与首页其它卡片视觉一致（原来是单行横滑，
 *    Shizuku 在窄屏被挤出屏幕，要左滑才看得到）。
 */
@Composable
fun StatGrid(
    snapshot: SessionSnapshot,
    modifier: Modifier = Modifier,
    onOpenShizuku: (() -> Unit)? = null,
    /** 降级模式说明（原首页下方那张大卡，已并到 Shizuku 芯片）。 */
    degradedHint: String? = null,
) {
    GlassPanel(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VideoChip(snapshot.video, Modifier.weight(1f))
            AudioChip(snapshot.audio, snapshot.pipeline, Modifier.weight(1f))
        }
        val showLiveTelemetry = snapshot.link is LinkState.Connected ||
            snapshot.wifiFrequencyMhz != null ||
            snapshot.clusterMapReady
        if (showLiveTelemetry) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WifiBandChip(snapshot.wifiFrequencyMhz, Modifier.weight(1f))
                ClusterMapChip(
                    enabled = snapshot.clusterMapEnabled,
                    ready = snapshot.clusterMapReady,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        ShizukuChip(
            ready = snapshot.shizukuReady,
            onClick = onOpenShizuku,
            degradedHint = degradedHint,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/* ---------- 单枚芯片 ---------- */

@Composable
private fun StatChip(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    onClick: (() -> Unit)? = null,
    valueStyle: TextStyle = MonoMetric,
) {
    val palette = io.github.hypercar.ui.theme.LocalAppPalette.current
    val chipTint = if (palette.dark) Color(0x70222C3E) else Color(0xCCF1F5FB)
    val chipRim = if (palette.dark) Color(0x1EFFFFFF) else Color(0x140F172A)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && onClick != null) 0.97f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 520f),
        label = "stat-chip-press",
    )
    Row(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .heightIn(min = 54.dp)
            .liquidSurface(16.dp, chipTint, chipRim, stroke = 0.75.dp, refract = false)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                    )
                } else Modifier,
            )
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            androidx.compose.foundation.layout.Box(
                modifier = Modifier
                    .size(30.dp)
                    .liquidSurface(
                        radius = 100.dp,
                        tint = accent.copy(alpha = if (palette.dark) 0.16f else 0.12f),
                        rim = accent.copy(alpha = 0.28f),
                        refract = false,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(modifier = Modifier.width(9.dp))
        } else {
            StatusDot(color = accent)
            Spacer(modifier = Modifier.width(8.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
                maxLines = 1,
            )
            Text(
                text = value,
                style = valueStyle,
                color = if (accent == TextSecondary) TextSecondary else palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/* ---------- 各链路状态 → 芯片 ---------- */

@Composable
private fun VideoChip(video: VideoStats, modifier: Modifier = Modifier) {
    val idle = video.fps <= 0
    val accent = if (idle) TextSecondary else ElectricCyan
    val value = if (idle) {
        stringResource(R.string.phone_no_stream)
    } else {
        buildString {
            append(video.fps).append(" fps")
            if (video.resolution.isNotEmpty()) {
                append(" · ").append(video.resolution)
            }
            if (video.kbps > 0) {
                append(" · ").append(formatBitrate(video.kbps))
            }
        }
    }
    StatChip(
        label = stringResource(R.string.phone_video),
        value = value,
        accent = accent,
        leadingIcon = Icons.Rounded.Videocam,
        modifier = modifier,
        valueStyle = MonoMetric.copy(fontFamily = FontFamily.Default, fontSize = 11.sp, letterSpacing = 0.sp),
    )
}

@Composable
private fun AudioChip(audio: AudioStats, pipeline: PipelineDiagnostics, modifier: Modifier = Modifier) {
    val (accent, state) = when {
        !pipeline.active -> TextSecondary to stringResource(R.string.phone_standby)
        audio.ducking -> AmberWarning to stringResource(R.string.phone_ducking_for_navigation)
        audio.playing -> MintGreen to stringResource(R.string.phone_playing)
            else -> TextSecondary to stringResource(R.string.phone_standby)
    }
    val value = buildString {
        if (pipeline.active && pipeline.audioReady && pipeline.audioCodec.isNotEmpty()) {
            append(pipeline.audioCodec)
            pipeline.audioKbps?.let { append(" · ").append(formatBitrate(it)) }
        } else append(state)
    }
    StatChip(
        label = stringResource(R.string.phone_audio),
        value = value,
        accent = accent,
        leadingIcon = Icons.Rounded.Navigation,
        modifier = modifier,
        valueStyle = MonoMetric.copy(fontFamily = FontFamily.Default, fontSize = 11.sp, letterSpacing = 0.sp),
    )
}

@Composable
private fun WifiBandChip(frequencyMhz: Int?, modifier: Modifier = Modifier) {
    val is6g = frequencyMhz != null && frequencyMhz > 5925
    val is5g = frequencyMhz != null && frequencyMhz in 5000..5925
    val accent = when {
        frequencyMhz == null -> TextSecondary
        is6g || is5g -> MintGreen
        else -> AmberWarning
    }
    val value = when {
        frequencyMhz == null -> stringResource(R.string.phone_standby)
        is6g -> stringResource(R.string.phone_wifi_band_6g, frequencyMhz)
        is5g -> stringResource(R.string.phone_wifi_band_5g, frequencyMhz)
        else -> stringResource(R.string.phone_wifi_band_24g, frequencyMhz)
    }
    StatChip(
        label = stringResource(R.string.phone_wifi_band),
        value = value,
        accent = accent,
        leadingIcon = Icons.Rounded.Wifi,
        modifier = modifier,
        valueStyle = MonoMetric.copy(fontFamily = FontFamily.Default, fontSize = 11.sp, letterSpacing = 0.sp),
    )
}

@Composable
private fun ClusterMapChip(enabled: Boolean, ready: Boolean, modifier: Modifier = Modifier) {
    val value = when {
        ready -> stringResource(R.string.phone_cluster_map_ready)
        enabled -> stringResource(R.string.phone_cluster_map_waiting)
        else -> stringResource(R.string.phone_off)
    }
    StatChip(
        label = stringResource(R.string.phone_cluster_map),
        value = value,
        accent = if (ready) MintGreen else TextSecondary,
        leadingIcon = Icons.Rounded.Map,
        modifier = modifier,
        valueStyle = MonoMetric.copy(fontFamily = FontFamily.Default, fontSize = 11.sp, letterSpacing = 0.sp),
    )
}

@Composable
private fun ShizukuChip(
    ready: Boolean,
    onClick: (() -> Unit)? = null,
    degradedHint: String? = null,
    modifier: Modifier = Modifier,
) {
    // Source-specific setup: self UI requires Shizuku; CarWith may use system Wi-Fi authorization.
    // 未就绪时可点进设置页授权（此前只有只读文案，用户找不到入口）。
    StatChip(
        label = "Shizuku",
        value = when {
            ready -> stringResource(R.string.phone_shizuku_enhanced_mode)
            !degradedHint.isNullOrBlank() -> degradedHint
            else -> stringResource(R.string.phone_off_tap_to_set_up)
        },
        accent = if (ready) MintGreen else TextSecondary,
        leadingIcon = Icons.Rounded.Security,
        onClick = if (ready) null else onClick,
        modifier = modifier,
    )
}

/* ---------- 工具 ---------- */

private fun formatBitrate(kbps: Long): String = if (kbps >= 1000L) {
    String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
} else {
    "$kbps kbps"
}

/** 芯片最小宽度，保证短文案芯片不至于太窄。 */
private val ChipMinWidth = 110.dp







