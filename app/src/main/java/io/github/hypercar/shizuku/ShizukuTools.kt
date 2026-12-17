package io.github.hypercar.shizuku

import android.content.Context
import android.content.Intent
import android.os.IBinder
import rikka.shizuku.Shizuku
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.server.IShizukuService
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Shizuku 在本机的四种状态（UI 据此给不同的下一步动作）。 */
enum class ShizukuState {
    /** 没装 Shizuku app。 */
    NotInstalled,

    /** 装了但服务没跑（需要在 Shizuku 里启动：无线调试配对 / root）。 */
    NotRunning,

    /** 服务在跑，但本应用还没被授权（可以弹授权框）。 */
    NotGranted,

    /** 已授权，`cmd wifi` 等 shell 能力可用。 */
    Ready,
}

/** 一次 shell 命令的执行结果。 */
data class ExecResult(
    val code: Int,
    val out: String,
    val err: String,
) {
    /** exit=0。注意：对 `cmd wifi connect-network` 而言 exit=0 **不代表已连上**（见 WifiJoiner）。 */
    val ok: Boolean get() = code == 0
}

/**
 * 把任意字符串安全地嵌进 shell 单行命令：整体用单引号包裹，内部单引号转义为 `'\''`。
 * SSID/PSK 可能含空格、`$`、`"`、中文——不转义会被 sh 拆词或做变量展开。
 */
fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/**
 * Shizuku shell 网关：以 shell（uid 2000）身份执行命令，等同 `adb shell`。
 *
 * 激活：开发者选项 → 无线调试 → 配对 → Shizuku App 启动（免 root）。
 * 依赖 `dev.rikka.shizuku:api:13.1.5`；`newProcess` 走 `IShizukuService` binder
 * （与 cardeck `shizuku/Shizuku.kt` 同款做法）。
 *
 * **主线程守卫**：每条 exec 都是 `newProcess` + 进程等待，正常 ~100ms、超时上限可达数秒；
 * cardeck 两次真机 ANR 的共同根因就是主线程 Shell.exec。这里检测到主线程调用时先记日志、
 * 再断言抛 [IllegalStateException]——调用方必须切到后台（如 Dispatchers.IO / Bg.run）。
 *
 * 全局授权由服务生命周期、前台刷新和敏感操作前的实时校验共同维护。
 */
object ShizukuTools {
    private const val TAG = "ShizukuTools"

