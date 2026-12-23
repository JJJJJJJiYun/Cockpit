package io.github.cockpit.ui.screens

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import io.github.cockpit.session.DiagnosticLogSeverity
import io.github.cockpit.session.TripHealthRecord
import io.github.cockpit.ui.components.TripHealthHistoryList
import io.github.cockpit.ui.theme.LocalAppPalette
import io.github.cockpit.ui.theme.StrokeGlass
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.MaterialTheme
import io.github.cockpit.ui.components.GlassSwitch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.cockpit.ui.components.LocalFloatingNavBarClearance
import io.github.cockpit.ui.components.LocalFloatingTopBarClearance
import io.github.cockpit.R
import io.github.cockpit.ui.components.CapsuleButton
import io.github.cockpit.ui.components.GlassPanel
import io.github.cockpit.ui.components.SectionLabel
import io.github.cockpit.ui.theme.AmberWarning
import io.github.cockpit.ui.theme.CoralError
import io.github.cockpit.ui.theme.ElectricCyan
import io.github.cockpit.ui.theme.MintGreen
import io.github.cockpit.ui.theme.MonoLogLine
import io.github.cockpit.ui.theme.TextPrimary
import io.github.cockpit.ui.theme.TextSecondary

/**
 * 诊断页：全量日志（反转显示：最新在上）+ 记录开关 + 复制 + 导出 + 清空。
 * 无需 adb，链路日志由 Rust 核心层环形缓冲直推 UI；上车调试时可一键导出到 下载/Cockpit/。
 */
