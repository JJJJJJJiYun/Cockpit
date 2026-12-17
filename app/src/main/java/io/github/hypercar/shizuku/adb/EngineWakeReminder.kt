package io.github.hypercar.shizuku.adb

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.hypercar.R
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.shizuku.ShellBrokerHub
import io.github.hypercar.shizuku.ShellBrokerKind
import io.github.hypercar.shizuku.ShizukuState
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.ui.MainActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 控制中心快捷磁贴的三态枚举（纯逻辑，支持 JVM 单元测试）。 */
internal enum class EngineTileKind {
    ACTIVE,
    BUSY,
    INACTIVE,
}

/** 控制中心快捷磁贴 UI 模型（纯逻辑，支持 JVM 单元测试）。 */
internal data class EngineTileState(
    val kind: EngineTileKind,
    val label: String,
    val subtitle: String,
)

/**
 * 「重启后零忘开」纯逻辑决策与冷却防抖策略（支持 JVM 单元测试）：
 * - 以经过授权验证的就绪态 `isAuthorizedReady` 为准（避免外部 Shizuku 未授权时误判就绪）；
 * - 车机蓝牙 ACL 抖动施加冷却窗口（默认 120s），避免连续重连刷屏；
 * - 磁贴展示状态与授权就绪态、代理来源、配对状态、唤醒忙碌态严格对应。
 */
internal object EngineWakeReminderPolicy {
    const val DEFAULT_CAR_ACL_COOLDOWN_MS = 120_000L

    fun shouldNotifyOnBoot(
        internalAdbPaired: Boolean,
        isAuthorizedReady: Boolean,
    ): Boolean = internalAdbPaired && !isAuthorizedReady

    fun shouldNotifyOnCarAcl(
        internalAdbPaired: Boolean,
        isAuthorizedReady: Boolean,
        nowMs: Long,
        lastNotifiedMs: Long,
        cooldownMs: Long = DEFAULT_CAR_ACL_COOLDOWN_MS,
    ): Boolean {
        if (!internalAdbPaired || isAuthorizedReady) return false
        if (lastNotifiedMs > 0L && nowMs >= lastNotifiedMs && (nowMs - lastNotifiedMs) < cooldownMs) {
            return false
        }
        return true
    }

    /** 失败回执发布前复核：若当前已由其他入口恢复就绪或已被新唤醒任务取代，则不再发送过期失败提醒。 */
    fun shouldPostWakeFailure(
        isAuthorizedReady: Boolean,
        currentWakeSeq: Long,
        requestWakeSeq: Long,
    ): Boolean = !isAuthorizedReady && currentWakeSeq == requestWakeSeq

    fun resolveTileState(
        brokerKind: ShellBrokerKind,
        isAuthorizedReady: Boolean,
        internalAdbPaired: Boolean,
        isBusy: Boolean,
    ): EngineTileState = when {
        isAuthorizedReady && brokerKind == ShellBrokerKind.BuiltIn -> EngineTileState(
            kind = EngineTileKind.ACTIVE,
            label = "Cockpit 引擎",
            subtitle = "内置已就绪",
        )
        isAuthorizedReady && brokerKind == ShellBrokerKind.ExternalShizuku -> EngineTileState(
            kind = EngineTileKind.ACTIVE,
            label = "Cockpit 引擎",
            subtitle = "Shizuku 已就绪",
        )
        isBusy -> EngineTileState(
            kind = EngineTileKind.BUSY,
            label = "Cockpit 引擎",
            subtitle = "正在唤醒…",
        )
        internalAdbPaired -> EngineTileState(
            kind = EngineTileKind.INACTIVE,
            label = "Cockpit 引擎",
            subtitle = "需唤醒",
        )
        brokerKind == ShellBrokerKind.ExternalShizuku -> EngineTileState(
            kind = EngineTileKind.INACTIVE,
            label = "Cockpit 引擎",
            subtitle = "Shizuku 待授权",
        )
        else -> EngineTileState(
            kind = EngineTileKind.INACTIVE,
            label = "Cockpit 引擎",
            subtitle = "需先配对",
        )
    }
}

/**
 * 「重启后零忘开」通知与控制中心磁贴协同控制器：
 * 1. 开机完成发低打扰常驻提醒（静默），连车蓝牙 ACL 到达发高优先级即时补提醒；
 * 2. 通知内「一键唤醒」要求设备已解锁鉴权（`setAuthenticationRequired(true)`），防止锁屏误触发；
 * 3. 监听经过授权校验的 [ShizukuTools.status] 与 [ShellBrokerHub]，就绪即撤销提醒并主动刷新快捷磁贴。
 */