    /** 主线程调用 exec 的累计次数（诊断用；出现即说明有新代码走了 UI 线程）。 */
    @Volatile
    var mainThreadViolations: Int = 0
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val authorization = ShizukuAuthorization(
        // A replaced broker can recover even if the previous process is stuck in IPC.
        java.util.concurrent.ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue(1), java.util.concurrent.ThreadFactory { Thread(it, "Shizuku-grant") }
        ).apply { allowCoreThreadTimeOut(true) },
        { ShellBrokerHub.activeBinder()?.takeIf { it.isBinderAlive } },
        { IShizukuService.Stub.asInterface(it as IBinder).checkSelfPermission() },
    )
    val status = authorization.state
    val isReady get() = authorization.grantedBroker != null
    internal val currentGrant get() = authorization.currentGrant

    fun init(app: android.app.Application) {
        // A single process listener never retains a screen or delivers an old
        // dialog result to another request. The broker, not grantResult, decides.
        Shizuku.addRequestPermissionResultListener { code, _ ->
            if (authorization.finishRequest(code)) refresh(app)
        }
        Shizuku.addBinderReceivedListenerSticky {
            ShellBrokerHub.syncState()
            refresh(app)
        }
        Shizuku.addBinderDeadListener {
            ShellBrokerHub.syncState()
            if (authorization.syncBroker()) refresh(app)
        }
        ShellBrokerHub.addChangeListener {
            authorization.syncBroker()
            refresh(app)
        }
        refresh(app)
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        scope.launch {
            ShellBrokerHub.syncState()
            if (ShellBrokerHub.activeBinder()?.isBinderAlive != true) {
                authorization.recordInstallation(isInstalled(app))
                return@launch
            }
            // A foreground refresh must observe a change made while a previous
            // transaction was running, even when the broker itself is unchanged.
            authorization.refresh()
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        val owner = authorization.claimRetry() ?: return
        scope.launch {
            try {
                for (wait in listOf(350L, 750L, 1500L)) {
                    kotlinx.coroutines.delay(wait)
                    if (!authorization.retry(owner)) break
                }
            } finally { authorization.releaseRetry(owner) }
        }
    }

    internal suspend fun awaitWakeGrant() = authorization.awaitWakeGrant()

    suspend fun verifyReady(): Boolean {
        val verified = withContext(Dispatchers.IO) { verifyGrant() }
        return verified != null && verified === currentGrant
    }

    // JNI admission, capture and write checks run on workers, never in Compose.
    internal fun verifyGrant(): ShizukuAuthorization.Grant? =
        authorization.verifyGrant().also { if (it == null) scheduleRetry() }

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

    /** Shizuku app 是否已安装（manifest 里有 `<queries>`，Android 11+ 才能查到）。 */
    @Suppress("DEPRECATION")
    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
        true
    }.getOrDefault(false)

    /** 打开 Shizuku app 主界面（未运行/未安装时引导用户去处理）。 */
    fun openShizukuApp(context: Context): Boolean = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
            ?: return false
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    /** GitHub 最新正式发布页，随上游更新而变化，不固定 APK 版本。 */
    fun openShizukuSite(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/RikkaApps/Shizuku/releases/latest"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun requestPermissionIfNeeded() {
        val revision = authorization.revision
        scope.launch {
            if (verifyGrant() != null) return@launch
            val code = authorization.beginRequest(revision) ?: return@launch
            try {
                Shizuku.requestPermission(code)
            } catch (_: Throwable) {
                if (authorization.finishRequest(code)) verifyGrant()
            }
        }
    }

    /**
     * 以 shell 身份执行单行命令（调用方自行拼好；参数一律用 [shellQuote] 转义）。
     *
     * 阻塞实现跑在 [Dispatchers.IO]；**必须在后台上下文调用**——在主线程上下文调用会
     * 记日志并抛 [IllegalStateException]（见类注释的 ANR 教训）。
     *
     * @param timeoutMs 等待进程退出的上限；超时后 destroy 并返回已收集的输出。
     */
    suspend fun exec(command: String, timeoutMs: Long = 8_000, canStart: (() -> Boolean)? = null): ExecResult {
        assertNotMainThread(command)
        return withContext(Dispatchers.IO) { doExec(command, timeoutMs, canStart) }
    }

    /** 主线程守卫：记录并断言，绝不放行到进程等待。 */
    private fun assertNotMainThread(command: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            mainThreadViolations++
            Log.e(TAG, "主线程调用 shell（第 $mainThreadViolations 次）cmd=${command.take(80)}——必须切到后台线程")
            throw IllegalStateException("ShizukuTools.exec 禁止主线程调用（cmd=${command.take(60)}）")
        }
    }

    /** Called on the dedicated MAC worker. Bound the shell child as well as the caller's wait. */
    internal fun readBluetoothAddress(): ExecResult {
        val command = "timeout 2 content query --uri content://settings/secure/bluetooth_address"
        assertNotMainThread(command)
        return doExec(command, 2_000)
    }

    /** Compose may invoke this on Main. Keep the readiness check and exec's thread guard on IO. */
    suspend fun probeShellHealth(): ExecResult = probeShellHealth({ isReady }) { cmd, ms -> exec(cmd, ms) }

    internal suspend fun probeShellHealth(
        ready: () -> Boolean,
        execute: suspend (String, Long) -> ExecResult,
    ): ExecResult = withContext(Dispatchers.IO) {
        try {
            if (!ready()) ExecResult(-1, "", "Shizuku 未就绪")
            else execute("timeout 2 sh -c 'id && settings get global device_name >/dev/null'", 2_500)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ExecResult(-1, "", "Shell 能力检测失败：${error.javaClass.simpleName}")
        }
    }

    private fun doExec(command: String, timeoutMs: Long, canStart: (() -> Boolean)? = null): ExecResult {
        val binder = ShellBrokerHub.activeBinder()
            ?: return ExecResult(-1, "", "特权 Shell 未连接")
        return try {
            val service = IShizukuService.Stub.asInterface(binder)
            if (canStart?.invoke() == false) return ExecResult(-1, "", "启动请求已失效")
            val process = service.newProcess(arrayOf("sh", "-c", command), null, null)
            runBoundedProcessIO(
                timeoutMs = timeoutMs,
                readStdout = {
                    process.inputStream?.use { pfd -> FileInputStream(pfd.fileDescriptor).readBytes() } ?: ByteArray(0)
                },
                readStderr = {
                    process.errorStream?.use { pfd -> FileInputStream(pfd.fileDescriptor).readBytes() } ?: ByteArray(0)
                },
                waitForTimeout = { ms -> process.waitForTimeout(ms, TimeUnit.MILLISECONDS.toString()) },
                destroy = { process.destroy() },
                exitValue = { process.exitValue() },
            )
        } catch (t: Throwable) {
            ExecResult(-1, "", "命令执行失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * 并行排空 stdout / stderr，同时在调用线程按 [timeoutMs] 独立等待进程退出；
     * 超时立即强杀进程打破管道阻塞，杜绝挂起命令导致永不返回。
     */
    internal fun runBoundedProcessIO(
        timeoutMs: Long,
        readStdout: () -> ByteArray,
        readStderr: () -> ByteArray,
        waitForTimeout: (Long) -> Boolean,
        destroy: () -> Unit,
        exitValue: () -> Int,
    ): ExecResult {
        val outRef = AtomicReference<ByteArray?>(null)
        val errRef = AtomicReference<ByteArray?>(null)
        val outThread = Thread({
            runCatching { outRef.set(readStdout()) }
        }, "cockpit-exec-out").apply {
            isDaemon = true
            start()
        }
        val errThread = Thread({
            runCatching { errRef.set(readStderr()) }
        }, "cockpit-exec-err").apply {
            isDaemon = true
            start()
        }
        val finished = runCatching { waitForTimeout(timeoutMs) }.getOrDefault(false)
        if (!finished) {
            runCatching { destroy() }
        }
        runCatching { outThread.join(500) }
        runCatching { errThread.join(500) }
        val pipeTimedOut = outThread.isAlive || errThread.isAlive
        if (pipeTimedOut) {
            runCatching { destroy() }
            runCatching { outThread.interrupt() }
            runCatching { errThread.interrupt() }
        }
        val code = if (finished && !pipeTimedOut) runCatching { exitValue() }.getOrDefault(-1) else -1
        val out = outRef.get()?.decodeToString()?.trim().orEmpty()
        val errRaw = errRef.get()?.decodeToString()?.trim().orEmpty()
        val err = when {
            !finished && errRaw.isEmpty() -> "命令执行超时 (${timeoutMs}ms)"
            pipeTimedOut && errRaw.isEmpty() -> "输出管道读取超时"
            else -> errRaw
        }
        return ExecResult(code, out, err)
    }
}
