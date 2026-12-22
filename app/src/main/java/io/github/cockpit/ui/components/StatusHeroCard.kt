package io.github.cockpit.ui.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import io.github.cockpit.net.VpnDisconnectController
import io.github.cockpit.net.VpnDisconnectResult
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.cockpit.R
import io.github.cockpit.core.LinkState
import io.github.cockpit.core.localizedStatus
import io.github.cockpit.ui.theme.AmberWarning
import io.github.cockpit.ui.theme.BmwMDeepBlue
import io.github.cockpit.ui.theme.BmwMLightBlue
import io.github.cockpit.ui.theme.BmwMRed
import io.github.cockpit.ui.theme.CoralError
import io.github.cockpit.ui.theme.ElectricCyan
import io.github.cockpit.ui.theme.LocalAppPalette
import io.github.cockpit.ui.theme.MintGreen
import io.github.cockpit.ui.theme.MonoDuration
import io.github.cockpit.ui.theme.StrokeGlass
import io.github.cockpit.ui.theme.TextPrimary
import io.github.cockpit.ui.theme.TextSecondary
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Cockpit ///M 首页英雄液态玻璃主卡：
 * - 顶沿内嵌 -20° 斜切 M 三杠，连接/协商态点亮极柔顶光漫射，待机态克制静默；
 * - 已连接态右侧显示等宽不跳动计时，副行实时反馈原车借屏或链路预警；
 * - 底部操作坞：待机态纯白/墨黑高对比「启动连接」+ 右侧「自动」胶囊；已连接态克制红边「断开连接」；失败态保留「重试 + 自动」，下方追加独立「导出本次日志」按钮。
 */
