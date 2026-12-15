package io.github.hypercar.carui

import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.OplusDeviceBrand
import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Self-rendered source only. Ask Android to wake the default assistant. */
object CarVoiceAssistant {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal fun buildWakeCommands(isOplus: Boolean): List<String> = buildList {
        if (isOplus) {
            // On ColorOS / Oplus, `input keyevent 219` always exits 0 even when ignored; try explicit
            // assistant intents first (verifying ActivityManager did not report an Error) and keep keyevent 219 as fallback.
            add("am start -a android.intent.action.VOICE_COMMAND")
            add("am start -a android.intent.action.ASSIST")
        }
        add("input keyevent 219")
    }

    internal suspend fun wakeWith(
        isOplus: Boolean,
        shizukuReady: () -> Boolean,
        isCurrent: () -> Boolean,
        exec: suspend (String, Long) -> ExecResult,
        log: (String) -> Unit,
    ): Boolean {
        if (!isCurrent()) return false
        if (!shizukuReady()) {
            log("VOICE-KEY: 无法唤醒手机助手：Shizuku 未就绪")
            return false
        }
        val commands = buildWakeCommands(isOplus)
        for (cmd in commands) {
            if (!isCurrent()) return false
            val res = try {
                exec(cmd, 3_000)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                log("VOICE-KEY: 手机助手请求失败（$cmd）：${t.message}")
                null
            } ?: continue
            val amReportedError = cmd.startsWith("am start") &&
                (res.out.contains("Error:", ignoreCase = true) || res.err.contains("Error:", ignoreCase = true))
            if (res.ok && !amReportedError) {
                val hint = if (cmd.startsWith("am start")) "（ColorOS 优先唤醒请求）" else "（使用手机麦克风，系统首次启用/锁屏限制仍适用；非识别成功确认）"
                log("VOICE-KEY: 手机默认助手请求 cmd=$cmd exit=${res.code} err=${res.err.take(160)}$hint")
                return true
            }
            log("VOICE-KEY: 手机助手命令失败 cmd=$cmd exit=${res.code} out=${res.out.take(120)} err=${res.err.take(160)}")
        }
        return false
    }

    fun wake(isCurrent: () -> Boolean) {
        scope.launch {
            wakeWith(
                isOplus = OplusDeviceBrand.isOplus(),
                shizukuReady = { ShizukuTools.isReady },
                isCurrent = isCurrent,
                exec = { cmd, timeout -> ShizukuTools.exec(cmd, timeout) },
                log = HyperCarRepo::log,
            )
        }
    }
}
