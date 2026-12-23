@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.cockpit.ui.screens

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.cockpit.ui.components.LocalFloatingNavBarClearance
import io.github.cockpit.ui.components.LocalFloatingTopBarClearance
import io.github.cockpit.R
import io.github.cockpit.core.localizedStatus
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.Icons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import io.github.cockpit.ui.components.GlassSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import io.github.cockpit.headunit.displayText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.cockpit.carui.CarUiSettings
import io.github.cockpit.headunit.ElectricVehicleProfile
import io.github.cockpit.perm.AppPermissions
import io.github.cockpit.session.CarLifeShortcutHost
import io.github.cockpit.session.CarWithSourceProvider
import io.github.cockpit.session.CockpitRepo
import io.github.cockpit.session.JoviCarLifeShortcut
import io.github.cockpit.session.StartupRequirements
import io.github.cockpit.session.honorCarLifePage
import io.github.cockpit.headunit.HeadUnitProfiles
import io.github.cockpit.headunit.profileLanguage
import io.github.cockpit.settings.PairedReceiver
import io.github.cockpit.settings.PhoneMacSource
import io.github.cockpit.settings.SettingsRevision
import io.github.cockpit.settings.SettingsStore
import io.github.cockpit.settings.ProjectionTarget
import io.github.cockpit.shizuku.ShellBrokerHub
import io.github.cockpit.shizuku.ShellBrokerKind
import io.github.cockpit.shizuku.ShizukuState
import io.github.cockpit.shizuku.ShizukuTools
import io.github.cockpit.shizuku.adb.InternalShellPhase
import io.github.cockpit.shizuku.adb.LocalAdbManager
import io.github.cockpit.shizuku.adb.PairingServiceStartResult
import io.github.cockpit.shizuku.adb.WirelessPairingService
import io.github.cockpit.ui.components.AdaptiveChoiceGroup
import io.github.cockpit.ui.components.CarBrandBadge
import io.github.cockpit.ui.components.CapsuleButton
import io.github.cockpit.ui.components.GlassDialog
import io.github.cockpit.ui.components.GlassPanel
import io.github.cockpit.ui.components.InfoRow
import io.github.cockpit.ui.components.SectionLabel
import io.github.cockpit.ui.theme.AmberWarning
import io.github.cockpit.ui.theme.CoralError
import io.github.cockpit.ui.theme.ElectricCyan
import io.github.cockpit.ui.theme.MintGreen
import io.github.cockpit.ui.theme.StrokeGlass
import io.github.cockpit.ui.theme.SurfaceInset
import io.github.cockpit.ui.theme.TextPrimary
import io.github.cockpit.ui.theme.TextSecondary

/**
 * 分辨率预设（**兜底用**）。实际分辨率以车机 `/info` 回报为准，手机回报实际
 * 编码尺寸后还会再覆盖一次；只有两者都拿不到时才落到这里。宽度均为偶数。
 */
private val FpsOptions = listOf(30, 60)

private enum class SettingsPage(@androidx.annotation.StringRes val title: Int) {
    Main(R.string.phone_settings),
    Car(R.string.phone_my_head_unit),
    ElectricVehicle(R.string.phone_electric_vehicles),
    HeadUnitPicker(R.string.phone_choose_a_head_unit_profile),
    Display(R.string.phone_display_and_sound),
    Permissions(R.string.phone_permissions_and_background),
    Advanced(R.string.phone_advanced_settings),
    Appearance(R.string.phone_appearance),
    Developer(R.string.phone_developer_menu);

    val parent: SettingsPage get() = when (this) {
        ElectricVehicle -> HeadUnitPicker
        HeadUnitPicker -> Car
        else -> Main
    }
}