@Composable
fun StatusHeroCard(
    link: LinkState,
    connectionAttemptId: Long = 0L,
    autoConnectEnabled: Boolean = true,
    startEnabled: Boolean = true,
    startBlockReason: String? = null,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit,
    onMakeDiscoverable: (() -> Unit)? = null,
    /** Same automatic-connection preference and prerequisites as the settings page. */
    onToggleAutoConnect: ((Boolean) -> Unit)? = null,
    autoConnectToggleEnabled: Boolean = true,
    /** 当前车机档案名（显示在右上角小标）。 */
    profileLabel: String? = null,
    badgeKey: String = "",
    modifier: Modifier = Modifier,
    idleHint: String? = null,
    connectedLabel: String = stringResource(R.string.phone_control_channel_connected),
    manualRetryHint: String = stringResource(R.string.phone_connection_retry_hint),
    /** 当前主屏归属（false 表示倒车影像或原车菜单正在占用主屏）。 */
    screenOwned: Boolean? = null,
    /** 可选的实时链路预警文案（仅在异常时传入，平时为 null）。 */
    linkAlert: String? = null,
    /** 连接失败时的一键导出日志快捷回调。 */
    onExportLogs: (() -> Unit)? = null,
) {
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(link is LinkState.Connected) {
        if (link !is LinkState.Connected) return@LaunchedEffect
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(1000L)
        }
    }
    val palette = LocalAppPalette.current
    val active = link is LinkState.Connected || link is LinkState.Negotiating
    val accent = when (link) {
        is LinkState.Connected -> MintGreen
        is LinkState.Failed -> CoralError
        is LinkState.Negotiating -> ElectricCyan
        is LinkState.Stopping -> AmberWarning
        is LinkState.Idle -> ElectricCyan
    }
    val topGlow = remember(palette.dark, link::class) {
        when (link) {
            is LinkState.Negotiating -> Brush.verticalGradient(
                listOf(
                    BmwMLightBlue.copy(alpha = if (palette.dark) 0.12f else 0.08f),
                    Color.Transparent,
                ),
            )
            is LinkState.Failed -> Brush.verticalGradient(
                listOf(
                    BmwMRed.copy(alpha = if (palette.dark) 0.14f else 0.08f),
                    Color.Transparent,
                ),
            )
            else -> null
        }
    }

    GlassPanel(
        modifier = modifier.fillMaxWidth(),
        glow = active,
        glowColor = accent,
        contentPadding = PaddingValues(0.dp),
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            if (topGlow != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .background(topGlow),
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // 顶部签名行：-20° 斜切 M 三杠 + 车机档案
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    SlantedMSlashes(
                        lit = active,
                        failed = link is LinkState.Failed,
                        dark = palette.dark,
                    )
                    if (!profileLabel.isNullOrBlank()) {
                        Text(
                            text = profileLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 12.dp),
                        )
                    }
                }

                Crossfade(
                    targetState = link,
                    animationSpec = tween(260),
                    label = "hero-state",
                ) { state ->
                    HeroHeadline(
                        link = state,
                        nowMillis = nowMillis,
                        autoConnectEnabled = autoConnectEnabled,
                        idleHint = idleHint,
                        connectedLabel = connectedLabel,
                        manualRetryHint = manualRetryHint,
                        screenOwned = screenOwned,
                        linkAlert = linkAlert,
                    )
                }

                // Replacing the action/attempt cancels a press that began on the old button.
                // A touch-down on Start must never become Stop when automatic connection wins.
                key(connectionAttemptId, link.javaClass) {
                    HeroActionDock(
                        link = link,
                        onStartClick = onStartClick,
                        onStopClick = onStopClick,
                        startEnabled = startEnabled,
                        autoConnectEnabled = autoConnectEnabled,
                        autoConnectToggleEnabled = autoConnectToggleEnabled,
                        onToggleAutoConnect = onToggleAutoConnect,
                        onExportLogs = onExportLogs,
                    )
                }

                if (onMakeDiscoverable != null && link is LinkState.Negotiating) {
                    Text(
                        text = stringResource(R.string.phone_bmw_invitation_hint),
                        color = TextSecondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    key(connectionAttemptId) {
                        CapsuleButton(
                            text = stringResource(R.string.phone_enable_discoverability),
                            onClick = onMakeDiscoverable,
                            filled = false,
                        )
                    }
                }
                if (!startEnabled && link !is LinkState.Connected && link !is LinkState.Negotiating) {
                    Text(
                        text = startBlockReason ?: stringResource(R.string.phone_complete_the_setup_guide_first),
                        color = AmberWarning,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun SlantedMSlashes(
    lit: Boolean,
    failed: Boolean,
    dark: Boolean,
    modifier: Modifier = Modifier.size(width = 58.dp, height = 5.dp),
) {
    val idleTone = if (dark) Color.White.copy(alpha = 0.22f) else Color(0xFF0D0F14).copy(alpha = 0.16f)
    val c1 = when {
        lit -> BmwMLightBlue
        failed -> BmwMRed.copy(alpha = 0.45f)
        else -> idleTone
    }
    val c2 = when {
        lit -> BmwMDeepBlue
        failed -> BmwMRed.copy(alpha = 0.70f)
        else -> idleTone
    }
    val c3 = when {
        lit -> BmwMRed
        failed -> BmwMRed
        else -> idleTone
    }
    Canvas(modifier = modifier) {
        val h = size.height
        val skew = h * 0.364f
        val barW = (size.width - skew - 8.dp.toPx()) / 3f
        val gap = 4.dp.toPx()
        val colors = listOf(c1, c2, c3)
        colors.forEachIndexed { idx, color ->
            val x0 = idx * (barW + gap)
            val path = Path().apply {
                moveTo(x0 + skew, 0f)
                lineTo(x0 + skew + barW, 0f)
                lineTo(x0 + barW, h)
                lineTo(x0, h)
                close()
            }
            drawPath(path, color)
        }
    }
}

/* ---------- 头部文案与等宽计时 ---------- */

@Composable
private fun HeroHeadline(
    link: LinkState,
    nowMillis: Long,
    autoConnectEnabled: Boolean,
    idleHint: String?,
    connectedLabel: String,
    manualRetryHint: String,
    screenOwned: Boolean?,
    linkAlert: String?,
) {
    val context = LocalContext.current
    val settingsRev = io.github.cockpit.settings.SettingsRevision.value
    var quietTick by remember { mutableLongStateOf(0L) }
    val pauseRemaining = io.github.cockpit.session.CockpitRepo.automaticPauseRemaining
    val manuallyPaused = autoConnectEnabled && remember(settingsRev) {
        io.github.cockpit.settings.SettingsStore.standbyPaused
    }
    val quietNow = remember(settingsRev, quietTick) { java.time.ZonedDateTime.now() }
    val quietState = remember(settingsRev, quietTick) {
        io.github.cockpit.session.CockpitRepo.quietHoursState(quietNow)
    }
    val quietActive = autoConnectEnabled && !manuallyPaused && quietState.active
    LaunchedEffect(link is LinkState.Idle, autoConnectEnabled, quietState.nextTransitionEpochMillis) {
        if (link !is LinkState.Idle || !autoConnectEnabled) return@LaunchedEffect
        val nextMs = quietState.nextTransitionEpochMillis ?: return@LaunchedEffect
        val waitMs = maxOf(1_000L, nextMs - System.currentTimeMillis() + 300L)
        delay(waitMs)
        quietTick += 1L
    }
    val paused = autoConnectEnabled && (pauseRemaining > 0 || manuallyPaused || quietActive)

    when (link) {
        is LinkState.Idle -> {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = if (quietActive) stringResource(R.string.phone_quiet_hours_home_title)
                    else if (paused) stringResource(R.string.phone_auto_connect_paused)
                    else if (autoConnectEnabled) stringResource(R.string.phone_waiting_for_your_car)
                    else stringResource(R.string.phone_manual_connection),
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary,
                )
                Text(
                    text = idleHint
                        ?: if (manuallyPaused) {
                            stringResource(R.string.notification_standby_paused)
                        } else if (quietActive) {
                            val until = quietState.activeUntilLocal
                            if (until != null) {
                                val label = io.github.cockpit.session.QuietHoursPolicy.formatUntil(
                                    until, quietNow, stringResource(R.string.phone_quiet_hours_tomorrow),
                                )
                                stringResource(R.string.phone_quiet_hours_home_hint_until, label)
                            } else {
                                stringResource(R.string.phone_quiet_hours_home_hint)
                            }
                        } else if (pauseRemaining > 0 && autoConnectEnabled) {
                            stringResource(R.string.phone_auto_connect_pause_remaining, (pauseRemaining + 59_999) / 60_000)
                        } else if (autoConnectEnabled) {
                            stringResource(R.string.phone_automatic_listening_hint)
                        } else {
                            stringResource(R.string.phone_manual_connection_hint)
                        },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                )
            }
        }

        is LinkState.Negotiating -> {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = stringResource(R.string.phone_negotiating_connection),
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = link.step.localizedStatus(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ElectricCyan,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    BreathingDots()
                }
            }
        }

        is LinkState.Connected -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = link.carName,
                        style = MaterialTheme.typography.headlineSmall.copy(
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.3).sp,
                        ),
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitleText = when {
                        screenOwned == false -> "原车占用主屏中"
                        !linkAlert.isNullOrBlank() -> linkAlert
                        else -> connectedLabel
                    }
                    val subtitleColor = when {
                        screenOwned == false || !linkAlert.isNullOrBlank() -> AmberWarning
                        else -> TextSecondary
                    }
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = subtitleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = formatDuration(nowMillis - link.sinceMillis),
                        style = MonoDuration.copy(fontSize = 22.sp, lineHeight = 25.sp),
                        color = TextPrimary,
                        maxLines = 1,
                    )
                    Text(
                        text = "已连接",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MintGreen,
                    )
                }
            }
        }

        is LinkState.Failed -> {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = stringResource(R.string.phone_connection_failed),
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = CoralError,
                )
                Text(
                    text = remember(context, LocalConfiguration.current, link) {
                        link.profileBlock?.display(context) ?: link.reason.localizedStatus(context)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (link.recoverable) stringResource(R.string.phone_recoverable_connection_hint) else manualRetryHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = AmberWarning.copy(alpha = 0.92f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        is LinkState.Stopping -> {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = stringResource(R.string.phone_disconnecting),
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary,
                )
                Text(
                    text = stringResource(R.string.phone_releasing_the_session),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                )
            }
        }
    }
}