@Composable
fun DiagnosticsScreen(
    logs: List<String>,
    lastLogId: Long,
    recording: Boolean,
    lastExportPath: String?,
    onToggleRecording: (Boolean) -> Unit,
    onClearLogs: () -> Unit,
    onExport: () -> Unit,
    tripHistory: List<TripHealthRecord> = emptyList(),
    showTripHealth: Boolean = false,
    onShowTripHealthChange: (Boolean) -> Unit = {},
    onClearTripHistory: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // 轻提示（复制/导出反馈）：2s 自动消失
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toast) {
        if (toast != null) {
            kotlinx.coroutines.delay(2_000)
            toast = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp + LocalFloatingTopBarClearance.current, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DiagnosticsModeSwitcher(
            showTripHealth = showTripHealth,
            tripCount = tripHistory.size,
            logCount = logs.size,
            onSelectTripHealth = onShowTripHealthChange,
        )
        AnimatedVisibility(
            visible = toast != null,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Text(
                text = toast.orEmpty(),
                style = MonoLogLine,
                color = MintGreen,
            )
        }
        if (showTripHealth) {
            TripHealthHistoryList(
                records = tripHistory,
                onCopiedReport = { toast = "已复制单趟行程体检报告" },
                onClearHistory = {
                    onClearTripHistory()
                    toast = "已清空行程体检记录"
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        } else {
            Header(
                count = logs.size,
                recording = recording,
                onToggleRecording = onToggleRecording,
                onClearLogs = onClearLogs,
                onCopy = { toast = context.getString(R.string.phone_copied_log_lines, logs.size) },
                onExport = onExport,
                logs = logs,
            )
            ExportPathHint(path = lastExportPath, onCopyPath = { toast = context.getString(R.string.phone_path_copied) })
            LogList(
                logs = logs,
                lastLogId = lastLogId,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }
    }
}

@Composable
private fun DiagnosticsModeSwitcher(
    showTripHealth: Boolean,
    tripCount: Int,
    logCount: Int,
    onSelectTripHealth: (Boolean) -> Unit,
) {
    val palette = LocalAppPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(999.dp))
            .background(Color.White.copy(alpha = if (palette.dark) 0.06f else 0.72f))
            .border(1.dp, StrokeGlass, RoundedCornerShape(999.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        @Composable
        fun Pill(label: String, selected: Boolean, onClick: () -> Unit) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (selected) ElectricCyan.copy(alpha = if (palette.dark) 0.24f else 0.16f) else Color.Transparent)
                    .clickable(onClick = onClick)
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = if (selected) ElectricCyan else TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Pill(label = "原始日志 ($logCount)", selected = !showTripHealth) { onSelectTripHealth(false) }
        Pill(label = "行程健康卡 ($tripCount)", selected = showTripHealth) { onSelectTripHealth(true) }
    }
}

/* ---------- 头部（标题 + 记录开关 + 操作行） ---------- */

@Composable
private fun Header(
    count: Int,
    recording: Boolean,
    onToggleRecording: (Boolean) -> Unit,
    onClearLogs: () -> Unit,
    onCopy: () -> Unit,
    onExport: () -> Unit,
    logs: List<String>,
) {
    val clipboard = LocalClipboardManager.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                SectionLabel(text = stringResource(R.string.phone_diagnostic_log))
                Text(
                    text = stringResource(R.string.phone_entries, count,
                        stringResource(if (recording) R.string.phone_recording else R.string.phone_paused)),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (recording) TextSecondary else AmberWarning,
                )
                Text(
                    text = stringResource(R.string.phone_recording_frame_rate_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
            }
            // 记录开关：暂停后不再写入环形缓冲（既有内容保留），上车抓关键段落用
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Icon(
                    imageVector = if (recording) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = if (recording) stringResource(R.string.phone_pause_recording) else stringResource(R.string.phone_resume_recording),
                    tint = if (recording) TextSecondary else ElectricCyan,
                    modifier = Modifier.width(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                GlassSwitch(
                    checked = recording,
                    onCheckedChange = onToggleRecording,
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CapsuleButton(
                text = stringResource(R.string.phone_copy),
                onClick = {
                    if (logs.isNotEmpty()) {
                        clipboard.setText(AnnotatedString(logs.joinToString("\n")))
                    }
                    onCopy()
                },
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp),
                filled = false,
                contentColor = TextPrimary,
                borderColor = io.github.cockpit.ui.theme.StrokeGlass,
                horizontalPadding = 12.dp,
            )
            CapsuleButton(
                text = stringResource(R.string.phone_export),
                onClick = onExport,
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp),
                filled = true,
                horizontalPadding = 12.dp,
            )
            CapsuleButton(
                text = stringResource(R.string.phone_clear_log),
                onClick = onClearLogs,
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp),
                filled = false,
                contentColor = CoralError,
                borderColor = CoralError.copy(alpha = 0.48f),
                horizontalPadding = 12.dp,
            )
        }
    }
}

/** 导出路径提示条：点击可复制路径（文件管理器/微信按此路径找文件）。 */
@Composable
private fun ExportPathHint(path: String?, onCopyPath: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    AnimatedVisibility(visible = !path.isNullOrBlank()) {
        GlassPanel(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        clipboard.setText(AnnotatedString(path.orEmpty()))
                        onCopyPath()
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.phone_exported_to),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
                Text(
                    text = path.orEmpty(),
                    style = MonoLogLine,
                    color = MintGreen,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/* ---------- 日志列表 ---------- */

@Composable
private fun LogList(logs: List<String>, lastLogId: Long, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()
    GlassPanel(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    ) {
        if (logs.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = stringResource(R.string.phone_no_logs_yet),
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPrimary,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.phone_empty_log_hint),
                    style = MonoLogLine,
                    color = TextSecondary,
                )
            }
        } else {
            // Only override key-based anchoring when already following the newest line.
            SideEffect {
                if (!listState.isScrollInProgress && listState.firstVisibleItemIndex == 0 &&
                    listState.firstVisibleItemScrollOffset == 0) {
                    listState.requestScrollToItem(0)
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = LocalFloatingNavBarClearance.current),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // 反转显示：最新日志在最上方
                items(logs.size, key = { index -> lastLogId - index }) { index ->
                    DiagnosticsLogRow(line = logs[logs.lastIndex - index])
                }
            }
        }
    }
}

/** 诊断页日志行：时间戳（灰小字）+ 级别块 + 正文，等宽 11sp。 */
@Composable
private fun DiagnosticsLogRow(line: String) {
    // Repo.log 写入的行带 "HH:mm:ss.SSS  " 前缀：拆出来单独灰显，正文再走级别解析
    val (timestamp, parsed) = remember(line) {
        val prefix = TimestampPrefixRegex.find(line)
        prefix?.groupValues?.get(1) to parseLogLine(if (prefix == null) line else line.substring(prefix.range.last + 1))
    }
    val levelColor = logLevelColor(parsed.level)
    Row(modifier = Modifier.fillMaxWidth()) {
        if (timestamp != null) {
            Text(
                text = timestamp,
                style = MonoLogLine.copy(fontSize = 9.sp, lineHeight = 12.sp),
                color = TextSecondary,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.width(70.dp),
            )
        }
        Text(
            text = levelTag(parsed.level),
            style = MonoLogLine,
            color = levelColor,
            modifier = Modifier.width(18.dp),
        )
        Text(
            text = parsed.text,
            style = MonoLogLine,
            color = if (parsed.level == 'E') levelColor else TextSecondary,
            maxLines = 4,
        )
    }
}

/** `12:34:56.789  ` 行前缀。 */
private val TimestampPrefixRegex = Regex("""^(\d{2}:\d{2}:\d{2}\.\d{3})\s+""")

/* ---------- 日志解析（供首页预览与诊断页共用） ---------- */

/** 解析出的日志：[level] 为 'E'/'W'/'I'/'D'，未知为 null；[text] 为去掉级别前缀的正文。 */
internal data class ParsedLogLine(val level: Char?, val text: String)

/**
 * 宽松解析日志级别：
 * - 行首 `E/xx: msg`、`E msg`、`[E] msg`
 * - 或行内出现 `E/`、`W/` 这类 logger 风格前缀（Rust log / android log 两种都兼容）
 */
internal fun parseLogLine(line: String): ParsedLogLine {
    val trimmed = line.trimStart()
    if (trimmed.isEmpty()) return ParsedLogLine(null, line)
    DiagnosticLogSeverity.leadingLevel(trimmed)?.let { level ->
        val prefix = when {
            trimmed.first() == '[' -> 3
            trimmed.length == 1 || trimmed[1].isWhitespace() -> 1
            else -> 2
        }
        return ParsedLogLine(level, trimmed.drop(prefix).trimStart())
    }
    val match = LogLevelRegex.find(trimmed)
    if (match != null) {
        return ParsedLogLine(match.groupValues[1][0], trimmed.substring(match.range.last + 1).trimStart())
    }
    // 大多数会话日志只有模块名和正文，显式日志级别优先。
    val error = DiagnosticLogSeverity.isCritical(trimmed) || DiagnosticLogSeverity.isFailure(trimmed)
    return ParsedLogLine(if (error) 'E' else null, trimmed)
}

// Require a token boundary: SPIKE:, CORE: and URLs must not be mistaken for E:/D:.
private val LogLevelRegex = Regex("""(?:^|\s|\[)([EWID])(?:/(?!/)|:(?![/\\])|\])\s?""")

/** 级别 → 颜色：E 红 / W 琥珀 / I 青 / D 与未知用次级灰。 */
@Composable
internal fun logLevelColor(level: Char?): Color = when (level) {
    'E' -> if (io.github.cockpit.ui.theme.LocalAppPalette.current.dark) Color(0xFFFF7980) else Color(0xFFB51F30)
    'W' -> AmberWarning
    'I' -> ElectricCyan.copy(alpha = if (io.github.cockpit.ui.theme.LocalAppPalette.current.dark) 0.8f else 1f)
    'D' -> MintGreen.copy(alpha = if (io.github.cockpit.ui.theme.LocalAppPalette.current.dark) 0.55f else 1f)
    else -> TextSecondary
}

/** 级别标签（等宽占位，避免不同级别宽度跳动）。 */
internal fun levelTag(level: Char?): String = when (level) {
    'E' -> "E "
    'W' -> "W "
    'I' -> "I "
    'D' -> "D "
    else -> "  "
}
