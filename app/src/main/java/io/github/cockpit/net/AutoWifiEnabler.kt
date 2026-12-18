package io.github.cockpit.net

import android.os.SystemClock
import io.github.cockpit.shizuku.ExecResult
import io.github.cockpit.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 连车自动开启系统 WLAN（依赖内置 UID 2000 引擎）：
 * - 通过按连接代次（`attemptKey`）单飞（`synchronized` + `CompletableDeferred`）对
 *   `runConnect` 早期预热与 `WifiJoiner` 入网前检查去重：
 *   同一连接尝试共享绝对截止时间（4s）、命令是否已提交标记与终态结果，
 *   命令一旦发出即使前协程取消或引擎随后掉线也不再重复发命令或叠加第二个 4s 窗口；
 *   不同连接尝试之间绝不复用旧失败结果；
 * - 实际 `exec(...)` 运行在独立的后台工作协程（`workerScope`），**首个调用者与后续等待者统一通过剩余截止时间有界等待**，
 *   确保即便底层同步 Binder `newProcess()` 阻塞，连接协程与 `connectingAttempt` 也能按期退出或响应取消；
 * - 执行 `cmd wifi set-wifi-enabled enabled` 前动态复核开关与连接有效性（并传入 `canStart`），
 *   执行后轮询等待 `isWifiEnabled` 真正就绪（同时监测 `shizukuReady()` 掉线早退）；
 * - 仅在连接阶段自动开启，下车断连不主动关闭 WLAN。
 */
internal object AutoWifiEnabler {
    const val ENABLE_WIFI_COMMAND = "cmd wifi set-wifi-enabled enabled"
    const val EXEC_TIMEOUT_MS = 3_000L
    const val READY_TIMEOUT_MS = 4_000L
    const val POLL_INTERVAL_MS = 150L

    enum class Status {
        ALREADY_ENABLED,
        ENABLED_BY_SHELL,
        SKIPPED_DISABLED,
        SKIPPED_NO_SHELL,
        FAILED,
    }

    data class Outcome(
        val status: Status,
        val elapsedMs: Long = 0L,
        val exitCode: Int? = null,
        val errorSnippet: String = "",
    ) {
        val wifiReady: Boolean
            get() = status == Status.ALREADY_ENABLED || status == Status.ENABLED_BY_SHELL
    }