/** 协商步骤尾部的三点呼吸（300ms 周期）。 */
@Composable
private fun BreathingDots(modifier: Modifier = Modifier) {
    val accent = ElectricCyan
    val transition = rememberInfiniteTransition(label = "step-dots")
    val alpha by transition.animateFloat(
        initialValue = 0.2f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(300), RepeatMode.Reverse),
        label = "dot-alpha",
    )
    Row(
        modifier = modifier.padding(start = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        repeat(3) {
            Canvas(modifier = Modifier.size(4.dp)) {
                drawCircle(color = accent.copy(alpha = alpha))
            }
        }
    }
}

/* ---------- 底部操作坞 ---------- */

@Composable
private fun HeroActionDock(
    link: LinkState,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit,
    startEnabled: Boolean,
    autoConnectEnabled: Boolean,
    autoConnectToggleEnabled: Boolean,
    onToggleAutoConnect: ((Boolean) -> Unit)?,
    onExportLogs: (() -> Unit)?,
) {
    val palette = LocalAppPalette.current
    val primaryFillBg = if (palette.dark) Color.White else Color(0xFF0D0F14)
    val primaryFillFg = if (palette.dark) Color(0xFF07080B) else Color.White

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val mainModifier = Modifier
                .weight(1f)
                .height(48.dp)

            when (link) {
                is LinkState.Connected -> CapsuleButton(
                    text = stringResource(R.string.phone_disconnect),
                    onClick = onStopClick,
                    modifier = mainModifier,
                    filled = false,
                    containerColor = BmwMRed,
                    contentColor = CoralError,
                    borderColor = BmwMRed.copy(alpha = if (palette.dark) 0.56f else 0.44f),
                    leadingIcon = Icons.Rounded.Close,
                )

                is LinkState.Negotiating -> CapsuleButton(
                    text = stringResource(R.string.phone_stop),
                    onClick = onStopClick,
                    modifier = mainModifier,
                    filled = false,
                    contentColor = ElectricCyan,
                    borderColor = ElectricCyan.copy(alpha = 0.56f),
                    leadingIcon = Icons.Rounded.Close,
                )

                is LinkState.Stopping -> CapsuleButton(
                    text = stringResource(R.string.phone_stopping),
                    onClick = { },
                    modifier = mainModifier,
                    enabled = false,
                    filled = false,
                    contentColor = TextSecondary,
                    borderColor = StrokeGlass,
                )

                is LinkState.Failed -> CapsuleButton(
                    text = stringResource(R.string.phone_retry_connection),
                    onClick = onStartClick,
                    enabled = startEnabled,
                    modifier = mainModifier,
                    filled = true,
                    containerColor = primaryFillBg,
                    contentColor = primaryFillFg,
                    leadingIcon = Icons.Rounded.Refresh,
                )

                is LinkState.Idle -> CapsuleButton(
                    text = stringResource(R.string.phone_start_connection),
                    onClick = onStartClick,
                    enabled = startEnabled,
                    modifier = mainModifier,
                    filled = true,
                    containerColor = primaryFillBg,
                    contentColor = primaryFillFg,
                    leadingIcon = Icons.Rounded.PowerSettingsNew,
                )
            }

            if (onToggleAutoConnect != null) {
                AutoConnectPill(
                    checked = autoConnectEnabled,
                    enabled = autoConnectToggleEnabled,
                    onToggle = { onToggleAutoConnect(!autoConnectEnabled) },
                )
            }
        }
        if (link is LinkState.Failed && io.github.cockpit.net.CarWifiFailure.isVpnBindRefusalReason(link.reason)) {
            val ctx = LocalContext.current
            val vpnBusy by VpnDisconnectController.busy.collectAsState()
            val latestStartEnabled by rememberUpdatedState(startEnabled)
            val latestOnStartClick by rememberUpdatedState(onStartClick)
            val dockAlive = remember { AtomicBoolean(true) }
            DisposableEffect(Unit) {
                dockAlive.set(true)
                onDispose { dockAlive.set(false) }
            }
            CapsuleButton(
                text = if (vpnBusy) {
                    stringResource(R.string.phone_disconnecting_vpn)
                } else {
                    stringResource(R.string.phone_disconnect_vpn_and_retry)
                },
                onClick = {
                    val app = ctx.applicationContext
                    VpnDisconnectController.appScope.launch {
                        val result = VpnDisconnectController.disconnectActiveVpns(app, preserveFlClash = true)
                        withContext(Dispatchers.Main) {
                            val alive = dockAlive.get()
                            when (result) {
                                is VpnDisconnectResult.Disconnected -> {
                                    val stopped = result.stoppedLabels.joinToString(" / ")
                                    val msg = if (result.keptProtectedLabels.isNotEmpty()) {
                                        val kept = result.keptProtectedLabels.joinToString(" / ")
                                        app.getString(R.string.phone_vpn_disconnect_done_with_kept, stopped, kept)
                                    } else {
                                        app.getString(R.string.phone_vpn_disconnect_done, stopped)
                                    }
                                    Toast.makeText(app, msg, Toast.LENGTH_SHORT).show()
                                    if (alive && latestStartEnabled) {
                                        latestOnStartClick()
                                    }
                                }
                                is VpnDisconnectResult.NoActiveVpn -> {
                                    Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_none), Toast.LENGTH_SHORT).show()
                                    if (alive && latestStartEnabled) {
                                        latestOnStartClick()
                                    }
                                }
                                is VpnDisconnectResult.ProtectedOnly -> {
                                    val kept = result.protectedLabels.joinToString(" / ")
                                    Toast.makeText(
                                        app,
                                        app.getString(R.string.phone_vpn_disconnect_protected_home, kept),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                                is VpnDisconnectResult.StillActiveAfterStop -> {
                                    val names = result.remainingLabels.joinToString(" / ")
                                    Toast.makeText(
                                        app,
                                        app.getString(R.string.phone_vpn_disconnect_still_active, names),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                    if (alive) VpnDisconnectController.openVpnSettings(ctx)
                                }
                                is VpnDisconnectResult.EngineNotReady -> {
                                    val msgRes = if (result.cmActiveVpn) {
                                        R.string.phone_vpn_disconnect_engine_offline_open_settings
                                    } else {
                                        R.string.phone_vpn_disconnect_engine_offline_no_vpn
                                    }
                                    Toast.makeText(app, app.getString(msgRes), Toast.LENGTH_SHORT).show()
                                    if (alive && result.cmActiveVpn) {
                                        VpnDisconnectController.openVpnSettings(ctx)
                                    }
                                }
                                is VpnDisconnectResult.UnsupportedVpn -> {
                                    Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_unsupported), Toast.LENGTH_LONG).show()
                                    if (alive) VpnDisconnectController.openVpnSettings(ctx)
                                }
                                is VpnDisconnectResult.UnknownOwner -> {
                                    Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_unknown_owner), Toast.LENGTH_LONG).show()
                                    if (alive) VpnDisconnectController.openVpnSettings(ctx)
                                }
                                is VpnDisconnectResult.Busy -> Unit
                            }
                        }
                    }
                },
                enabled = !vpnBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                filled = true,
                containerColor = AmberWarning,
                contentColor = Color(0xFF07080B),
            )
            CapsuleButton(
                text = stringResource(R.string.phone_open_vpn_settings),
                onClick = { VpnDisconnectController.openVpnSettings(ctx) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                filled = false,
                containerColor = AmberWarning,
                contentColor = AmberWarning,
                borderColor = AmberWarning.copy(alpha = 0.56f),
            )
        }
        if (link is LinkState.Failed && onExportLogs != null) {
            CapsuleButton(
                text = "导出本次日志",
                onClick = onExportLogs,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                filled = false,
                containerColor = palette.text,
                contentColor = palette.text,
                borderColor = palette.outline,
            )
        }
    }
}

