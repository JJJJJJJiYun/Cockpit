package io.github.hypercar.shizuku.adb

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.hypercar.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.Collections

/** 启动通知栏无线配对监听的结果。 */
enum class PairingServiceStartResult {
    Started,
    NotificationsUnavailable,
    ServiceStartFailed,
}

/**
 * 显式转发异步失败回调的本机 `_adb-tls-pairing._tcp` mDNS 监听器：
 * 保留本机网卡 IP + 端口占用校验，并在 `onStartDiscoveryFailed` 异步失败时立即向上报告，避免空等 3 分钟。
 */
internal class LocalPairingMdns(
    context: Context,
    private val onPortChanged: (host: InetAddress?, port: Int) -> Unit,
    private val onDiscoveryFailed: (reason: String) -> Unit,
) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    @Volatile private var running = false
    @Volatile private var registered = false
    @Volatile private var matchedServiceName: String? = null

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            running = false
            registered = false
            onDiscoveryFailed("mDNS 启动发现失败 (code=$errorCode)")
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            registered = false
        }

        override fun onDiscoveryStarted(serviceType: String?) {
            if (!running) {
                runCatching { nsd?.stopServiceDiscovery(this) }
                return
            }
            registered = true
        }

        override fun onDiscoveryStopped(serviceType: String?) {
            registered = false
        }

        @Suppress("DEPRECATION")
        override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
            if (!running || serviceInfo == null) return
            val mgr = nsd ?: return
            runCatching {
                mgr.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                        Log.w(TAG, "pairing mDNS resolve failed code=$errorCode")
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo?) {
                        if (!running || resolved == null) return
                        val host = resolved.host ?: return
                        val port = resolved.port
                        if (port !in 1..65535) return
                        if (isLocalAddress(host) && isPortBoundLocally(host, port)) {
                            matchedServiceName = resolved.serviceName
                            onPortChanged(host, port)
                        }
                    }
                })
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
            if (serviceInfo != null && matchedServiceName == serviceInfo.serviceName) {
                matchedServiceName = null
                onPortChanged(null, -1)
            }
        }
    }

    fun start() {
        if (running) return
        val mgr = nsd ?: run {
            onDiscoveryFailed("系统 NsdManager 不可用")
            return
        }
        running = true
        try {
            mgr.discoverServices(SERVICE_TYPE_PAIRING, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (t: Throwable) {
            running = false
            onDiscoveryFailed("mDNS 启动异常：${t.javaClass.simpleName}")
        }
    }

    fun stop() {
        if (!running && !registered) return
        running = false
        if (registered) {
            registered = false
            runCatching { nsd?.stopServiceDiscovery(discoveryListener) }
        }
    }

    private fun isLocalAddress(target: InetAddress): Boolean = runCatching {
        val targetHost = target.hostAddress ?: return false
        for (iface in Collections.list(NetworkInterface.getNetworkInterfaces())) {
            for (addr in Collections.list(iface.inetAddresses)) {
                if (addr.hostAddress == targetHost) return true
            }
        }
        false
    }.getOrDefault(false)

    private fun isPortBoundLocally(host: InetAddress, port: Int): Boolean = try {
        ServerSocket().use { s ->
            s.bind(InetSocketAddress(host, port), 1)
            false
        }
    } catch (_: IOException) {
        true
    }

    companion object {
        private const val TAG = "LocalPairingMdns"
        private const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp"
    }
}

/**
 * 无线调试配对前台服务：
 * - 启动前先检查系统通知开关与 `POST_NOTIFICATIONS` 权限，不可用时由调用方直接弹出手动输入框；
 * - 通过 [LocalPairingMdns] 监听本机 `_adb-tls-pairing._tcp`，支持同步和异步发现失败立即退出并反馈；
 * - 收到 6 位配对码后调用应用级复合操作 [LocalAdbManager.pairAndStart] 一气呵成完成配对与启动。
 */
class WirelessPairingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mdns: LocalPairingMdns? = null
    private var timeoutJob: Job? = null
    @Volatile private var discoveredHost: String? = null
    @Volatile private var discoveredPort: Int = -1
    @Volatile private var pairingBusy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        when (intent?.action) {
            ACTION_STOP -> {
                LocalAdbManager.resetProgressIfNoActiveOp()
                stopAndClean()
                return START_NOT_STICKY
            }

            ACTION_SUBMIT_CODE -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val code = results?.getCharSequence(KEY_PAIRING_CODE)?.toString().orEmpty()
                handleSubmittedCode(code)
                return START_NOT_STICKY
            }

            else -> {
                startListening()
                return START_NOT_STICKY
            }
        }
    }

    private fun startListening() {
        discoveredHost = null
        discoveredPort = -1
        pairingBusy = false

        val searching = buildNotification(
            title = "正在搜索无线调试配对服务…",
            text = "请在「无线调试」中点击「使用配对码配对设备」",
            withCodeInput = false,
        )
        startForegroundCompat(searching)

        runCatching { mdns?.stop() }
        mdns = LocalPairingMdns(
            context = this,
            onPortChanged = { hostAddress, port ->
                if (hostAddress != null && port in 1..65535) {
                    val host = hostAddress.hostAddress ?: "127.0.0.1"
                    discoveredHost = host
                    discoveredPort = port
                    Log.i(TAG, "发现无线调试配对服务 host=$host port=$port")
                    if (!pairingBusy) {
                        notify(
                            buildNotification(
                                title = "已找到配对服务（端口 $port）",
                                text = "点下方按钮直接输入 6 位配对码，无需切回应用",
                                withCodeInput = true,
                            ),
                        )
                    }
                } else if (port < 0 && !pairingBusy) {
                    discoveredPort = -1
                    notify(
                        buildNotification(
                            title = "正在搜索无线调试配对服务…",
                            text = "配对窗口已关闭，如需配对请重新点「使用配对码配对设备」",
                            withCodeInput = false,
                        ),
                    )
                }
            },
            onDiscoveryFailed = { reason ->
                Log.w(TAG, "pairing mDNS discovery failed: $reason")
                val msg = "本机 mDNS 配对监听失败（$reason），请改用设置页「手动输端口/配对码」"
                LocalAdbManager.resetProgressIfNoActiveOp(msg)
                postResultNotification("无法监听配对端口", msg)
                stopAndClean()
            },
        ).also { it.start() }

        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(PAIRING_TIMEOUT_MS)
            LocalAdbManager.resetProgressIfNoActiveOp("无线调试配对监听已超时，请重新发起或使用手动端口输入")
            postResultNotification("无线调试配对已超时", "已自动停止监听，如需配对请重新发起")
            stopAndClean()
        }
    }

    private fun handleSubmittedCode(code: String) {
        val host = discoveredHost
        val port = discoveredPort
        if (host == null || port !in 1..65535) {
            notify(
                buildNotification(
                    title = "未检测到配对端口",
                    text = "请重新打开「使用配对码配对设备」后再输入",
                    withCodeInput = false,
                ),
            )
            return
        }
        if (pairingBusy) return
        pairingBusy = true
        notify(
            buildNotification(
                title = "正在配对无线调试…",
                text = "目标 $host:$port",
                withCodeInput = false,
            ),
        )
        scope.launch {
            val (pairResult, startResult) = LocalAdbManager.pairAndStart(
                context = this@WirelessPairingService,
                host = host,
                port = port,
                pairingCode = code,
                postPairDelayMs = 500L,
                onPairedBeforeStart = {
                    runCatching { mdns?.stop() }
                    mdns = null
                    notify(
                        buildNotification(
                            title = "配对成功，正在启动内置 Shell…",
                            text = "保持「无线调试」开启数秒，启动后即可关闭",
                            withCodeInput = false,
                        ),
                    )
                },
            )
            if (!pairResult.ok) {
                pairingBusy = false
                notify(
                    buildNotification(
                        title = "配对失败，请重试",
                        text = pairResult.message,
                        withCodeInput = discoveredPort in 1..65535,
                    ),
                )
                return@launch
            }
            if (startResult?.ok == true) {
                postResultNotification("内置 Shell 已就绪", "现在可以安全关闭「无线调试」了")
            } else {
                postResultNotification(
                    "配对已完成，请返回应用点「启动内置 Shell」",
                    startResult?.message ?: "未能自动拉起内置 Shell",
                )
            }
            stopAndClean()
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(title: String, text: String, withCodeInput: Boolean): Notification {
        val stopIntent = Intent(this, WirelessPairingService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(!withCodeInput)

        if (withCodeInput) {
            val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
                .setLabel("输入 6 位配对码")
                .build()
            val replyIntent = Intent(this, WirelessPairingService::class.java).setAction(ACTION_SUBMIT_CODE)
            val replyPi = PendingIntent.getService(
                this, 2, replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val replyAction = Notification.Action.Builder(null, "输入配对码", replyPi)
                .addRemoteInput(remoteInput)
                .build()
            builder.addAction(replyAction)
        }
        builder.addAction(Notification.Action.Builder(null, "取消", stopPi).build())
        return builder.build()
    }

    private fun notify(notification: Notification) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notification)
    }

    private fun postResultNotification(title: String, text: String) {
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(RESULT_NOTIF_ID, n)
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "无线调试配对",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "用于接收本机无线调试 6 位配对码输入"
        }
        nm.createNotificationChannel(ch)
    }

    private fun stopAndClean() {
        timeoutJob?.cancel()
        runCatching { mdns?.stop() }
        mdns = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        timeoutJob?.cancel()
        runCatching { mdns?.stop() }
        mdns = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "WirelessPairingService"
        private const val CHANNEL_ID = "cockpit_wireless_adb_pairing"
        private const val NOTIF_ID = 4201
        private const val RESULT_NOTIF_ID = 4202
        private const val PAIRING_TIMEOUT_MS = 180_000L

        const val ACTION_START = "io.github.hypercar.action.START_WIRELESS_PAIRING"
        const val ACTION_STOP = "io.github.hypercar.action.STOP_WIRELESS_PAIRING"
        const val ACTION_SUBMIT_CODE = "io.github.hypercar.action.SUBMIT_WIRELESS_PAIRING_CODE"
        const val KEY_PAIRING_CODE = "pairing_code"

        fun canShowPairingNotification(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 33) {
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
                if (!granted) return false
            }
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            if (!nm.areNotificationsEnabled()) return false
            val channel = nm.getNotificationChannel(CHANNEL_ID)
            return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
        }

        fun start(context: Context): PairingServiceStartResult {
            if (!canShowPairingNotification(context)) {
                return PairingServiceStartResult.NotificationsUnavailable
            }
            return runCatching {
                val intent = Intent(context, WirelessPairingService::class.java).setAction(ACTION_START)
                context.startForegroundService(intent)
                PairingServiceStartResult.Started
            }.onFailure {
                Log.w(TAG, "启动无线调试配对前台服务失败: ${it.javaClass.simpleName}: ${it.message}")
            }.getOrDefault(PairingServiceStartResult.ServiceStartFailed)
        }

        fun stop(context: Context) {
            runCatching {
                val intent = Intent(context, WirelessPairingService::class.java).setAction(ACTION_STOP)
                context.startService(intent)
            }
        }
    }
}
