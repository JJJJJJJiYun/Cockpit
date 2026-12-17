package io.github.hypercar.shizuku.adb

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.hypercar.BuildConfig
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.shizuku.ShellBrokerHub
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.shizuku.server.CockpitShellServer
import io.github.hypercar.shizuku.shellQuote
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

data class AdbActionResult(
    val ok: Boolean,
    val message: String,
    val pairingRequired: Boolean = false,
)

enum class InternalShellPhase {
    Idle,
    Pairing,
    Starting,
    Ready,
    Error,
}

data class InternalShellProgress(
    val phase: InternalShellPhase = InternalShellPhase.Idle,
    val message: String? = null,
)

/**
 * 纯逻辑单所有者串行与进度复位守卫（支持 JVM 单元测试）：
 * 为每轮操作分配唯一 `opId`，确保并发请求严格串行、且任意取消/异常都立即退出忙碌态。
 */
internal class SerialOperationGuard {
    private val mutex = Mutex()
    private val nextOpId = AtomicLong(0L)
    private val currentOpId = AtomicLong(0L)

    fun activeOpId(): Long = currentOpId.get()

    suspend fun <T> runSerialized(
        onStart: (opId: Long) -> Unit,
        onFinallyBusyReset: (opId: Long) -> Unit,
        block: suspend (opId: Long) -> T,
    ): T = mutex.withLock {
        val opId = nextOpId.incrementAndGet()
        currentOpId.set(opId)
        onStart(opId)
        try {
            block(opId)
        } finally {
            onFinallyBusyReset(opId)
            currentOpId.compareAndSet(opId, 0L)
        }
    }
}

/**
 * 纯逻辑无锁超时执行器（支持 JVM 单元测试）：
 * - 超时时立即 `future.cancel(true)` 中断阻塞线程；
 * - 清理回调 `onTimeoutAsync` 投递到独立守护线程执行，绝不在超时路径同步等待被卡住线程持有的锁（避免与 `AbsAdbConnectionManager.mLock` 死锁）；
 * - 超时后的连接实例直接废弃，绝不复用到下一轮操作。
 */
internal object LockFreeDeadlineRunner {
    fun <T> run(
        executor: ExecutorService,
        timeoutMs: Long,
        onTimeoutAsync: () -> Unit,
        block: () -> T,
    ): T {
        val future = executor.submit(Callable { block() })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            Thread({
                runCatching(onTimeoutAsync)
            }, "cockpit-adb-timeout-cleanup").apply {
                isDaemon = true
                start()
            }
            throw InterruptedException("Timed out after ${timeoutMs}ms")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }
}

/**
 * Cockpit 内置无线调试（Android 11+ 协议，本应用 Android 12+ / minSdk 31）管理器：
 * 1. 每次配对/启动均创建独立隔离的 `CockpitAdbConnectionManager` 实例（超时即废弃，绝不锁死后续操作）；
 * 2. 超时路径先取消 Future、异步回收旧实例，绝不与 `AbsAdbConnectionManager.mLock` 死锁；
 * 3. 提供应用级原子复合操作 [pairAndStart]，覆盖「配对 → 等待密钥落盘 → 启动」全链路不因页面离开中断；
 * 4. 启动命令显式携带完整 `--uid` 与 `--apk`，并回传启动分支及后台进程存活诊断。
 */
object LocalAdbManager {
    private const val TAG = "LocalAdbManager"
    internal const val LAUNCH_MARKER = "__COCKPIT_SHELL_LAUNCHED__"