@Composable
private fun AutoConnectPill(
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val palette = LocalAppPalette.current
    val toggleState = if (checked) stringResource(R.string.phone_on) else stringResource(R.string.phone_off)
    val bg = when {
        checked -> BmwMLightBlue.copy(alpha = if (palette.dark) 0.16f else 0.10f)
        palette.dark -> Color(0x14FFFFFF)
        else -> Color(0x0A0D0F14)
    }
    val rim = when {
        checked -> BmwMLightBlue.copy(alpha = if (palette.dark) 0.48f else 0.36f)
        palette.dark -> Color(0x22FFFFFF)
        else -> Color(0x180D0F14)
    }
    val dotColor = if (checked) BmwMLightBlue else TextSecondary.copy(alpha = 0.55f)
    Row(
        modifier = Modifier
            .height(48.dp)
            .clip(CircleShape)
            .background(bg, CircleShape)
            .border(0.85.dp, rim, CircleShape)
            .clickable(enabled = enabled, role = Role.Switch, onClick = onToggle)
            .semantics { stateDescription = toggleState }
            .padding(horizontal = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .background(dotColor, CircleShape),
        )
        Text(
            text = "自动",
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) (if (checked) palette.text else TextSecondary) else TextSecondary.copy(alpha = 0.45f),
            maxLines = 1,
        )
    }
}

/** mm:ss（分钟上限自然进位，超过 99 分钟显示 3 位分钟）。 */
internal fun formatDuration(millis: Long): String {
    val totalSeconds = millis.coerceAtLeast(0L) / 1000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}