object EngineWakeReminder {
    private const val TAG = "EngineWakeReminder"
    internal const val CHANNEL_BOOT = "hypercar_engine_wake_boot"
    internal const val CHANNEL_CAR = "hypercar_engine_wake_car"
    internal const val NOTIFICATION_ID = 20705
    internal const val ACTION_QUICK_WAKE = "io.github.hypercar.action.ENGINE_QUICK_WAKE"

    private const val QUICK_WAKE_DISCOVERY_MS = 8_000L

    private val initialized = AtomicBoolean(false)
    private val lastCarNotifyMonoMs = AtomicLong(0L)
    private val wakeSequence = AtomicLong(0L)
    private val notificationLock = Any()
    private val wakeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _quickWakeBusy = MutableStateFlow(false)
    val quickWakeBusy: StateFlow<Boolean> = _quickWakeBusy.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    private fun isAuthorizedReady(): Boolean = ShizukuTools.status.value == ShizukuState.Ready

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (!initialized.compareAndSet(false, true)) return
        runCatching { ensureChannels(app) }
        ShellBrokerHub.addChangeListener {
            val ctx = appContext ?: return@addChangeListener
            if (isAuthorizedReady()) {
                cancelReminder(ctx)
            }
            requestTileRefresh(ctx)
        }
        wakeScope.launch {
            ShizukuTools.status.collect { state ->
                val ctx = appContext ?: return@collect
                if (state == ShizukuState.Ready) {
                    cancelReminder(ctx)
                }
                requestTileRefresh(ctx)
            }
        }
        requestTileRefresh(app)
    }

    /** 开机完成广播入口：已配对内置引擎且未授权就绪时发低打扰提醒，并同步磁贴。 */
    internal fun onBootCompleted(context: Context) {
        runCatching {
            val app = context.applicationContext
            init(app)
            ShizukuTools.refresh(app)
            requestTileRefresh(app)
            if (!EngineWakeReminderPolicy.shouldNotifyOnBoot(SettingsStore.internalAdbPaired, isAuthorizedReady())) {
                return
            }
            Log.i(TAG, "boot completed with built-in engine dormant; posting low-noise wake reminder")
            postReminder(
                context = app,
                urgent = false,
                title = "重启后内置引擎待唤醒",
                body = "开启「无线调试」后点一键唤醒即可恢复仪表投屏与快连守卫。",
            )
        }.onFailure { err ->
            Log.w(TAG, "onBootCompleted failed: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    /** 车机蓝牙 ACL 连入入口：全程异常隔离，绝不中断上车自动连接流程。 */
    internal fun onCarBluetoothConnected(context: Context, carName: String?) {
        runCatching {
            val app = context.applicationContext
            init(app)
            ShizukuTools.refresh(app)
            val now = SystemClock.elapsedRealtime()
            val prev = lastCarNotifyMonoMs.get()
            if (!EngineWakeReminderPolicy.shouldNotifyOnCarAcl(
                    internalAdbPaired = SettingsStore.internalAdbPaired,
                    isAuthorizedReady = isAuthorizedReady(),
                    nowMs = now,
                    lastNotifiedMs = prev,
                )
            ) {
                return
            }
            if (!lastCarNotifyMonoMs.compareAndSet(prev, now)) return
            val label = carName?.takeIf { it.isNotBlank() } ?: "车机"
            Log.i(TAG, "car ACL connected ($label) while built-in engine dormant; posting urgent wake reminder")
            postReminder(
                context = app,
                urgent = true,
                title = "已连上 $label，内置引擎尚未启动",
                body = "解锁后点「一键唤醒」恢复仪表地图与快连避让；若未开无线调试请先前往开启。",
            )
        }.onFailure { err ->
            Log.w(TAG, "onCarBluetoothConnected failed: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    /** 一键唤醒内置引擎（供通知按钮、快捷磁贴与首页待唤醒条共用）。 */
    fun triggerQuickWake(
        context: Context,
        onFinished: ((AdbActionResult) -> Unit)? = null,
    ) {
        val app = context.applicationContext
        init(app)
        if (!_quickWakeBusy.compareAndSet(false, true)) {
            onFinished?.invoke(AdbActionResult(false, "内置引擎正在唤醒中，请稍候…"))
            return
        }
        val reqSeq = wakeSequence.incrementAndGet()
        requestTileRefresh(app)
        wakeScope.launch {
            val result = try {
                LocalAdbManager.startInternalShellServer(
                    context = app,
                    manualPort = null,
                    discoveryTimeoutMs = QUICK_WAKE_DISCOVERY_MS,
                )
            } catch (t: Throwable) {
                Log.w(TAG, "quick wake failed: ${t.javaClass.simpleName}: ${t.message}")
                AdbActionResult(false, t.message ?: "唤醒失败，请打开设置页手动启动")
            } finally {
                _quickWakeBusy.value = false
                requestTileRefresh(app)
            }
            ShizukuTools.refresh(app)
            if (result.ok || isAuthorizedReady()) {
                cancelReminder(app)
            } else if (EngineWakeReminderPolicy.shouldPostWakeFailure(
                    isAuthorizedReady = isAuthorizedReady(),
                    currentWakeSeq = wakeSequence.get(),
                    requestWakeSeq = reqSeq,
                )
            ) {
                val hint = if (result.pairingRequired) {
                    "本机密钥已重置，请点此打开设置页重新配对。"
                } else {
                    "${result.message}（请确认已开启「无线调试」后重试）"
                }
                postReminder(
                    context = app,
                    urgent = true,
                    title = "内置引擎唤醒未完成",
                    body = hint,
                )
            }
            runCatching { onFinished?.invoke(result) }
        }
    }

    internal fun cancelReminder(context: Context) {
        synchronized(notificationLock) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            }
        }
    }

    internal fun requestTileRefresh(context: Context) {
        runCatching {
            TileService.requestListeningState(
                context.applicationContext,
                ComponentName(context.applicationContext, EngineQuickTileService::class.java),
            )
        }
    }

    internal fun openEngineSettingsIntent(context: Context): Intent =
        Intent(context.applicationContext, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_ENGINE_SETTINGS
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

    internal fun openWirelessDebugSettingsIntent(context: Context): Intent {
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return if (devIntent.resolveActivity(context.packageManager) != null) {
            devIntent
        } else {
            openEngineSettingsIntent(context)
        }
    }

    private fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val bootChannel = NotificationChannel(
            CHANNEL_BOOT,
            "开机引擎待唤醒提醒",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "手机重启后提示重新唤醒 Cockpit 内置增强引擎（静音低打扰）"
            setShowBadge(false)
        }
        val carChannel = NotificationChannel(
            CHANNEL_CAR,
            "上车引擎即时提醒",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "连上车机蓝牙但内置引擎未启动时弹出即时唤醒入口"
            setShowBadge(true)
        }
        manager.createNotificationChannel(bootChannel)
        manager.createNotificationChannel(carChannel)
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return manager.areNotificationsEnabled()
    }

    private fun postReminder(
        context: Context,
        urgent: Boolean,
        title: String,
        body: String,
    ) {
        runCatching {
            if (!canPostNotifications(context)) {
                Log.i(TAG, "skip reminder notification: POST_NOTIFICATIONS disabled")
                return
            }
            ensureChannels(context)
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channelId = if (urgent) CHANNEL_CAR else CHANNEL_BOOT

            val openSettingsPi = PendingIntent.getActivity(
                context,
                207051,
                openEngineSettingsIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val quickWakeIntent = Intent(context, EngineWakeActionReceiver::class.java).apply {
                action = ACTION_QUICK_WAKE
            }
            val quickWakePi = PendingIntent.getBroadcast(
                context,
                207052,
                quickWakeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val devSettingsPi = PendingIntent.getActivity(
                context,
                207053,
                openWirelessDebugSettingsIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            // 要求设备先解锁鉴权后再触发特权引擎启动，避免锁屏状态下误触发
            val quickWakeAction = NotificationCompat.Action.Builder(0, "一键唤醒", quickWakePi)
                .setAuthenticationRequired(true)
                .build()

            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(openSettingsPi)
                .setOnlyAlertOnce(!urgent)
                .setAutoCancel(false)
                .setPriority(if (urgent) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
                .addAction(quickWakeAction)
                .addAction(0, "开无线调试", devSettingsPi)
                .build()

            synchronized(notificationLock) {
                // 在同一锁内二次复核授权态，彻底关闭「先撤销、后发布」并发窗口
                if (isAuthorizedReady()) {
                    manager.cancel(NOTIFICATION_ID)
                    return
                }
                manager.notify(NOTIFICATION_ID, notification)
            }
        }.onFailure { err ->
            Log.w(TAG, "postReminder failed: ${err.javaClass.simpleName}: ${err.message}")
        }
    }
}

/** 非导出通知动作接收器：点击通知「一键唤醒」时有界等待触发 [EngineWakeReminder.triggerQuickWake]。 */
class EngineWakeActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != EngineWakeReminder.ACTION_QUICK_WAKE) return
        val app = context.applicationContext
        val pending = goAsync()
        val done = CompletableDeferred<Unit>()
        EngineWakeReminder.triggerQuickWake(app) {
            done.complete(Unit)
        }
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                // 在 7s 内结束广播接收窗口以尽量远离 10s 广播超时；
                // 若底层无线调试发现仍在收尾，triggerQuickWake 会在应用协程继续完成并更新通知/磁贴。
                withTimeoutOrNull(7_000L) { done.await() }
            } finally {
                runCatching { pending.finish() }
            }
        }
    }
}