    private const val TCP_PROBE_TIMEOUT_MS = 4_000
    private const val PAIR_TIMEOUT_MS = 15_000L
    private const val CONNECT_TIMEOUT_MS = 12_000L
    private const val STREAM_TIMEOUT_MS = 8_000L

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opGuard = SerialOperationGuard()
    private val blockingExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "cockpit-adb-io").apply { isDaemon = true }
    }

    private val keyStoreLock = Any()
    @Volatile
    private var keyStore: LocalAdbKeyStore? = null

    private val _progress = MutableStateFlow(InternalShellProgress())
    val progress: StateFlow<InternalShellProgress> = _progress.asStateFlow()

    private class CockpitAdbConnectionManager(
        private val privateKey: PrivateKey,
        private val certificate: Certificate,
    ) : AbsAdbConnectionManager() {
        init {
            setApi(Build.VERSION.SDK_INT)
            setTimeout(10, TimeUnit.SECONDS)
            setThrowOnUnauthorised(true)
        }

        override fun getPrivateKey(): PrivateKey = privateKey
        override fun getCertificate(): Certificate = certificate
        override fun getDeviceName(): String = "Cockpit"
    }

    private fun getKeyStore(context: Context): LocalAdbKeyStore = synchronized(keyStoreLock) {
        keyStore ?: LocalAdbKeyStore(context.applicationContext) {
            SettingsStore.internalAdbPaired = false
        }.also { keyStore = it }
    }

    private fun newIsolatedManager(context: Context): CockpitAdbConnectionManager {
        val (key, cert) = getKeyStore(context).loadOrCreate()
        return CockpitAdbConnectionManager(key, cert)
    }

    /** 仅当当前无在途的配对/启动操作时，才允许配对服务超时或取消更新全局提示，防止覆盖另一个活跃操作。 */
    internal fun resetProgressIfNoActiveOp(errorMessage: String? = null) {
        if (opGuard.activeOpId() != 0L) return
        val current = _progress.value.phase
        if (errorMessage != null) {
            _progress.value = InternalShellProgress(InternalShellPhase.Error, errorMessage)
        } else if (current == InternalShellPhase.Pairing || current == InternalShellPhase.Starting) {
            _progress.value = InternalShellProgress(InternalShellPhase.Idle, null)
        }
    }

    /** 独立配对操作（应用级串行）。 */
    suspend fun pair(
        context: Context,
        host: String,
        port: Int,
        pairingCode: String,
    ): AdbActionResult {
        val app = context.applicationContext
        return appScope.async {
            opGuard.runSerialized(
                onStart = {
                    _progress.value = InternalShellProgress(InternalShellPhase.Pairing, "正在与本机无线调试配对…")
                },
                onFinallyBusyReset = {
                    val phase = _progress.value.phase
                    if (phase == InternalShellPhase.Pairing || phase == InternalShellPhase.Starting) {
                        _progress.value = InternalShellProgress(InternalShellPhase.Idle, null)
                    }
                },
            ) {
                executePairLocked(app, host, port, pairingCode)
            }
        }.await()
    }

    /**
     * 完整应用级串行操作：「配对 → 短暂等待 adbd 落盘密钥 → 自动拉起内置 Shell」。
     * 页面切换或离开设置页不会取消配对后的启动阶段。
     */
    suspend fun pairAndStart(
        context: Context,
        host: String,
        port: Int,
        pairingCode: String,
        postPairDelayMs: Long = 500L,
        onPairedBeforeStart: (() -> Unit)? = null,
    ): Pair<AdbActionResult, AdbActionResult?> {
        val app = context.applicationContext
        return appScope.async {
            opGuard.runSerialized(
                onStart = {
                    _progress.value = InternalShellProgress(InternalShellPhase.Pairing, "正在与本机无线调试配对…")
                },
                onFinallyBusyReset = {
                    val phase = _progress.value.phase
                    if (phase == InternalShellPhase.Pairing || phase == InternalShellPhase.Starting) {
                        _progress.value = InternalShellProgress(InternalShellPhase.Idle, null)
                    }
                },
            ) {
                val pairRes = executePairLocked(app, host, port, pairingCode)
                if (!pairRes.ok) return@runSerialized pairRes to null
                runCatching { onPairedBeforeStart?.invoke() }
                if (postPairDelayMs > 0L) delay(postPairDelayMs)
                val startRes = executeStartLocked(app, manualPort = null, discoveryTimeoutMs = 10_000L)
                pairRes to startRes
            }
        }.await()
    }

    /** 启动内置 UID 2000 守护（存活复查位于互斥锁内部，防止并发双起）。 */
    suspend fun startInternalShellServer(
        context: Context,
        manualPort: Int? = null,
        discoveryTimeoutMs: Long = 10_000L,
    ): AdbActionResult {
        val app = context.applicationContext
        return appScope.async {
            opGuard.runSerialized(
                onStart = {
                    _progress.value = InternalShellProgress(
                        InternalShellPhase.Starting,
                        if (manualPort != null) "正在连接本机端口 $manualPort…" else "正在自动搜索无线调试端口…",
                    )
                },
                onFinallyBusyReset = {
                    if (_progress.value.phase == InternalShellPhase.Starting) {
                        _progress.value = InternalShellProgress(InternalShellPhase.Idle, null)
                    }
                },
            ) {
                executeStartLocked(app, manualPort, discoveryTimeoutMs)
            }
        }.await()
    }

    private fun executePairLocked(
        app: Context,
        host: String,
        port: Int,
        pairingCode: String,
    ): AdbActionResult {
        val trimmedCode = pairingCode.filter { it.isDigit() }
        if (trimmedCode.length != 6) {
            val err = "请输入 6 位数字配对码"
            _progress.value = InternalShellProgress(InternalShellPhase.Error, err)
            return AdbActionResult(false, err)
        }
        if (port !in 1..65535) {
            val err = "配对端口无效：$port"
            _progress.value = InternalShellProgress(InternalShellPhase.Error, err)
            return AdbActionResult(false, err)
        }
        var mgr: CockpitAdbConnectionManager? = null
        return try {
            mgr = newIsolatedManager(app)
            probeTcpPortReachable(host, port)
            val currentMgr = mgr
            val ok = LockFreeDeadlineRunner.run(
                executor = blockingExecutor,
                timeoutMs = PAIR_TIMEOUT_MS,
                onTimeoutAsync = { runCatching { currentMgr.close() } },
            ) {
                currentMgr.pair(host, port, trimmedCode)
            }
            if (ok) {
                SettingsStore.internalAdbPaired = true
                Log.i(TAG, "wireless ADB pair ok host=$host port=$port")
                _progress.value = InternalShellProgress(InternalShellPhase.Starting, "配对成功，正在准备启动内置 Shell…")
                AdbActionResult(true, "无线调试配对成功")
            } else {
                val err = "配对失败，请核对 6 位配对码与端口"
                _progress.value = InternalShellProgress(InternalShellPhase.Error, err)
                AdbActionResult(false, err)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "wireless ADB pair failed host=$host port=$port err=${t.javaClass.simpleName}: ${t.message}")
            val reason = friendlyAdbError(t)
            _progress.value = InternalShellProgress(InternalShellPhase.Error, reason)
            AdbActionResult(false, reason)
        } finally {
            val toClose = mgr
            if (toClose != null) {
                Thread({ runCatching { toClose.close() } }, "cockpit-adb-pair-close").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    private suspend fun executeStartLocked(
        app: Context,
        manualPort: Int?,
        discoveryTimeoutMs: Long,
    ): AdbActionResult {
        if (ShellBrokerHub.isBuiltInActive()) {
            _progress.value = InternalShellProgress(InternalShellPhase.Ready, "内置 Shell 已在运行中")
            return AdbActionResult(true, "内置 Shell 已在运行中")
        }
        _progress.value = InternalShellProgress(
            InternalShellPhase.Starting,
            if (manualPort != null) "正在连接本机端口 $manualPort…" else "正在自动搜索无线调试端口…",
        )

        var mgr: CockpitAdbConnectionManager? = null
        var launchDiag = ""
        try {
            if (manualPort != null && manualPort !in 1..65535) {
                val err = "连接端口无效：$manualPort"
                _progress.value = InternalShellProgress(InternalShellPhase.Error, err)
                return AdbActionResult(false, err)
            }
            mgr = newIsolatedManager(app)
            val currentMgr = mgr
            val connectDeadline = (discoveryTimeoutMs + 2_000L).coerceAtLeast(CONNECT_TIMEOUT_MS)
            val connected = if (manualPort != null) {
                probeTcpPortReachable("127.0.0.1", manualPort)
                LockFreeDeadlineRunner.run(
                    executor = blockingExecutor,
                    timeoutMs = CONNECT_TIMEOUT_MS,
                    onTimeoutAsync = { runCatching { currentMgr.close() } },
                ) {
                    currentMgr.connect("127.0.0.1", manualPort)
                }
            } else {
                LockFreeDeadlineRunner.run(
                    executor = blockingExecutor,
                    timeoutMs = connectDeadline,
                    onTimeoutAsync = { runCatching { currentMgr.close() } },
                ) {
                    currentMgr.connectTls(app, discoveryTimeoutMs)
                }
            }
            if (!connected) {
                val err = "无线调试连接未通过授权，请先重新配对"
                _progress.value = InternalShellProgress(InternalShellPhase.Error, err)
                return AdbActionResult(false, err, pairingRequired = true)
            }

            SettingsStore.internalAdbPaired = true
            _progress.value = InternalShellProgress(InternalShellPhase.Starting, "正在拉起 UID 2000 内置守护进程…")

            val apkPath = app.applicationInfo.sourceDir
            val myUid = Process.myUid()
            val launchCmd = buildLaunchCommand(
                appUid = myUid,
                apkPath = apkPath,
                versionCode = BuildConfig.VERSION_CODE,
            )

            launchDiag = LockFreeDeadlineRunner.run(
                executor = blockingExecutor,
                timeoutMs = STREAM_TIMEOUT_MS,
                onTimeoutAsync = { runCatching { currentMgr.close() } },
            ) {
                currentMgr.openStream("shell:$launchCmd").use { stream ->
                    val reader = BufferedReader(InputStreamReader(stream.openInputStream()))
                    val out = StringBuilder()
                    while (true) {
                        val line = reader.readLine() ?: break
                        out.append(line).append('\n')
                        if (LAUNCH_MARKER in line) break
                    }
                    out.toString().trim().take(240)
                }
            }
            Log.i(TAG, "built-in shell launch diag: $launchDiag")
        } catch (c: CancellationException) {
            throw c
        } catch (e: AdbPairingRequiredException) {
            Log.w(TAG, "wireless ADB pairing required err=${e.message}")
            SettingsStore.internalAdbPaired = false
            val err = "尚未完成无线调试配对（或系统已清空授权），请先点「无线调试配对」"
            _progress.value = InternalShellProgress(InternalShellPhase.Error, err)
            return AdbActionResult(false, err, pairingRequired = true)
        } catch (t: Throwable) {
            Log.w(TAG, "startInternalShellServer failed err=${t.javaClass.simpleName}: ${t.message}")
            val err = friendlyAdbError(t)
            _progress.value = InternalShellProgress(InternalShellPhase.Error, err)
            return AdbActionResult(false, err)
        } finally {
            // 异步释放本次隔离连接，绝不阻塞在可能仍被持有的 mLock 上。
            val toClose = mgr
            if (toClose != null) {
                Thread({ runCatching { toClose.close() } }, "cockpit-adb-start-close").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        _progress.value = InternalShellProgress(InternalShellPhase.Starting, "等待内置 Shell 回传特权通道…")
        val binder = ShellBrokerHub.awaitBuiltInBinder(timeoutMs = 8_000L)
        return if (binder != null && binder.isBinderAlive) {
            ShizukuTools.refresh(app)
            val pid = ShellBrokerHub.builtInPid.value
            val okMsg = if (pid != null) {
                "内置 Shell 已就绪 (PID $pid)，现在可关闭无线调试"
            } else {
                "内置 Shell 已就绪，现在可关闭无线调试"
            }
            _progress.value = InternalShellProgress(InternalShellPhase.Ready, okMsg)
            AdbActionResult(true, okMsg)
        } else {
            val suffix = if (launchDiag.isNotBlank()) "（启动回执：$launchDiag）" else ""
            val err = "已发送启动命令但未收到回传通道，请检查 ColorOS「禁止权限监控」开关$suffix"
            _progress.value = InternalShellProgress(InternalShellPhase.Error, err)
            AdbActionResult(false, err)
        }
    }

    private fun probeTcpPortReachable(host: String, port: Int) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), TCP_PROBE_TIMEOUT_MS)
        }
    }

    internal fun buildLaunchCommand(
        appUid: Int,
        apkPath: String,
        versionCode: Int,
    ): String {
        val userId = appUid / 100_000
        val logFile = "/data/local/tmp/cockpit_shell_u$userId.log"
        val appProc = "CLASSPATH=${shellQuote(apkPath)} /system/bin/app_process /system/bin " +
            "--nice-name=cockpit_shell ${CockpitShellServer::class.java.name} " +
            "--uid=$appUid --apk=${shellQuote(apkPath)} --ver=$versionCode " +
            ">${shellQuote(logFile)} 2>&1 </dev/null"
        return "if command -v setsid >/dev/null 2>&1; then " +
            "branch=setsid; setsid sh -c ${shellQuote(appProc)} </dev/null >/dev/null 2>&1 & pid=\$!; " +
            "else branch=nohup; nohup sh -c ${shellQuote(appProc)} </dev/null >/dev/null 2>&1 & pid=\$!; fi; " +
            "sleep 0.15; if kill -0 \$pid 2>/dev/null; then alive=1; else alive=0; fi; " +
            "echo \"$LAUNCH_MARKER branch=\$branch pid=\$pid alive=\$alive\""
    }

    private fun friendlyAdbError(t: Throwable): String {
        val msg = t.message.orEmpty()
        return when {
            t is java.io.IOException && ("persist ADB keypair" in msg || "keystore" in msg) ->
                "本机密钥落盘失败，请检查应用存储空间与权限后重试"
            t is InterruptedException || t is TimeoutException || "Timed out" in msg || "Could not find" in msg ->
                "未发现无线调试端口或连接超时：请确认已连 Wi-Fi 且开启「无线调试」"
            "Connection refused" in msg || "ECONNREFUSED" in msg ->
                "本机端口拒绝连接：请核对「无线调试」界面显示的最新端口号"
            "unauthorized" in msg.lowercase() || "authentication" in msg.lowercase() ->
                "无线调试未授权或配对已失效，请重新输入 6 位配对码配对"
            else -> "无线调试操作失败：${msg.ifBlank { t.javaClass.simpleName }}"
        }
    }
}