/** Settings navigation changes presentation only; all writes keep their existing handlers. */
@Composable
fun SettingsScreen(
    startup: io.github.cockpit.session.StartupReadiness,
    onRefreshSetup: () -> Unit,
    modifier: Modifier = Modifier,
    linkConnected: Boolean = false,
    openPermissionsSeq: Int = 0,
    onConsumeOpenPermissions: () -> Unit = {},
) {
    var pageName by rememberSaveable { mutableStateOf(SettingsPage.Main.name) }
    LaunchedEffect(openPermissionsSeq) {
        if (openPermissionsSeq > 0) {
            pageName = SettingsPage.Permissions.name
            onConsumeOpenPermissions()
        }
    }
    var electricProfile by rememberSaveable { mutableStateOf(ElectricVehicleProfile.Yadea.name) }
    val pickerState = rememberSaveableStateHolder()
    val target = remember(SettingsRevision.value) { SettingsStore.projectionTarget }
    val developerMode = remember(SettingsRevision.value) { SettingsStore.developerModeEnabled }
    val developerMenuVisible = remember(SettingsRevision.value) { SettingsStore.developerMenuVisible }
    val page = SettingsPage.entries.firstOrNull {
        it.name == pageName &&
            it != SettingsPage.HeadUnitPicker &&
            it != SettingsPage.ElectricVehicle &&
            (it != SettingsPage.Developer || developerMenuVisible)
    } ?: SettingsPage.Main
    fun open(destination: SettingsPage) { pageName = destination.name }
    BackHandler(enabled = page != SettingsPage.Main && page != SettingsPage.HeadUnitPicker) { open(page.parent) }

    if (page == SettingsPage.HeadUnitPicker) {
        pickerState.SaveableStateProvider(SettingsPage.HeadUnitPicker.name) {
            HeadUnitPickerScreen(connected = linkConnected, modifier = modifier,
                onOpenElectricVehicle = {
                    electricProfile = it.name
                    open(SettingsPage.ElectricVehicle)
                }, onClose = {
                    pickerState.removeState(SettingsPage.HeadUnitPicker.name)
                    open(SettingsPage.Car)
                })
        }
        return
    }

    Column(modifier = modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (page != SettingsPage.Main) {
            Spacer(Modifier.height(LocalFloatingTopBarClearance.current))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { open(page.parent) }) { Text(stringResource(R.string.phone_back), color = ElectricCyan) }
                Spacer(Modifier.width(8.dp))
                Text(stringResource(page.title), color = TextPrimary, style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(vertical = 8.dp))
            }
        }
        key(page) {
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (page == SettingsPage.Main) {
                    Spacer(Modifier.height(8.dp + LocalFloatingTopBarClearance.current))
                }
                when (page) {
                    SettingsPage.Main -> {
                        Text(stringResource(R.string.phone_choose_a_setting), color = TextSecondary,
                            style = MaterialTheme.typography.bodySmall)
                        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                            SettingsMenuItem(stringResource(R.string.phone_my_head_unit), stringResource(R.string.phone_car_settings_summary)) { open(SettingsPage.Car) }
                            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
                            SettingsMenuItem(stringResource(R.string.phone_display_and_sound), stringResource(R.string.phone_display_settings_summary)) { open(SettingsPage.Display) }
                            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
                            SettingsMenuItem(stringResource(R.string.phone_appearance), stringResource(R.string.phone_appearance_settings_summary)) { open(SettingsPage.Appearance) }
                            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
                            SettingsMenuItem(stringResource(R.string.phone_permissions_and_background), stringResource(R.string.phone_permission_settings_summary)) { open(SettingsPage.Permissions) }
                            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
                            SettingsMenuItem(stringResource(R.string.phone_advanced_settings), stringResource(R.string.phone_advanced_settings_summary)) { open(SettingsPage.Advanced) }
                            if (developerMenuVisible) {
                                HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
                                SettingsMenuItem(stringResource(R.string.phone_developer_menu)) { open(SettingsPage.Developer) }
                            }
                        }
                    }
                    SettingsPage.Car -> {
                        AutoConnectSection(startup, connected = linkConnected)
                        QuietHoursSection()
                        HeadUnitSection(target = target, connected = linkConnected, onOpenPicker = null)
                        TargetCarSection()
                    }
                    SettingsPage.ElectricVehicle -> when (ElectricVehicleProfile.entries.firstOrNull { it.name == electricProfile }
                        ?: ElectricVehicleProfile.Yadea) {
                        ElectricVehicleProfile.Yadea -> ElectricVehicleSettings(target == ProjectionTarget.Yadea, linkConnected)
                    }
                    SettingsPage.Display -> {
                        CarPlusDisplaySection(startup = startup, connected = linkConnected)
                        HudCustomizationSection()
                        AudioSection()
                        ResolutionSection()
                        ScreenResourceSection()
                    }
                    SettingsPage.Permissions -> {
                        PermissionSettingsSection()
                        ShizukuSection()
                    }
                    SettingsPage.Appearance -> AppearanceSection()
                    SettingsPage.Advanced -> {
                        IdentitySection(startup.shizukuReady)
                        ResetPairingSection()
                        if (developerMode) {
                            GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                                SwitchRow(
                                    title = stringResource(R.string.phone_show_developer_menu),
                                    subtitle = stringResource(R.string.phone_show_developer_menu_hint),
                                    checked = developerMenuVisible,
                                    onCheckedChange = { SettingsStore.developerMenuVisible = it },
                                )
                            }
                        }
                    }
                    SettingsPage.Developer -> GlassPanel(contentPadding = PaddingValues(16.dp)) {
                        Text(stringResource(R.string.phone_no_developer_options), color = TextSecondary,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                    SettingsPage.HeadUnitPicker -> Unit
                }
                Spacer(Modifier.height(8.dp + LocalFloatingNavBarClearance.current))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppearanceSection() {
    AppLanguageSetting()
    val mode = remember(io.github.cockpit.settings.SettingsRevision.value) { SettingsStore.appThemeMode }
    SectionLabel(stringResource(R.string.phone_theme_mode))
    GlassPanel(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        AdaptiveChoiceGroup(
            options = io.github.cockpit.settings.AppThemeMode.entries.map { it to it.label.localizedStatus() },
            selected = mode,
            onSelect = { SettingsStore.appThemeMode = it },
            labelStyle = MaterialTheme.typography.labelMedium,
        )
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.phone_theme_takes_effect), color = TextSecondary,
            style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.phone_phone_theme_hint), color = TextSecondary,
            style = MaterialTheme.typography.bodySmall)
    }
    GlassPanel(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        val dark = io.github.cockpit.ui.theme.LocalAppPalette.current.dark
        Text(stringResource(if (dark) R.string.phone_current_theme_dark else R.string.phone_current_theme_light),
            color = TextPrimary, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(if (dark) R.string.phone_dark_theme_palette else R.string.phone_light_theme_palette), color = TextSecondary,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SettingsMenuItem(title: String, description: String? = null, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick).padding(vertical = 16.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, color = TextPrimary, style = MaterialTheme.typography.titleSmall)
            if (description != null) {
                Text(description, color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(12.dp))
        Text("›", color = TextSecondary, style = MaterialTheme.typography.titleLarge)
    }
}

/* ---------- 内置无线调试 / Shizuku ---------- */

/**
 * 内置增强权限引擎入口（无线调试自托管 UID 2000 守护进程）。
 */
@Composable
private fun ShizukuSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by ShizukuTools.status.collectAsStateWithLifecycle()
    val brokerKind by ShellBrokerHub.activeKind.collectAsStateWithLifecycle()
    val builtInPid by ShellBrokerHub.builtInPid.collectAsStateWithLifecycle()
    val adbProgress by LocalAdbManager.progress.collectAsStateWithLifecycle()
    val rev = SettingsRevision.value
    val paired = remember(rev) { SettingsStore.internalAdbPaired }

    var resumeTick by remember { mutableIntStateOf(0) }
    val isOplus = remember { io.github.cockpit.session.OplusDeviceBrand.isOplus() }
    var oplusShellCheckFailed by remember { mutableStateOf(false) }
    var actionFeedback by remember { mutableStateOf<String?>(null) }
    var showManualDialog by remember { mutableStateOf(false) }

    val busy = adbProgress.phase == InternalShellPhase.Pairing || adbProgress.phase == InternalShellPhase.Starting

    LaunchedEffect(resumeTick, state, isOplus) {
        oplusShellCheckFailed = if (isOplus && state == ShizukuState.Ready) {
            withContext(Dispatchers.IO) { !ShizukuTools.probeShellHealth().ok }
        } else {
            false
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
                ShizukuTools.refresh(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val (headline, statusText, statusColor) = when {
        state == ShizukuState.Ready && brokerKind == ShellBrokerKind.BuiltIn -> Triple(
            if (builtInPid != null) "内置 Shell 引擎（PID $builtInPid）" else "内置 Shell 引擎",
            "已就绪",
            MintGreen,
        )
        busy -> Triple(
            "内置无线调试处理中",
            "进行中",
            ElectricCyan,
        )
        paired -> Triple(
            "内置无线调试已配对",
            "待启动",
            AmberWarning,
        )
        else -> Triple(
            "内置增强引擎未启动",
            "未启动",
            AmberWarning,
        )
    }

    val summaryHint = when {
        adbProgress.message != null && busy -> adbProgress.message!!
        state == ShizukuState.Ready && brokerKind == ShellBrokerKind.BuiltIn ->
            "内置 UID 2000 引擎运行中（仪表抠层、OPPO 快连避让、连车自动开 WLAN 与 5GHz 热点直连均就绪）。现在可关闭无线调试；未重启手机前持续生效。"
        paired ->
            "手机重启后，连接任意 Wi-Fi 并开启开发者选项「无线调试」，点下方「一键启动」即可免输配对码拉起。"
        else ->
            "首次在开发者选项开启「无线调试」并完成 6 位配对码配对，之后每次重启只需一键启动。"
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = "内置增强引擎（无线调试）")
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(statusColor),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = headline,
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextPrimary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = summaryHint,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            val feedback = adbProgress.message.takeIf { adbProgress.phase == InternalShellPhase.Error } ?: actionFeedback
            if (!feedback.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = feedback,
                    style = MaterialTheme.typography.labelSmall,
                    color = AmberWarning,
                )
            }
            if (oplusShellCheckFailed) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.phone_coloros_shizuku_restricted),
                    style = MaterialTheme.typography.bodySmall,
                    color = AmberWarning,
                )
            } else if (isOplus && state != ShizukuState.Ready) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.phone_coloros_shizuku_tip),
                    style = MaterialTheme.typography.labelSmall,
                    color = AmberWarning,
                )
            }
            Spacer(modifier = Modifier.height(12.dp))

            val isBuiltInReady = state == ShizukuState.Ready && brokerKind == ShellBrokerKind.BuiltIn

            fun launchNotificationPairing() {
                when (WirelessPairingService.start(context)) {
                    PairingServiceStartResult.Started -> {
                        actionFeedback = "已开启通知栏配对监听：请在「无线调试」中点「使用配对码配对设备」"
                        openDeveloperOptions(context)
                    }
                    PairingServiceStartResult.NotificationsUnavailable -> {
                        actionFeedback = "未授予通知权限或通知渠道已关闭，请直接用下方手动输入完成配对"
                        showManualDialog = true
                    }
                    PairingServiceStartResult.ServiceStartFailed -> {
                        actionFeedback = "通知栏监听启动受限，请直接用下方手动输入完成配对"
                        showManualDialog = true
                    }
                }
            }

            if (isBuiltInReady) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CapsuleButton(
                        text = stringResource(R.string.phone_refresh),
                        onClick = { ShizukuTools.refresh(context) },
                        modifier = Modifier.weight(1f),
                        filled = false,
                    )
                    CapsuleButton(
                        text = "停止内置守护",
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val stopped = ShellBrokerHub.stopBuiltInServer()
                                ShizukuTools.refresh(context)
                                withContext(Dispatchers.Main) {
                                    actionFeedback = if (stopped) "已发送停止指令，内置守护正在退出" else "未检测到活体内置守护或停止失败"
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        filled = false,
                        contentColor = CoralError,
                        borderColor = CoralError.copy(alpha = 0.45f),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CapsuleButton(
                        text = if (paired) "一键启动内置 Shell" else "无线调试配对",
                        onClick = {
                            if (paired) {
                                actionFeedback = null
                                scope.launch {
                                    val res = LocalAdbManager.startInternalShellServer(context)
                                    actionFeedback = res.message
                                }
                            } else {
                                launchNotificationPairing()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                        filled = true,
                    )
                    CapsuleButton(
                        text = if (paired) "重新配对" else "一键启动",
                        onClick = {
                            if (paired) {
                                launchNotificationPairing()
                            } else {
                                actionFeedback = null
                                scope.launch {
                                    val res = LocalAdbManager.startInternalShellServer(context)
                                    actionFeedback = res.message
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                        filled = false,
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CapsuleButton(
                        text = "手动输端口/配对码",
                        onClick = { showManualDialog = true },
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                        filled = false,
                    )
                    CapsuleButton(
                        text = stringResource(R.string.phone_refresh),
                        onClick = { ShizukuTools.refresh(context) },
                        modifier = Modifier.weight(1f),
                        filled = false,
                    )
                }
            }
        }
    }

    if (showManualDialog) {
        ManualWirelessAdbDialog(
            onDismiss = { showManualDialog = false },
            onPair = { port, code ->
                showManualDialog = false
                actionFeedback = null
                scope.launch {
                    val (pairRes, startRes) = LocalAdbManager.pairAndStart(context, "127.0.0.1", port, code)
                    actionFeedback = if (pairRes.ok) (startRes?.message ?: pairRes.message) else pairRes.message
                }
            },
            onConnect = { port ->
                showManualDialog = false
                actionFeedback = null
                scope.launch {
                    val startRes = LocalAdbManager.startInternalShellServer(context, manualPort = port)
                    actionFeedback = startRes.message
                }
            },
        )
    }
}

private fun openDeveloperOptions(context: android.content.Context) {
    val intents = listOf(
        android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
        android.content.Intent(android.provider.Settings.ACTION_SETTINGS),
    )
    for (intent in intents) {
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (launched) return
    }
}

@Composable
private fun ManualWirelessAdbDialog(
    onDismiss: () -> Unit,
    onPair: (port: Int, code: String) -> Unit,
    onConnect: (port: Int) -> Unit,
) {
    var pairMode by remember { mutableStateOf(true) }
    var portText by remember { mutableStateOf("") }
    var codeText by remember { mutableStateOf("") }
    val valid = portText.toIntOrNull()?.let { it in 1..65535 } == true &&
        (!pairMode || codeText.filter { it.isDigit() }.length == 6)

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动无线调试") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CapsuleButton(
                        text = "首次配对",
                        onClick = { pairMode = true },
                        modifier = Modifier.weight(1f),
                        filled = pairMode,
                    )
                    CapsuleButton(
                        text = "连接端口",
                        onClick = { pairMode = false },
                        modifier = Modifier.weight(1f),
                        filled = !pairMode,
                    )
                }
                Text(
                    text = if (pairMode) {
                        "填「使用配对码配对设备」弹窗里的 5 位端口与 6 位配对码。"
                    } else {
                        "填「无线调试」主界面「IP 地址和端口」冒号后面的 5 位连接端口。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
                androidx.compose.material3.OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("端口号（如 37845）") },
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (pairMode) {
                    androidx.compose.material3.OutlinedTextField(
                        value = codeText,
                        onValueChange = { codeText = it.filter { ch -> ch.isDigit() }.take(6) },
                        label = { Text("6 位配对码") },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = valid,
                onClick = {
                    val port = portText.toIntOrNull() ?: return@TextButton
                    if (pairMode) onPair(port, codeText) else onConnect(port)
                },
            ) {
                Text(if (pairMode) "配对并启动" else "连接并启动")
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

/* ---------- 设备身份（蓝牙 MAC） ---------- */

internal fun showId85MacWarning(id85: Boolean, saved: String?, observed: String?, shizukuReady: Boolean) =
    id85 && saved == null && observed == null && !shizukuReady

/**
 * 本机蓝牙 MAC：免 Shizuku 的手动入口。
 *
 * Android 6.0+ 应用层拿不到本机蓝牙地址，读 `settings/secure` 又要 Shizuku/root。
 * 部分接收端会核对 iAP2、mDNS 上报的身份与蓝牙配对地址。
 * 未收到车机邀请时，可填写本机真实蓝牙地址后重新连接。
 */
@Composable
private fun IdentitySection(shizukuReady: Boolean) {
    var dialogVisible by remember { mutableStateOf(false) }
    val version = SettingsRevision.value
    val saved = remember(version) { SettingsStore.savedPhoneMac.selection() }
    val pseudo = remember(version) { SettingsStore.stableDeviceId }
    val id85 = remember(version) { HeadUnitProfiles.current().id == HeadUnitProfiles.BMW_ID85.id }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_device_identity_bluetooth_mac))
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = saved.address ?: stringResource(R.string.phone_automatic),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = if (saved.address != null) ElectricCyan else TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            saved.address == null -> stringResource(R.string.phone_fallback_identifier, pseudo)
                            saved.source == PhoneMacSource.EXPLICIT -> stringResource(R.string.phone_manually_specified_address)
                            saved.source == PhoneMacSource.HISTORY -> stringResource(R.string.phone_previously_saved_address)
                            else -> stringResource(R.string.phone_automatically_saved_default_address)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                CapsuleButton(
                    text = stringResource(R.string.phone_enter_address),
                    onClick = { dialogVisible = true },
                    modifier = Modifier.height(44.dp),
                    filled = false,
                    contentColor = ElectricCyan,
                    borderColor = ElectricCyan.copy(alpha = 0.6f),
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            if (showId85MacWarning(id85, saved.address, SettingsStore.id85ObservedHardwareMac, shizukuReady)) {
                Text(
                    text = stringResource(R.string.phone_bmw_id85_mac_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = AmberWarning,
                )
                Spacer(modifier = Modifier.height(6.dp))
            }
            Text(
                text = if (id85) stringResource(R.string.phone_automatic_address_reconnect_hint)
                    else stringResource(R.string.phone_automatic_address_hint),
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary.copy(alpha = 0.75f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (dialogVisible) {
        ManualBtMacDialog(
            initial = saved.address.orEmpty(),
            onDismiss = { dialogVisible = false },
            onCleared = {
                SettingsStore.manualBtMac = null
                CockpitRepo.refreshSystemState()
                dialogVisible = false
            },
            onSaved = { value ->
                SettingsStore.manualBtMac = value
                CockpitRepo.refreshSystemState()
                dialogVisible = false
            },
        )
    }
}

/** 手动填写本机蓝牙 MAC（格式校验后才允许保存）。 */
@Composable
private fun ManualBtMacDialog(
    initial: String,
    onDismiss: () -> Unit,
    onCleared: () -> Unit,
    onSaved: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val trimmed = text.trim()
    val valid = io.github.cockpit.net.PhoneIdentitySnapshot.normalize(trimmed) != null

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(io.github.cockpit.ui.theme.ScrimDeepSpace)
                .pointerInput(Unit) { detectTapGestures { onDismiss() } }
                .padding(20.dp)
                .navigationBarsPadding()
                .imePadding(),
            contentAlignment = Alignment.Center,
        ) {
            GlassPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) { detectTapGestures { } },
                contentPadding = PaddingValues(20.dp),
            ) {
                Text(
                    text = stringResource(R.string.phone_phone_bluetooth_mac),
                    style = MaterialTheme.typography.titleLarge,
                    color = TextPrimary,
                )
                Text(
                    text = stringResource(R.string.phone_phone_mac_instructions,
                        "adb shell settings get secure bluetooth_address\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    modifier = Modifier.padding(top = 6.dp, bottom = 16.dp),
                )
                DialogTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = stringResource(R.string.phone_phone_mac_example),
                    keyboardType = KeyboardType.Ascii,
                )
                if (trimmed.isNotEmpty() && !valid) {
                    Text(
                        text = stringResource(R.string.phone_invalid_mac_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = CoralError,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Spacer(modifier = Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CapsuleButton(
                        text = stringResource(R.string.phone_clear),
                        onClick = onCleared,
                        modifier = Modifier.height(44.dp),
                        filled = false,
                        contentColor = AmberWarning,
                        borderColor = AmberWarning.copy(alpha = 0.5f),
                        horizontalPadding = 14.dp,
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    CapsuleButton(
                        text = stringResource(R.string.phone_cancel),
                        onClick = onDismiss,
                        modifier = Modifier.height(44.dp),
                        filled = false,
                        contentColor = TextSecondary,
                        borderColor = StrokeGlass,
                        horizontalPadding = 14.dp,
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    CapsuleButton(
                        text = stringResource(R.string.phone_save),
                        onClick = { onSaved(trimmed) },
                        modifier = Modifier.height(44.dp),
                        enabled = valid,
                        filled = true,
                        horizontalPadding = 14.dp,
                    )
                }
            }
        }
    }
}

/* ---------- 权限与系统设置 ---------- */

/**
 * 设置页的权限入口（与首页的「权限检查」卡互补）：
 * 首页卡片在必需项齐备后会隐藏/可收起，这里**常驻**，方便随时回来复查或改系统开关。
 */
@Composable
private fun PermissionSettingsSection() {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val summary = remember(version) { AppPermissions.summary(context) }
    val missing = remember(version) { AppPermissions.missingRequired(context) }

    // 从系统设置页返回后自动刷新状态
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) version++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { version++ }
    val carCallAccess = remember(version) { io.github.cockpit.iap2.Iap2InCallService.access(context) }
    val missingPhonePermissions = buildList {
        if (!carCallAccess.phoneState) add(Manifest.permission.READ_PHONE_STATE)
        if (!carCallAccess.callPhone) add(Manifest.permission.CALL_PHONE)
    }
    val missingPhoneListPermissions = remember(context, version) {
        listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG).filter {
            context.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    val essentialsOk = missing.isEmpty()
    val missingNames = buildList {
        if (!summary.nearby) add(stringResource(R.string.phone_nearby_devices))
        if (summary.locationRequired && !summary.location) add(stringResource(R.string.phone_location))
        if (summary.notificationRequired && !summary.notification) add(stringResource(R.string.phone_notifications))
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_permissions_and_system_settings))
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (essentialsOk) stringResource(R.string.phone_required_permissions_granted) else stringResource(R.string.phone_missing_required_permissions, missingNames.size),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (essentialsOk) MintGreen else AmberWarning,
                    )
                    Text(
                        text = if (essentialsOk) {
                            stringResource(R.string.phone_nearby_notification_granted)
                        } else {
                            stringResource(R.string.phone_missing_permissions_message, missingNames.joinToString(stringResource(R.string.phone_list_separator)))
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = stringResource(R.string.phone_refresh),
                    style = MaterialTheme.typography.labelMedium,
                    color = ElectricCyan,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { version++ }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }

            if (!essentialsOk) {
                Spacer(modifier = Modifier.height(10.dp))
                CapsuleButton(
                    text = stringResource(R.string.phone_grant_missing_permissions),
                    onClick = {
                        val all = missing.flatMap { AppPermissions.perms(it).toList() }.distinct()
                        if (all.isNotEmpty()) launcher.launch(all.toTypedArray())
                    },
                    modifier = Modifier.fillMaxWidth(),
                    filled = true,
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))

            InfoRow(
                label = stringResource(R.string.phone_autostart),
                value = when (summary.autostart) {
                    true -> stringResource(R.string.phone_allowed)
                    false -> stringResource(R.string.phone_blocked)
                    null -> stringResource(R.string.phone_open_settings)
                },
                onClick = {
                    if (!AppPermissions.openAutostartSettings(context)) {
                        AppPermissions.openAppDetails(context)
                    }
                },
            )
            InfoRow(
                label = stringResource(R.string.phone_battery_optimization_exemption),
                value = if (summary.batteryWhitelisted) stringResource(R.string.phone_exempt) else stringResource(R.string.phone_open_settings),
                onClick = { AppPermissions.requestIgnoreBatteryOptimizations(context) },
            )
            InfoRow(
                label = stringResource(R.string.phone_overlay_system_setting),
                value = if (summary.overlay) stringResource(R.string.phone_allowed) else stringResource(R.string.phone_open_settings),
                onClick = { AppPermissions.openOverlaySettings(context) },
            )
            InfoRow(
                label = stringResource(R.string.phone_music_card_notification_access),
                value = if (io.github.cockpit.carui.MusicBridge.hasAccess(context)) stringResource(R.string.phone_granted) else stringResource(R.string.phone_open_settings),
                onClick = { io.github.cockpit.carui.MusicBridge.openAccessSettings(context) },
            )
            InfoRow(
                label = stringResource(R.string.phone_phone_state),
                value = when {
                    !carCallAccess.phoneState -> stringResource(R.string.phone_request_permission)
                    !carCallAccess.callPhone -> stringResource(R.string.phone_grant_dialing_permission)
                    carCallAccess.canManage -> stringResource(R.string.phone_granted_system_call_controls_available)
                    else -> stringResource(R.string.phone_granted_system_call_controls_unavailable)
                },
                onClick = {
                    if (missingPhonePermissions.isEmpty()) AppPermissions.openAppDetails(context)
                    else launcher.launch(missingPhonePermissions.toTypedArray())
                },
            )
            InfoRow(
                label = stringResource(R.string.phone_car_lists),
                value = stringResource(when (missingPhoneListPermissions.size) {
                    0 -> R.string.phone_granted
                    1 -> R.string.phone_car_lists_partial
                    else -> R.string.phone_request_permission
                }),
                onClick = {
                    if (missingPhoneListPermissions.isEmpty()) AppPermissions.openAppDetails(context)
                    else launcher.launch(missingPhoneListPermissions.toTypedArray())
                },
            )
            InfoRow(
                label = stringResource(R.string.phone_system_permission_settings),
                value = stringResource(R.string.phone_open),
                onClick = { AppPermissions.openAppDetails(context) },
            )

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.phone_system_settings_state_hint),
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary.copy(alpha = 0.75f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/* ---------- 目标车机 ---------- */

@Composable
private fun TargetCarSection() {
    val revision = io.github.cockpit.settings.SettingsRevision.value
    val targetMac = SettingsStore.targetCarMac
    var expanded by rememberSaveable { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val selectCar = rememberCarSelection()
    val scope = rememberCoroutineScope()
    var pendingClear by remember { mutableStateOf<Pair<String, String>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    val enhanced = remember(expanded, revision) {
        io.github.cockpit.autowake.CarCompanionWake.associatedAddresses(context)
    }
    // 已配对设备（下拉候选）。BLUETOOTH_CONNECT 未授予时给空表，
    // 保留未指定目标和历史记录，不执行主动扫描。
    val bonded = remember(expanded) {
        runCatching {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                emptyList<PairedReceiver>()
            } else {
                BluetoothAdapter.getDefaultAdapter()
                    ?.bondedDevices
                    ?.map { PairedReceiver(it.address, it.name.orEmpty()) }
                    .orEmpty()
            }
        }.getOrDefault(emptyList())
    }

    // Keep saved CarPlay receivers visible even if their system Bluetooth bond was removed.
    val language = remember(context, LocalConfiguration.current) { context.profileLanguage() }
    val candidates = remember(bonded, revision, language) {
        val catalog = HeadUnitProfiles.catalog()
        val history = SettingsStore.pairedCars.mapNotNull(PairedReceiver::fromRecord)
        (bonded.filter { it.deviceName != null } + history + bonded)
            .distinctBy { it.mac.uppercase(java.util.Locale.ROOT) }.map { receiver ->
                val label = receiver.displayName { id ->
                    val selection = catalog.select(id)
                    (selection.profile ?: selection.lockedProfile)?.displayText(language)?.label
                }
                receiver to label
            }.sortedBy { it.second }
    }
    val targetName = SettingsStore.targetCarName ?: candidates.firstOrNull { (receiver, _) ->
        receiver.mac.equals(targetMac, true) && receiver.fallbackProfileId != null
    }?.second ?: targetMac ?: stringResource(R.string.phone_no_head_unit_selected)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_target_head_unit))
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Box {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { expanded = true }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = targetName,
                            style = MaterialTheme.typography.titleMedium,
                            color = if (targetMac == null) TextSecondary else TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.phone_choose_target_for_discovery),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                        )
                    }
                    Text(
                        text = "▾",
                        style = MaterialTheme.typography.titleMedium,
                        color = ElectricCyan,
                    )
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier.width(352.dp),
                    shape = RoundedCornerShape(14.dp),
                    containerColor = SurfaceInset,
                    border = androidx.compose.foundation.BorderStroke(1.dp, StrokeGlass),
                ) {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = stringResource(R.string.phone_any_head_unit),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (targetMac == null) ElectricCyan else TextPrimary,
                                )
                                Text(
                                    text = stringResource(R.string.phone_any_head_unit_hint),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSecondary,
                                )
                            }
                        },
                        onClick = {
                            selectCar(null, null)
                            expanded = false
                        },
                    )
                    if (candidates.isNotEmpty()) {
                        HorizontalDivider(color = StrokeGlass)
                        candidates.forEach { (receiver, name) ->
                            val mac = receiver.mac
                            val pairedAt = SettingsStore.pairedCarAt(mac)
                            val paired = SettingsStore.isCarPaired(mac)
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            text = name.ifBlank { stringResource(R.string.phone_unnamed_device) },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (mac.equals(targetMac, ignoreCase = true)) ElectricCyan else TextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (paired) {
                                                TargetCarBadge(if (pairedAt != null) stringResource(R.string.phone_paired_age_prefix, agoText(pairedAt)) else stringResource(R.string.phone_paired))
                                            }
                                            if (enhanced.any { it.equals(mac, ignoreCase = true) }) {
                                                if (paired) Spacer(modifier = Modifier.width(6.dp))
                                                TargetCarBadge(stringResource(R.string.phone_enhanced_discovery))
                                            }
                                        }
                                        Text(
                                            text = mac,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextSecondary,
                                        )
                                    }
                                },
                                onClick = {
                                    expanded = false
                                    selectCar(mac, receiver.deviceName)
                                },
                                trailingIcon = if (paired) ({
                                    TextButton(
                                        enabled = !clearing,
                                        onClick = {
                                            expanded = false
                                            pendingClear = mac to name
                                        },
                                    ) {
                                        Text(stringResource(R.string.phone_clear_pairing), color = AmberWarning, style = MaterialTheme.typography.labelMedium)
                                    }
                                }) else null,
                            )
                        }
                    }
                }
            }
        }
    }

    val pending = pendingClear
    if (pending != null) {
        ResetPairingDialog(
            targetName = pending.second.ifBlank { stringResource(R.string.phone_unnamed_device) },
            onDismiss = { pendingClear = null },
            onConfirm = {
                pendingClear = null
                clearing = true
                scope.launch {
                    try {
                        val result = CockpitRepo.resetPairingIdentity(pending.first)
                        android.widget.Toast.makeText(context, result.localizedStatus(context), android.widget.Toast.LENGTH_LONG).show()
                    } finally { clearing = false }
                }
            },
        )
    }

}