    internal class Coordinator(
        private val nowElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
        private val sleepMs: suspend (Long) -> Unit = { delay(it) },
        private val awaitBounded: suspend (Long, CompletableDeferred<Outcome>) -> Outcome? = { timeoutMs, deferred ->
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        },
        private val workerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        private val readyTimeoutMs: Long = READY_TIMEOUT_MS,
        private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    ) {
        private class InFlight(
            val attemptKey: Any?,
            val deadlineMs: Long,
            val deferred: CompletableDeferred<Outcome>,
        )

        private class AttemptState(
            val key: Any,
            val startedAtMs: Long,
            val deadlineMs: Long,
            var commandDispatched: Boolean = false,
            var terminalOutcome: Outcome? = null,
        )

        private val stateLock = Any()
        private var inFlight: InFlight? = null
        private var lastAttempt: AttemptState? = null

        suspend fun ensureEnabled(
            enabled: () -> Boolean,
            isWifiEnabled: () -> Boolean,
            shizukuReady: () -> Boolean,
            exec: suspend (String, Long, (() -> Boolean)?) -> ExecResult = { cmd, timeout, canStart ->
                ShizukuTools.exec(cmd, timeout, canStart)
            },
            log: (String) -> Unit = {},
            stillCurrent: () -> Boolean = { true },
            source: String = "connect",
            attemptKey: Any? = null,
            onWaitEntered: (() -> Unit)? = null,
        ): Outcome {
            if (isWifiEnabled()) return Outcome(Status.ALREADY_ENABLED)
            val callerStartedAt = nowElapsedMs()
            val callerFallbackDeadline = callerStartedAt + readyTimeoutMs

            while (true) {
                currentCoroutineContext().ensureActive()
                var joinSameAttempt: Pair<InFlight, Long>? = null
                var waitPreviousAttempt: Pair<InFlight, Long>? = null
                var immediate: Outcome? = null
                var launchedFlight: InFlight? = null
                var activeAttempt: AttemptState? = null
                var effectiveStart = callerStartedAt
                var effectiveDeadline = callerFallbackDeadline
                var skipExecPollOnly = false

                synchronized(stateLock) {
                    if (isWifiEnabled()) {
                        if (attemptKey != null && lastAttempt?.key == attemptKey) {
                            lastAttempt?.terminalOutcome = null
                        }
                        immediate = Outcome(Status.ALREADY_ENABLED)
                    } else {
                        val attempt = if (attemptKey != null) {
                            lastAttempt?.takeIf { it.key == attemptKey }
                                ?: AttemptState(attemptKey, callerStartedAt, callerFallbackDeadline).also {
                                    lastAttempt = it
                                }
                        } else null
                        activeAttempt = attempt
                        effectiveStart = attempt?.startedAtMs ?: callerStartedAt
                        effectiveDeadline = attempt?.deadlineMs ?: callerFallbackDeadline

                        val running = inFlight
                        val runningExpired = running != null && nowElapsedMs() >= running.deadlineMs
                        when {
                            running != null && running.attemptKey == attemptKey -> {
                                joinSameAttempt = running to effectiveDeadline
                            }
                            running != null && !runningExpired -> {
                                waitPreviousAttempt = running to minOf(effectiveDeadline, running.deadlineMs)
                            }
                            attempt?.terminalOutcome != null -> {
                                immediate = attempt.terminalOutcome
                            }
                            !enabled() -> {
                                immediate = Outcome(Status.SKIPPED_DISABLED)
                            }
                            !stillCurrent() -> {
                                immediate = Outcome(Status.FAILED, errorSnippet = "cancelled_before_exec")
                            }
                            !shizukuReady() -> {
                                immediate = Outcome(Status.SKIPPED_NO_SHELL)
                            }
                            nowElapsedMs() >= effectiveDeadline -> {
                                val elapsed = (nowElapsedMs() - effectiveStart).coerceAtLeast(0L)
                                val timedOut = Outcome(Status.FAILED, elapsedMs = elapsed, errorSnippet = "timeout")
                                attempt?.terminalOutcome = timedOut
                                immediate = timedOut
                            }
                            else -> {
                                skipExecPollOnly = attempt?.commandDispatched == true
                                launchedFlight = InFlight(attemptKey, effectiveDeadline, CompletableDeferred())
                                inFlight = launchedFlight
                            }
                        }
                    }
                }

                if (immediate != null) return immediate!!

                val previous = waitPreviousAttempt
                if (previous != null) {
                    val (prevFlight, waitDeadline) = previous
                    val remaining = waitDeadline - nowElapsedMs()
                    if (remaining > 0L) {
                        onWaitEntered?.invoke()
                        awaitBounded(remaining, prevFlight.deferred)
                    }
                    continue
                }

                val flightToAwait: InFlight
                val deadlineToAwait: Long
                val newlyLaunched = launchedFlight
                if (newlyLaunched != null) {
                    val attemptRef = activeAttempt
                    val startRef = effectiveStart
                    val deadlineRef = effectiveDeadline
                    val skipExec = skipExecPollOnly
                    // Run potentially blocking shell Binder IPC in an isolated worker coroutine so
                    // even the FIRST caller (e.g. runConnect's autoWifiJob) is strictly bounded by
                    // the shared 4s deadline and responds immediately to cancellation.
                    workerScope.launch {
                        var result: Outcome? = null
                        var dispatchedThisCall = false
                        try {
                            result = runEnableAttempt(
                                startedAt = startRef,
                                deadline = deadlineRef,
                                skipExecPollOnly = skipExec,
                                markDispatched = {
                                    dispatchedThisCall = true
                                    synchronized(stateLock) {
                                        attemptRef?.commandDispatched = true
                                    }
                                },
                                enabled = enabled,
                                isWifiEnabled = isWifiEnabled,
                                shizukuReady = shizukuReady,
                                exec = exec,
                                log = log,
                                stillCurrent = stillCurrent,
                                source = source,
                            )
                        } catch (cancelled: CancellationException) {
                            result = Outcome(
                                Status.FAILED,
                                elapsedMs = (nowElapsedMs() - startRef).coerceAtLeast(0L),
                                errorSnippet = "aborted",
                            )
                            throw cancelled
                        } catch (t: Throwable) {
                            result = Outcome(
                                Status.FAILED,
                                elapsedMs = (nowElapsedMs() - startRef).coerceAtLeast(0L),
                                errorSnippet = t.javaClass.simpleName,
                            )
                        } finally {
                            val finalOutcome = result ?: Outcome(Status.FAILED, errorSnippet = "aborted")
                            synchronized(stateLock) {
                                if (inFlight === newlyLaunched) inFlight = null
                                if (attemptRef != null) {
                                    if (dispatchedThisCall) attemptRef.commandDispatched = true
                                    if (finalOutcome.wifiReady) {
                                        attemptRef.terminalOutcome = null
                                    } else {
                                        val isCancelledOnly = finalOutcome.status == Status.FAILED &&
                                            (finalOutcome.errorSnippet == "aborted" || finalOutcome.errorSnippet == "cancelled_before_exec")
                                        val isPostDispatchTerminal = attemptRef.commandDispatched &&
                                            (finalOutcome.status == Status.FAILED || finalOutcome.status == Status.SKIPPED_NO_SHELL)
                                        if ((!isCancelledOnly && finalOutcome.status == Status.FAILED) ||
                                            (!isCancelledOnly && isPostDispatchTerminal)
                                        ) {
                                            attemptRef.terminalOutcome = finalOutcome
                                        }
                                    }
                                }
                            }
                            newlyLaunched.deferred.complete(finalOutcome)
                        }
                    }
                    flightToAwait = newlyLaunched
                    deadlineToAwait = deadlineRef
                } else {
                    val (sharedFlight, sharedDeadline) = checkNotNull(joinSameAttempt)
                    flightToAwait = sharedFlight
                    deadlineToAwait = sharedDeadline
                }

                val remaining = deadlineToAwait - nowElapsedMs()
                if (remaining <= 0L) {
                    return if (isWifiEnabled()) Outcome(Status.ALREADY_ENABLED)
                    else {
                        val elapsed = (nowElapsedMs() - effectiveStart).coerceAtLeast(0L)
                        val timedOut = Outcome(Status.FAILED, elapsedMs = elapsed, errorSnippet = "timeout")
                        synchronized(stateLock) {
                            if (activeAttempt?.terminalOutcome == null) activeAttempt?.terminalOutcome = timedOut
                        }
                        timedOut
                    }
                }
                if (newlyLaunched == null) onWaitEntered?.invoke()
                val awaited = awaitBounded(remaining, flightToAwait.deferred)
                if (awaited == null) {
                    if (isWifiEnabled()) return Outcome(Status.ALREADY_ENABLED)
                    val elapsed = (nowElapsedMs() - effectiveStart).coerceAtLeast(0L)
                    val timedOut = Outcome(Status.FAILED, elapsedMs = elapsed, errorSnippet = "timeout")
                    synchronized(stateLock) {
                        if (activeAttempt?.terminalOutcome == null) activeAttempt?.terminalOutcome = timedOut
                    }
                    return timedOut
                }
                if (newlyLaunched != null && awaited.wifiReady) return awaited
                if (isWifiEnabled()) return Outcome(Status.ALREADY_ENABLED)
                // If an earlier caller aborted while this caller is still live and within the
                // SAME deadline, loop back to poll remaining budget (without re-dispatching exec).
                if (awaited.status == Status.FAILED &&
                    (awaited.errorSnippet == "aborted" || awaited.errorSnippet == "cancelled_before_exec") &&
                    stillCurrent() &&
                    nowElapsedMs() < deadlineToAwait
                ) {
                    continue
                }
                return awaited
            }
        }

        private suspend fun runEnableAttempt(
            startedAt: Long,
            deadline: Long,
            skipExecPollOnly: Boolean,
            markDispatched: () -> Unit,
            enabled: () -> Boolean,
            isWifiEnabled: () -> Boolean,
            shizukuReady: () -> Boolean,
            exec: suspend (String, Long, (() -> Boolean)?) -> ExecResult,
            log: (String) -> Unit,
            stillCurrent: () -> Boolean,
            source: String,
        ): Outcome {
            currentCoroutineContext().ensureActive()
            if (isWifiEnabled()) return Outcome(Status.ALREADY_ENABLED)
            if (!enabled()) return Outcome(Status.SKIPPED_DISABLED)
            if (!stillCurrent()) return Outcome(Status.FAILED, errorSnippet = "cancelled_before_exec")
            if (!shizukuReady()) return Outcome(Status.SKIPPED_NO_SHELL)

            var exitCode: Int? = null
            var resOut = ""
            var resErr = ""
            if (!skipExecPollOnly) {
                val execBudget = minOf(EXEC_TIMEOUT_MS, (deadline - nowElapsedMs()).coerceAtLeast(1L))
                val canStart: () -> Boolean = {
                    enabled() && stillCurrent() && shizukuReady() && !isWifiEnabled() && nowElapsedMs() < deadline
                }
                markDispatched()
                val res = exec(ENABLE_WIFI_COMMAND, execBudget, canStart)
                exitCode = res.code
                resOut = res.out
                resErr = res.err
                if (isWifiEnabled()) {
                    val elapsed = (nowElapsedMs() - startedAt).coerceAtLeast(0L)
                    log("AUTO-WIFI: 已通过内置引擎自动开启 WLAN（source=$source elapsedMs=$elapsed code=${res.code}）")
                    return Outcome(Status.ENABLED_BY_SHELL, elapsedMs = elapsed, exitCode = res.code)
                }
                if (!enabled()) return Outcome(Status.SKIPPED_DISABLED, elapsedMs = (nowElapsedMs() - startedAt).coerceAtLeast(0L), exitCode = res.code)
                if (!stillCurrent()) {
                    val elapsed = (nowElapsedMs() - startedAt).coerceAtLeast(0L)
                    return Outcome(Status.FAILED, elapsedMs = elapsed, exitCode = res.code, errorSnippet = "aborted")
                }
                if (!shizukuReady()) {
                    val elapsed = (nowElapsedMs() - startedAt).coerceAtLeast(0L)
                    return Outcome(Status.SKIPPED_NO_SHELL, elapsedMs = elapsed, exitCode = res.code, errorSnippet = "engine_disconnected")
                }
            }

            while (!isWifiEnabled() && stillCurrent() && enabled() && shizukuReady() && nowElapsedMs() < deadline) {
                currentCoroutineContext().ensureActive()
                val remaining = (deadline - nowElapsedMs()).coerceAtLeast(1L)
                sleepMs(minOf(pollIntervalMs, remaining))
            }
            val elapsed = (nowElapsedMs() - startedAt).coerceAtLeast(0L)
            return when {
                isWifiEnabled() -> {
                    log("AUTO-WIFI: 已通过内置引擎自动开启 WLAN（source=$source elapsedMs=$elapsed code=$exitCode）")
                    Outcome(Status.ENABLED_BY_SHELL, elapsedMs = elapsed, exitCode = exitCode)
                }
                !enabled() -> Outcome(Status.SKIPPED_DISABLED, elapsedMs = elapsed, exitCode = exitCode)
                !shizukuReady() -> {
                    log("AUTO-WIFI: 自动开启 WLAN 中途内置引擎离线（source=$source elapsedMs=$elapsed code=$exitCode）")
                    Outcome(Status.SKIPPED_NO_SHELL, elapsedMs = elapsed, exitCode = exitCode, errorSnippet = "engine_disconnected")
                }
                else -> {
                    val snippet = resErr.ifBlank { resOut }.lineSequence().firstOrNull()?.trim().orEmpty().take(120)
                    val reason = if (!stillCurrent()) "aborted" else if (snippet.isNotEmpty()) snippet else "timeout"
                    log("AUTO-WIFI: 自动开启 WLAN 未就绪（source=$source elapsedMs=$elapsed code=$exitCode detail=$reason）")
                    Outcome(Status.FAILED, elapsedMs = elapsed, exitCode = exitCode, errorSnippet = reason)
                }
            }
        }
    }

