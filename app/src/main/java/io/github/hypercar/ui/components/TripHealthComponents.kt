package io.github.hypercar.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.hypercar.session.TripHealthFormatter
import io.github.hypercar.session.TripHealthRecord
import io.github.hypercar.session.TripOutcome
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.CoralError
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.LocalAppPalette
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.MonoLogLine
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary

@Composable
private fun outcomeColor(outcome: TripOutcome): Color = when (outcome) {
    TripOutcome.NORMAL -> MintGreen
    TripOutcome.DEGRADED -> AmberWarning
    TripOutcome.FAILED -> CoralError
}

/**
 * 首页待唤醒横幅：仅在已配对内置引擎但当前未存活（如刚重启手机）时显示，提供一键唤醒与直达设置入口。
 */
@Composable
fun EngineWakeBanner(
    busy: Boolean,
    onQuickWake: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GlassPanel(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, AmberWarning.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
            .clickable(onClick = onOpenSettings),
        cornerRadius = 18.dp,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(AmberWarning),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (busy) "正在唤醒内置引擎…" else "内置引擎待唤醒（重启后需拉起）",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "开启无线调试后点右侧一键唤醒，恢复仪表与快连守卫",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            CapsuleButton(
                text = if (busy) "唤醒中" else "一键唤醒",
                onClick = onQuickWake,
                enabled = !busy,
                filled = true,
                horizontalPadding = 12.dp,
                modifier = Modifier.height(34.dp),
            )
        }
    }
}

/**
 * 首页最近一趟体检胶囊：在待机/失败态且存在历史行程时展示一行紧凑摘要，点击直达诊断页健康卡。
 */
@Composable
fun LatestTripStrip(
    record: TripHealthRecord,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = outcomeColor(record.outcome)
    val summary = buildString {
        append(record.carName)
        append(" · ")
        append(TripHealthFormatter.formatDuration(record.durationSec))
        record.connectLatencyMs?.let {
            append(" · 建链 ")
            append(TripHealthFormatter.formatLatency(it))
        }
        if (record.clusterStreamingSec > 0L) {
            append(" · 仪表 ")
            append(TripHealthFormatter.formatDuration(record.clusterStreamingSec))
        }
    }
    GlassPanel(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        cornerRadius = 18.dp,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 11.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "最近一趟体检",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = TextPrimary,
                    )
                    Text(
                        text = TripHealthFormatter.outcomeLabel(record.outcome),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = accent,
                    )
                    Text(
                        text = TripHealthFormatter.formatTimestamp(record.startedAtMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                    )
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * 诊断页「行程健康卡」列表视图：展示最近 20 趟轻量体检卡，并支持一键复制 20 行内结构化诊断报告。
 */
@Composable
fun TripHealthHistoryList(
    records: List<TripHealthRecord>,
    onCopiedReport: () -> Unit,
    onClearHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboardManager.current
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = if (records.isEmpty()) "暂无行程记录" else "最近 ${records.size} 趟行程体检（本地最多保留 20 趟）",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
            )
            if (records.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onClearHistory)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        tint = CoralError,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = "清空",
                        style = MaterialTheme.typography.labelSmall,
                        color = CoralError,
                    )
                }
            }
        }

        if (records.isEmpty()) {
            GlassPanel(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(18.dp),
            ) {
                Text(
                    text = "下次连车并在下车断开后，这里会自动生成一趟行程健康卡（建链耗时、仪表推流、Wi-Fi 频段、快连守卫与异常项，不含位置与隐私信息）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = LocalFloatingNavBarClearance.current),
            ) {
                items(records, key = { it.id }) { record ->
                    TripHealthCard(
                        record = record,
                        onCopy = {
                            clipboard.setText(AnnotatedString(TripHealthFormatter.formatDiagnosticReport(record)))
                            onCopiedReport()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TripHealthCard(
    record: TripHealthRecord,
    onCopy: () -> Unit,
) {
    val palette = LocalAppPalette.current
    val accent = outcomeColor(record.outcome)
    val borderMod = if (record.outcome == TripOutcome.NORMAL) {
        Modifier
    } else {
        Modifier.border(1.dp, accent.copy(alpha = 0.42f), RoundedCornerShape(18.dp))
    }

    GlassPanel(
        modifier = Modifier
            .fillMaxWidth()
            .then(borderMod),
        cornerRadius = 18.dp,
        contentPadding = PaddingValues(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accent),
                )
                Column {
                    Text(
                        text = "${record.carName} · ${TripHealthFormatter.formatTimestamp(record.startedAtMs)}",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${TripHealthFormatter.outcomeLabel(record.outcome)} · ${record.disconnectReason}",
                        style = MaterialTheme.typography.bodySmall,
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .border(1.dp, StrokeGlass, RoundedCornerShape(999.dp))
                    .clickable(onClick = onCopy)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    tint = ElectricCyan,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = "复制报告",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                    color = ElectricCyan,
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetricPill(
                label = "总时长",
                value = TripHealthFormatter.formatDuration(record.durationSec),
                modifier = Modifier.weight(1f),
            )
            MetricPill(
                label = "建链",
                value = TripHealthFormatter.formatLatency(record.connectLatencyMs),
                modifier = Modifier.weight(1f),
            )
            MetricPill(
                label = "Wi-Fi",
                value = record.wifiBand,
                valueColor = if (record.had24GhzDegrade) AmberWarning else TextPrimary,
                modifier = Modifier.weight(1f),
            )
            MetricPill(
                label = "仪表推流",
                value = if (record.clusterStreamingSec > 0L) {
                    TripHealthFormatter.formatDuration(record.clusterStreamingSec)
                } else {
                    "未使用"
                },
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = "引擎 ${TripHealthFormatter.brokerLabel(record.brokerKind)} · 快连 ${record.quickConnectAction} · " +
                "音频重置 ${record.audioBoundaryFlushes}/${record.audioRecoveryEvents} · TCP重传 ${record.maxTcpRetransmissions}",
            style = MonoLogLine,
            color = TextSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        if (record.highlights.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = if (palette.dark) 0.12f else 0.08f))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                record.highlights.forEach { item ->
                    Text(
                        text = "• $item",
                        style = MaterialTheme.typography.bodySmall,
                        color = accent,
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricPill(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = TextPrimary,
) {
    val palette = LocalAppPalette.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = if (palette.dark) 0.05f else 0.55f))
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary,
            maxLines = 1,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