@Composable
private fun ResetPairingSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var resetConfirm by remember { mutableStateOf(false) }
    var resetting by remember { mutableStateOf(false) }
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .clickable(enabled = !resetting) { resetConfirm = true }.padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.phone_clear_all_pairing_identities), style = MaterialTheme.typography.titleSmall, color = AmberWarning)
                Text(
                    stringResource(R.string.phone_reset_pairing_hint),
                    style = MaterialTheme.typography.bodySmall, color = TextSecondary,
                )
            }
            Text("›", style = MaterialTheme.typography.titleLarge, color = AmberWarning)
        }
    }
    if (resetConfirm) {
        ResetPairingDialog(
            onDismiss = { resetConfirm = false },
            onConfirm = {
                resetConfirm = false
                resetting = true
                scope.launch {
                    try {
                        val result = CockpitRepo.resetAllPairingIdentities()
                        android.widget.Toast.makeText(context, result.localizedStatus(context), android.widget.Toast.LENGTH_LONG).show()
                    } finally { resetting = false }
                }
            },
        )
    }
}

@Composable
private fun TargetCarBadge(text: String) {
    Text(text = text, style = MaterialTheme.typography.labelSmall, color = ElectricCyan,
        maxLines = 1,
        modifier = Modifier.background(ElectricCyan.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/** 「重置配对身份」确认弹窗：写清会删什么、以及车机端也要删。 */
@Composable
internal fun ResetPairingDialog(
    targetName: String? = null,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(io.github.cockpit.ui.theme.ScrimDeepSpace)
                .pointerInput(Unit) { detectTapGestures { onDismiss() } }
                .padding(20.dp)
                .navigationBarsPadding(),
            contentAlignment = Alignment.Center,
        ) {
            GlassPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) { detectTapGestures { } },
                contentPadding = PaddingValues(20.dp),
            ) {
                Text(
                    text = if (targetName == null) stringResource(R.string.phone_clear_all_pairing_identities) else stringResource(R.string.phone_reset_head_unit_pairing),
                    style = MaterialTheme.typography.titleLarge,
                    color = TextPrimary,
                )
                Text(
                    text = if (targetName == null) {
                        stringResource(R.string.phone_reset_all_warning)
                    } else stringResource(R.string.phone_reset_single_warning, targetName),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(modifier = Modifier.height(20.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spacer(modifier = Modifier.weight(1f))
                    CapsuleButton(
                        text = stringResource(R.string.phone_cancel),
                        onClick = onDismiss,
                        modifier = Modifier.height(44.dp),
                        filled = false,
                        contentColor = TextSecondary,
                        borderColor = StrokeGlass,
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    CapsuleButton(
                        text = if (targetName == null) stringResource(R.string.phone_clear_all) else stringResource(R.string.phone_clear_this_head_unit),
                        onClick = onConfirm,
                        modifier = Modifier.height(44.dp),
                        filled = true,
                        containerColor = AmberWarning,
                        contentColor = io.github.cockpit.ui.theme.InkBlack,
                        borderColor = AmberWarning,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DialogTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    keyboardType: KeyboardType,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        shape = RoundedCornerShape(14.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = SurfaceInset,
            unfocusedContainerColor = SurfaceInset,
            focusedTextColor = TextPrimary,
            unfocusedTextColor = TextPrimary,
            cursorColor = ElectricCyan,
            focusedLabelColor = ElectricCyan,
            unfocusedLabelColor = TextSecondary,
            focusedIndicatorColor = ElectricCyan,
            unfocusedIndicatorColor = StrokeGlass,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

/* ---------- 分辨率 / 帧率 ---------- */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ResolutionSection() {
    val defaultSize = SettingsStore.defaultVideoSize()
    val initialSize = remember { SettingsStore.effectiveFallbackVideoSize }
    var widthText by rememberSaveable { mutableStateOf(initialSize.first.toString()) }
    var heightText by rememberSaveable { mutableStateOf(initialSize.second.toString()) }
    var fps by rememberSaveable { mutableStateOf(SettingsStore.videoFps) }
    var videoCodec by rememberSaveable { mutableStateOf(SettingsStore.videoCodec) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_resolution_and_frame_rate))
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        ) {
            Text(
                text = stringResource(R.string.phone_fallback_resolution_hint, "${defaultSize.first}×${defaultSize.second}"),
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = widthText,
                    onValueChange = { s ->
                        widthText = s.filter { it.isDigit() }.take(5)
                        widthText.toIntOrNull()?.let { if (it >= 320) SettingsStore.videoWidth = it }
                    },
                    label = { Text(stringResource(R.string.phone_width), style = MaterialTheme.typography.labelMedium) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = heightText,
                    onValueChange = { s ->
                        heightText = s.filter { it.isDigit() }.take(5)
                        heightText.toIntOrNull()?.let { if (it >= 240) SettingsStore.videoHeight = it }
                    },
                    label = { Text(stringResource(R.string.phone_height), style = MaterialTheme.typography.labelMedium) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        SettingsStore.resetVideoSize()
                        widthText = defaultSize.first.toString()
                        heightText = defaultSize.second.toString()
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(stringResource(R.string.phone_restore_defaults), style = MaterialTheme.typography.labelMedium)
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            AdaptiveChoiceGroup(
                options = listOf(
                    (SettingsStore.BMW_ID85_DEFAULT_VIDEO_WIDTH to SettingsStore.BMW_ID85_DEFAULT_VIDEO_HEIGHT) to stringResource(R.string.phone_resolution_preset_bmw_m2),
                    (1920 to 1080) to "1920×1080",
                    (2560 to 960) to "2560×960",
                ),
                selected = (widthText.toIntOrNull() ?: 0) to (heightText.toIntOrNull() ?: 0),
                onSelect = { (w, h) ->
                    SettingsStore.videoWidth = w
                    SettingsStore.videoHeight = h
                    widthText = w.toString()
                    heightText = h.toString()
                },
                labelStyle = MaterialTheme.typography.labelSmall,
            )
            Spacer(modifier = Modifier.height(12.dp))
            FpsSegment(fps) { selected ->
                fps = selected
                SettingsStore.videoFps = selected
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(stringResource(R.string.phone_video_codec_next_connection), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            AdaptiveChoiceGroup(
                options = listOf("h264" to "H.264", "hevc" to stringResource(R.string.phone_prefer_hevc)),
                selected = videoCodec,
                onSelect = { videoCodec = it; SettingsStore.videoCodec = it },
                labelStyle = MaterialTheme.typography.labelMedium,
            )
            Text(stringResource(R.string.phone_hevc_fallback_hint),
                style = MaterialTheme.typography.bodySmall, color = TextSecondary)

        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FpsSegment(fps: Int, onFpsChanged: (Int) -> Unit) {
    Text(
        text = stringResource(R.string.phone_frame_rate),
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary,
    )
    Spacer(modifier = Modifier.height(8.dp))
    AdaptiveChoiceGroup(
        options = FpsOptions.map { it to "$it fps" },
        selected = fps,
        onSelect = onFpsChanged,
        labelStyle = MaterialTheme.typography.labelMedium,
    )
    Text(
        text = stringResource(R.string.phone_frame_rate_hint),
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary,
    )
}

/* ---------- 开关组 ---------- */

@Composable
private fun AutoConnectSection(
    startup: io.github.cockpit.session.StartupReadiness,
    connected: Boolean = false,
) {
    val context = LocalContext.current
    val revision = SettingsRevision.value
    val scope = rememberCoroutineScope()
    var autoConnect by remember(revision) { mutableStateOf(SettingsStore.autoConnect) }
    var autoEnableWifi by remember(revision) { mutableStateOf(SettingsStore.autoEnableWifiOnConnect) }
    var autoPauseQuickConnect by remember(revision) { mutableStateOf(SettingsStore.oppoAutoPauseQuickConnect) }
    val profile = remember(revision) { HeadUnitProfiles.selection().profile }
    val target = SettingsStore.targetCarMac
    val supportsCompatibility = profile?.offersCompatibilityCaff == true
    val compatibilityEnabled = supportsCompatibility && SettingsStore.compatibilityCaffEnabled(target)
    val autoPauseSubtitle = when {
        autoConnect && SettingsStore.standbyPaused -> stringResource(R.string.notification_standby_paused)
        autoConnect && CockpitRepo.isQuietHoursActiveNow() -> {
            val now = java.time.ZonedDateTime.now()
            val until = CockpitRepo.quietHoursState(now).activeUntilLocal
            if (until != null) {
                val label = io.github.cockpit.session.QuietHoursPolicy.formatUntil(
                    until, now, stringResource(R.string.phone_quiet_hours_tomorrow),
                )
                stringResource(R.string.phone_quiet_hours_home_hint_until, label)
            } else {
                stringResource(R.string.phone_quiet_hours_home_hint)
            }
        }
        startup.automaticReady -> stringResource(R.string.phone_auto_connect_ready)
        else -> stringResource(
            R.string.phone_complete_first,
            startup.automaticIssues.joinToString(stringResource(R.string.phone_issue_separator)) { it.localizedStatus(context) },
        )
    }
    GlassPanel(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp)) {
            SwitchRow(
                title = stringResource(R.string.phone_auto_connect_setting),
                subtitle = autoPauseSubtitle,
                checked = autoConnect,
                enabled = startup.automaticReady || autoConnect,
                onCheckedChange = {
                    scope.launch {
                        if (it && startup.source == "car_ui" && !ShizukuTools.verifyReady()) return@launch
                        if (it && startup.source != SettingsStore.carSource) return@launch
                        CockpitRepo.setAutoConnect(context, it)
                        autoConnect = SettingsStore.autoConnect
                    }
                },
            )
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
            SwitchRow(
                title = stringResource(R.string.phone_auto_enable_wifi_title),
                subtitle = stringResource(
                    if (startup.shizukuReady) R.string.phone_auto_enable_wifi_ready_hint
                    else R.string.phone_auto_enable_wifi_engine_hint
                ),
                checked = autoEnableWifi,
                onCheckedChange = { enabled ->
                    SettingsStore.autoEnableWifiOnConnect = enabled
                    autoEnableWifi = SettingsStore.autoEnableWifiOnConnect
                    CockpitRepo.log("AUTO-WIFI: 连车自动开启 WLAN 开关=${if (enabled) "开" else "关"}")
                },
            )
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
            SwitchRow(
                title = stringResource(R.string.phone_oppo_auto_pause_quick_connect),
                subtitle = stringResource(R.string.phone_oppo_auto_pause_quick_connect_hint),
                checked = autoPauseQuickConnect,
                onCheckedChange = { enabled ->
                    SettingsStore.oppoAutoPauseQuickConnect = enabled
                    autoPauseQuickConnect = enabled
                },
                enabled = !connected,
            )
            if (supportsCompatibility) {
                HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
                SwitchRow(
                    title = stringResource(R.string.phone_compatibility_caff),
                    subtitle = stringResource(if (target == null) R.string.phone_compatibility_caff_choose_car
                        else R.string.phone_compatibility_caff_hint),
                    checked = compatibilityEnabled,
                    enabled = target != null,
                    onCheckedChange = { enabled ->
                        if (target != null) {
                            SettingsStore.setCompatibilityCaffEnabled(target, enabled)
                            CockpitRepo.startAutomaticListening(context)
                        }
                    },
                )
                Text(stringResource(R.string.phone_compatibility_caff_scope),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 8.dp))
            }
    }
}

@Composable
private fun ScreenResourceSection() {
    var resourceLifecycle by rememberSaveable { mutableStateOf(SettingsStore.screenResourceLifecycle) }
    val profileLifecycle = remember(io.github.cockpit.settings.SettingsRevision.value) {
        io.github.cockpit.headunit.HeadUnitProfiles.current().useScreenResourceLifecycle
    }
    if (!profileLifecycle) {
        GlassPanel(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp)) {
            SwitchRow(
                title = stringResource(R.string.phone_screen_ownership_setting),
                subtitle = stringResource(R.string.phone_screen_ownership_hint),
                checked = resourceLifecycle,
                onCheckedChange = {
                    SettingsStore.screenResourceLifecycle = it
                    resourceLifecycle = SettingsStore.screenResourceLifecycle
                    CockpitRepo.log("SCREEN-LIFECYCLE: 实验开关=${if (it) "开" else "关"}，下次连接生效")
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioSection() {
    var ringtone by remember { mutableStateOf(SettingsStore.carRingtone) }
    var codec by rememberSaveable { mutableStateOf(SettingsStore.audioCodec) }
    var softwareAac by rememberSaveable { mutableStateOf(SettingsStore.softwareAacEncoder) }
    var independentNavigationAudio by rememberSaveable { mutableStateOf(SettingsStore.independentNavigationAudio) }
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Text(stringResource(R.string.phone_audio_format), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        Spacer(Modifier.height(8.dp))
        AdaptiveChoiceGroup(
            options = listOf("auto" to stringResource(R.string.phone_automatic), "pcm" to "PCM", "aac" to stringResource(R.string.phone_prefer_aac)),
            selected = codec,
            onSelect = { codec = it; SettingsStore.audioCodec = it },
            labelStyle = MaterialTheme.typography.labelMedium,
        )
        Text(stringResource(R.string.phone_audio_format_hint),
            style = MaterialTheme.typography.bodySmall, color = TextSecondary,
            modifier = Modifier.padding(vertical = 10.dp))
        SwitchRow(
            title = stringResource(R.string.phone_software_aac_encoder),
            subtitle = stringResource(R.string.phone_software_aac_encoder_hint),
            checked = softwareAac,
            onCheckedChange = {
                SettingsStore.softwareAacEncoder = it
                softwareAac = it
            },
        )
        SwitchRow(
            title = stringResource(R.string.phone_separate_navigation_audio_channel),
            subtitle = stringResource(R.string.phone_navigation_audio_hint),
            checked = independentNavigationAudio,
            onCheckedChange = {
                SettingsStore.independentNavigationAudio = it
                independentNavigationAudio = it
            },
        )
        SwitchRow(
            title = stringResource(R.string.phone_car_ringtone),
            subtitle = stringResource(R.string.phone_car_ringtone_hint),
            checked = ringtone,
            onCheckedChange = {
                SettingsStore.carRingtone = it
                ringtone = it
            },
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    dimDisabledSubtitle: Boolean = true,
) {
    // 依赖项关闭时整行置灰、不可点（例如「待机通知」依赖「上车自动连接」）
    val rowAlpha = if (enabled) 1f else 0.45f
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .heightIn(min = 56.dp)
            .padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary.copy(alpha = rowAlpha),
                modifier = Modifier.weight(1f),
            )
            GlassSwitch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
            )
        }
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = if (dimDisabledSubtitle) TextSecondary.copy(alpha = rowAlpha) else TextSecondary,
        )
    }
}

/** 「3 分钟前」这类相对时间；用于远程车型列表的更新时间提示。 */
@Composable
private fun agoText(atMillis: Long): String {
    val minutes = (System.currentTimeMillis() - atMillis) / 60_000
    return when {
        minutes < 1 -> stringResource(R.string.phone_just_now)
        minutes < 60 -> stringResource(R.string.phone_minutes_ago, minutes)
        minutes < 60 * 24 -> stringResource(R.string.phone_hours_ago, minutes / 60)
        else -> stringResource(R.string.phone_days_ago, minutes / (60 * 24))
    }
}

/* ---------- 车机档案（品牌/型号） ---------- */

@Composable
private fun HeadUnitSection(target: ProjectionTarget, connected: Boolean, onOpenPicker: (() -> Unit)?) {
    val context = LocalContext.current
    val selection = remember(SettingsRevision.value) { io.github.cockpit.headunit.HeadUnitProfiles.selection() }
    val current = selection.profile ?: selection.lockedProfile
    LocalConfiguration.current
    val badge = current?.badgeKey.orEmpty()
    val label = selection.displayLabel(context)
    val profileText = current?.displayText(context)
    val model = profileText?.model
    val description = selection.blockReason(context) ?: profileText?.notes.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_head_unit_profile))
        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .then(if (onOpenPicker != null) Modifier.clickable(enabled = !connected, onClick = onOpenPicker) else Modifier)
                    .padding(vertical = 14.dp, horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CarBrandBadge(badge, label, size = 46.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(label, color = TextPrimary, style = MaterialTheme.typography.titleMedium)
                    model?.takeIf { it.isNotBlank() }?.let {
                        Text(it, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                    if (description.isNotBlank()) {
                        Text(description, style = MaterialTheme.typography.bodySmall,
                            color = if (selection.blockReason == null) TextSecondary else AmberWarning)
                    }
                }
                if (onOpenPicker != null) {
                    Text("›", color = if (connected) TextSecondary else ElectricCyan,
                        style = MaterialTheme.typography.titleLarge)
                }
            }
        }
        if (onOpenPicker != null && connected) {
            Text(stringResource(R.string.phone_disconnect_to_change_profile), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CarPlusDisplaySection(
    startup: io.github.cockpit.session.StartupReadiness,
    connected: Boolean,
) {
    val revision = SettingsRevision.value
    val shizukuState by ShizukuTools.status.collectAsStateWithLifecycle()
    var syncNightMode by remember(revision) { mutableStateOf(SettingsStore.carPlusSyncNightMode) }
    val carPlusActive = startup.source == "carwith" && startup.carWithSourceProvider == CarWithSourceProvider.Oppo
    GlassPanel(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp)) {
        InstrumentMapSwitch("carwith", connected, shizukuState, sourceReady = carPlusActive)
        HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
        SwitchRow(
            title = stringResource(R.string.phone_carplus_sync_night_mode),
            subtitle = stringResource(R.string.phone_carplus_sync_night_mode_hint),
            checked = syncNightMode,
            onCheckedChange = {
                SettingsStore.carPlusSyncNightMode = it
                syncNightMode = it
                if (!it) CockpitRepo.restoreCarPlusNightModeNow()
            },
            enabled = true,
        )
        HorizontalDivider(color = StrokeGlass.copy(alpha = 0.6f))
        CarPlusSettingsShortcut(enabled = !connected)
    }
}

@Composable
private fun HudCustomizationSection() {
    val revision = SettingsRevision.value
    var hudEnabled by remember(revision) { mutableStateOf(SettingsStore.hudCustomizationEnabled) }
    var compactNav by remember(revision) { mutableStateOf(SettingsStore.hudCompactNavText) }
    var focusLane by remember(revision) { mutableStateOf(SettingsStore.hudFocusBestLane) }
    var cleanMedia by remember(revision) { mutableStateOf(SettingsStore.hudCleanMediaText) }
    var formatCaller by remember(revision) { mutableStateOf(SettingsStore.hudFormatCallerDisplay) }
    var subLineMode by remember(revision) { mutableStateOf(SettingsStore.hudNavSubLineMode) }
    var lyricMode by remember(revision) { mutableStateOf(SettingsStore.hudLyricMode) }

    GlassPanel(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.phone_hud_section_title),
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary,
            )
            Text(
                text = stringResource(R.string.phone_hud_section_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
            )
            SwitchRow(
                title = stringResource(R.string.phone_hud_master_enable),
                subtitle = stringResource(R.string.phone_hud_master_enable_hint),
                checked = hudEnabled,
                onCheckedChange = {
                    SettingsStore.hudCustomizationEnabled = it
                    hudEnabled = it
                    io.github.cockpit.carui.MusicBridge.refreshHudLyricsSetting()
                },
            )
            if (hudEnabled) {
                HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                SwitchRow(
                    title = stringResource(R.string.phone_hud_compact_nav),
                    subtitle = stringResource(R.string.phone_hud_compact_nav_hint),
                    checked = compactNav,
                    onCheckedChange = {
                        SettingsStore.hudCompactNavText = it
                        compactNav = it
                    },
                )
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
            SwitchRow(
                title = stringResource(R.string.phone_hud_focus_lane),
                subtitle = stringResource(R.string.phone_hud_focus_lane_hint),
                checked = focusLane,
                onCheckedChange = {
                    SettingsStore.hudFocusBestLane = it
                    focusLane = it
                },
            )
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
            SwitchRow(
                title = stringResource(R.string.phone_hud_clean_media),
                subtitle = stringResource(R.string.phone_hud_clean_media_hint),
                checked = cleanMedia,
                onCheckedChange = {
                    SettingsStore.hudCleanMediaText = it
                    cleanMedia = it
                },
            )
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
            SwitchRow(
                title = stringResource(R.string.phone_hud_format_caller),
                subtitle = stringResource(R.string.phone_hud_format_caller_hint),
                checked = formatCaller,
                onCheckedChange = {
                    SettingsStore.hudFormatCallerDisplay = it
                    formatCaller = it
                },
            )
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.phone_hud_subline_title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextPrimary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val options = listOf(
                        io.github.cockpit.navigation.HudSubLineMode.ORIGINAL to R.string.phone_hud_subline_original,
                        io.github.cockpit.navigation.HudSubLineMode.ETA to R.string.phone_hud_subline_eta,
                        io.github.cockpit.navigation.HudSubLineMode.LYRIC to R.string.phone_hud_subline_lyric,
                    )
                    for ((mode, labelRes) in options) {
                        CapsuleButton(
                            text = stringResource(labelRes),
                            onClick = {
                                SettingsStore.hudNavSubLineMode = mode
                                subLineMode = mode
                            },
                            modifier = Modifier.weight(1f),
                            filled = subLineMode == mode,
                        )
                    }
                }
            }
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.phone_hud_lyric_title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextPrimary,
                )
                Text(
                    text = stringResource(R.string.phone_hud_lyric_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val lyricOptions = listOf(
                        io.github.cockpit.navigation.HudLyricMode.OFF to R.string.phone_hud_lyric_off,
                        io.github.cockpit.navigation.HudLyricMode.WHEN_IDLE to R.string.phone_hud_lyric_idle,
                        io.github.cockpit.navigation.HudLyricMode.ALWAYS_WITH_NAV to R.string.phone_hud_lyric_coexist,
                    )
                    for ((mode, labelRes) in lyricOptions) {
                        CapsuleButton(
                            text = stringResource(labelRes),
                            onClick = {
                                SettingsStore.hudLyricMode = mode
                                lyricMode = mode
                                io.github.cockpit.carui.MusicBridge.refreshHudLyricsSetting()
                            },
                            modifier = Modifier.weight(1f),
                            filled = lyricMode == mode,
                        )
                    }
                }
            }
            }
        }
    }
}

internal class ShizukuSwitchState(
    saved: Boolean,
    connected: Boolean,
    shizukuReady: Boolean,
    sourceReady: Boolean = true,
) {
    // Keep the user's opt-in across a temporary service stop without showing it as active.
    val checked = saved && shizukuReady && sourceReady
    val enabled = !connected && shizukuReady && sourceReady

    fun canChange(readyNow: Boolean, connectedNow: Boolean = false, sameSource: Boolean = true) =
        enabled && readyNow && !connectedNow && sameSource
}

internal fun instrumentMapHint(
    system: Boolean,
    connected: Boolean,
    permission: ShizukuState,
    sourceReady: Boolean = true,
): Int = when {
    !sourceReady -> R.string.phone_carwith_unavailable
    permission == ShizukuState.NotInstalled -> R.string.phone_instrument_map_install_shizuku
    permission == ShizukuState.NotRunning -> R.string.phone_instrument_map_start_shizuku
    permission == ShizukuState.NotGranted -> R.string.phone_instrument_map_authorize_shizuku
    connected -> R.string.phone_instrument_map_disconnect
    system -> R.string.phone_system_instrument_map_hint
    else -> R.string.phone_instrument_map_hint
}

@Composable
private fun InstrumentMapSwitch(
    source: String,
    connected: Boolean,
    shizukuState: ShizukuState,
    sourceReady: Boolean = true,
) {
    val shizukuReady = shizukuState == ShizukuState.Ready
    val scope = rememberCoroutineScope()
    val connectedNow by androidx.compose.runtime.rememberUpdatedState(connected)
    val system = source == "system_carlife"
    val saved = remember(source, SettingsRevision.value) {
        if (system) SettingsStore.systemCarLifeInstrumentMap else SettingsStore.carWithInstrumentMap
    }
    val state = ShizukuSwitchState(saved, connected, shizukuReady, sourceReady)
    SwitchRow(
        title = stringResource(R.string.phone_instrument_map),
        subtitle = stringResource(instrumentMapHint(system, connected, shizukuState, sourceReady)),
        dimDisabledSubtitle = false,
        checked = state.checked,
        enabled = state.enabled,
        onCheckedChange = {
            scope.launch {
                if (!state.canChange(ShizukuTools.verifyReady(), connectedNow || CockpitRepo.hasCurrentSession,
                        source == SettingsStore.carSource)) return@launch
                if (system) SettingsStore.systemCarLifeInstrumentMap = it else SettingsStore.carWithInstrumentMap = it
                SettingsRevision.bump()
            }
        },
    )
}

@Composable
private fun CallAudioSwitch(source: String, connected: Boolean, shizukuReady: Boolean) {
    val scope = rememberCoroutineScope()
    val connectedNow by androidx.compose.runtime.rememberUpdatedState(connected)
    val self = source == "car_ui"
    var saved by remember(source) {
        mutableStateOf(if (self) SettingsStore.selfCallAudio else SettingsStore.systemCarLifeCallAudio)
    }
    val state = ShizukuSwitchState(saved, connected, shizukuReady)
    SwitchRow(
        title = stringResource(if (self) R.string.phone_cockpit_calls else R.string.phone_carlife_calls_experimental),
        subtitle = stringResource(when {
            !shizukuReady -> R.string.phone_calls_require_shizuku
            self -> R.string.phone_cockpit_calls_hint
            else -> R.string.phone_carlife_calls_hint
        }),
        checked = state.checked,
        onCheckedChange = {
            // The service may stop between the last readiness refresh and this tap.
            scope.launch {
                if (!state.canChange(ShizukuTools.verifyReady(), connectedNow || CockpitRepo.hasCurrentSession,
                        source == SettingsStore.carSource)) return@launch
                if (self) SettingsStore.selfCallAudio = it else SettingsStore.systemCarLifeCallAudio = it
                saved = it
            }
        },
        enabled = state.enabled,
    )
}

@Composable
internal fun SystemCarLifeSettingsShortcut(enabled: Boolean, showFallback: Boolean = false, filled: Boolean = true) {
    val context = LocalContext.current
    val host = CarLifeShortcutHost.detect(context)
    if (host == null && !showFallback && StartupRequirements.systemCarLifePackage(context) == null) return
    var manualHint by rememberSaveable { mutableStateOf<Int?>(null) }
    val label = when (host) {
        CarLifeShortcutHost.Jovi -> R.string.phone_open_jovi_wireless
        CarLifeShortcutHost.Honor -> R.string.phone_open_honor_wireless
        null -> R.string.phone_open_vehicle_connectivity
    }
    CapsuleButton(stringResource(label), onClick = {
        val hint = when (host) {
            CarLifeShortcutHost.Jovi -> when (JoviCarLifeShortcut.open(context)) {
                JoviCarLifeShortcut.Page.Wireless -> null
                JoviCarLifeShortcut.Page.Settings -> R.string.phone_jovi_wireless_instructions
                null -> {
                    manualHint = R.string.phone_jovi_wireless_manually
                    null
                }
            }
            CarLifeShortcutHost.Honor -> if (honorCarLifePage.open(context)) {
                R.string.phone_honor_wireless_instructions
            } else {
                manualHint = R.string.phone_honor_wireless_manually
                null
            }
            null -> if (StartupRequirements.openSystemCarLife(context)) null
                else R.string.phone_open_wireless_carlife_manually
        }
        if (hint != null) {
            android.widget.Toast.makeText(context, hint, android.widget.Toast.LENGTH_LONG).show()
        }
    }, enabled = enabled, modifier = Modifier.fillMaxWidth(), filled = filled)
    manualHint?.let { hint ->
        GlassDialog(
            onDismissRequest = { manualHint = null },
            title = { Text(stringResource(R.string.phone_wireless_carlife_manual_title)) },
            text = { Text(stringResource(hint)) },
            confirmButton = {
                TextButton(onClick = { manualHint = null }) { Text(stringResource(R.string.phone_done)) }
            },
        )
    }
}

@Composable
internal fun CarWithSettingsShortcut() {
    val ctx = LocalContext.current
    TextButton(onClick = {
        val intent = android.content.Intent().setClassName(
            io.github.cockpit.session.StartupRequirements.CARWITH_PACKAGE,
            "com.carwith.launcher.settings.phone.UCarScreenSettingsActivity",
        )
        try {
            ctx.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(ctx, ctx.getString(R.string.phone_carwith_shortcut_unavailable),
                android.widget.Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            android.widget.Toast.makeText(ctx, ctx.getString(R.string.phone_carwith_shortcut_blocked),
                android.widget.Toast.LENGTH_LONG).show()
        }
    }) {
        Text(stringResource(R.string.phone_open_carwith_settings), color = ElectricCyan)
    }
}

@Composable
internal fun CarPlusSettingsShortcut(enabled: Boolean) {
    val ctx = LocalContext.current
    TextButton(enabled = enabled, onClick = {
        val pkg = CarWithSourceProvider.Oppo.packageName
        val launchIntent = ctx.packageManager.getLaunchIntentForPackage(pkg)
            ?: android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = android.net.Uri.fromParts("package", pkg, null)
            }
        runCatching { ctx.startActivity(launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure {
                android.widget.Toast.makeText(
                    ctx,
                    ctx.getString(R.string.phone_carplus_shortcut_unavailable),
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
    }) {
        Text(stringResource(R.string.phone_open_carplus_settings), color = if (enabled) ElectricCyan else TextSecondary)
    }
}