    private val defaultCoordinator = Coordinator()

    suspend fun ensureEnabled(
        enabled: () -> Boolean,
        isWifiEnabled: () -> Boolean,
        shizukuReady: () -> Boolean = { ShizukuTools.isReady },
        exec: suspend (String, Long, (() -> Boolean)?) -> ExecResult = { cmd, timeout, canStart ->
            ShizukuTools.exec(cmd, timeout, canStart)
        },
        log: (String) -> Unit = {},
        stillCurrent: () -> Boolean = { true },
        source: String = "connect",
        attemptKey: Any? = null,
    ): Outcome = defaultCoordinator.ensureEnabled(
        enabled = enabled,
        isWifiEnabled = isWifiEnabled,
        shizukuReady = shizukuReady,
        exec = exec,
        log = log,
        stillCurrent = stillCurrent,
        source = source,
        attemptKey = attemptKey,
    )

    internal suspend fun ensureReadyForJoin(
        isWifiEnabled: () -> Boolean,
        shizukuReady: () -> Boolean,
        autoEnableEnabled: () -> Boolean,
        ensureEnabled: suspend () -> Outcome,
    ): Pair<Boolean, String?> {
        if (isWifiEnabled()) return true to null
        if (!shizukuReady()) return false to "Wi-Fi 开关已关闭且内置引擎未就绪；请开启 Wi-Fi 后重试"
        if (!autoEnableEnabled()) return false to "Wi-Fi 开关已关闭；请开启 Wi-Fi 或打开「连车自动开启 WLAN」后重试"
        val outcome = ensureEnabled()
        // Always re-verify actual hardware Wi-Fi state so a stale success cannot slip through if Wi-Fi turned off again.
        if (isWifiEnabled()) return true to null
        val detail = outcome.errorSnippet.ifBlank {
            if (outcome.wifiReady) "wifi_turned_off_after_enable" else outcome.status.name
        }
        return false to "自动开启 Wi-Fi 未就绪（$detail）；请手动开启 Wi-Fi 后重试"
    }
}
