package io.github.cockpit.net

import io.github.cockpit.shizuku.ExecResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AutoWifiEnablerTest {

    @Test
    fun alreadyEnabledSkipsShellCompletely() = runTest {
        var execCalls = 0
        val coordinator = AutoWifiEnabler.Coordinator(nowElapsedMs = { 1_000L }, sleepMs = {})
        val outcome = coordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { true },
            shizukuReady = { true },
            exec = { _, _, _ -> execCalls++; ExecResult(0, "", "") },
        )
        assertEquals(AutoWifiEnabler.Status.ALREADY_ENABLED, outcome.status)
        assertTrue(outcome.wifiReady)
        assertEquals(0, execCalls)
    }

    @Test
    fun disabledSettingOrMissingShellNeverInvokesExec() = runTest {
        var execCalls = 0
        val coordinator = AutoWifiEnabler.Coordinator(nowElapsedMs = { 1_000L }, sleepMs = {})

        val disabled = coordinator.ensureEnabled(
            enabled = { false },
            isWifiEnabled = { false },
            shizukuReady = { true },
            exec = { _, _, _ -> execCalls++; ExecResult(0, "", "") },
        )
        assertEquals(AutoWifiEnabler.Status.SKIPPED_DISABLED, disabled.status)
        assertFalse(disabled.wifiReady)

        val noShell = coordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { false },
            shizukuReady = { false },
            exec = { _, _, _ -> execCalls++; ExecResult(0, "", "") },
        )
        assertEquals(AutoWifiEnabler.Status.SKIPPED_NO_SHELL, noShell.status)
        assertFalse(noShell.wifiReady)
        assertEquals(0, execCalls)
    }

    @Test
    fun enablesViaShellAndWaitsUntilWifiHardwareReportsReady() = runTest {
        var nowMs = 10_000L
        var polls = 0
        var wifiOn = false
        val cmds = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val coordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { nowMs },
            sleepMs = { dt ->
                nowMs += dt
                polls++
                if (polls >= 3) wifiOn = true
            },
            workerScope = backgroundScope,
            readyTimeoutMs = 4_000L,
            pollIntervalMs = 150L,
        )

        val outcome = coordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { wifiOn },
            shizukuReady = { true },
            exec = { cmd, timeout, canStart ->
                assertTrue(canStart?.invoke() == true)
                cmds.add("$cmd@$timeout")
                ExecResult(0, "", "")
            },
            log = logs::add,
            source = "acl-connect",
            attemptKey = 42L,
        )

        assertEquals(AutoWifiEnabler.Status.ENABLED_BY_SHELL, outcome.status)
        assertTrue(outcome.wifiReady)
        assertEquals(450L, outcome.elapsedMs)
        assertEquals(listOf("${AutoWifiEnabler.ENABLE_WIFI_COMMAND}@${AutoWifiEnabler.EXEC_TIMEOUT_MS}"), cmds)
        assertTrue("expected AUTO-WIFI success log, got $logs", logs.any { "AUTO-WIFI:" in it && "acl-connect" in it })
    }

    @Test
    fun concurrentEarlyWarmupAndWifiJoinDeduplicateToSingleShellCommand() = runTest {
        var wifiOn = false
        val execCount = AtomicInteger(0)
        val execStarted = CompletableDeferred<Unit>()
        val releaseExec = CompletableDeferred<Unit>()
        val coordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { 1_000L },
            sleepMs = {},
            workerScope = backgroundScope,
        )

        val earlyWarmup = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { wifiOn },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execCount.incrementAndGet()
                    execStarted.complete(Unit)
                    releaseExec.await()
                    wifiOn = true
                    ExecResult(0, "", "")
                },
                source = "acl-connect",
                attemptKey = 100L,
            )
        }
        execStarted.await()
        val joinWaiter = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { wifiOn },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execCount.incrementAndGet()
                    ExecResult(0, "", "")
                },
                source = "wifi-join",
                attemptKey = 100L,
            )
        }
        releaseExec.complete(Unit)

        val first = earlyWarmup.await()
        val second = joinWaiter.await()
        assertEquals(1, execCount.get())
        assertEquals(AutoWifiEnabler.Status.ENABLED_BY_SHELL, first.status)
        assertEquals(AutoWifiEnabler.Status.ALREADY_ENABLED, second.status)
        assertTrue(first.wifiReady && second.wifiReady)
    }

    @Test
    fun concurrentAndSequentialFailureWithinSameAttemptSharesSingleCommandAndDeadline() = runTest {
        var nowMs = 2_000L
        val execCount = AtomicInteger(0)
        val execStarted = CompletableDeferred<Unit>()
        val releaseExec = CompletableDeferred<Unit>()
        val coordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { nowMs },
            sleepMs = { dt -> nowMs += dt },
            workerScope = backgroundScope,
            readyTimeoutMs = 4_000L,
            pollIntervalMs = 1_000L,
        )

        val warmup = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { false },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execCount.incrementAndGet()
                    execStarted.complete(Unit)
                    releaseExec.await()
                    ExecResult(1, "", "permission denied")
                },
                source = "acl-connect",
                attemptKey = 7L,
            )
        }
        execStarted.await()
        val concurrentJoin = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { false },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execCount.incrementAndGet()
                    ExecResult(0, "", "")
                },
                source = "wifi-join",
                attemptKey = 7L,
            )
        }
        releaseExec.complete(Unit)

        val first = warmup.await()
        val second = concurrentJoin.await()
        assertEquals(1, execCount.get())
        assertEquals(AutoWifiEnabler.Status.FAILED, first.status)
        assertEquals(AutoWifiEnabler.Status.FAILED, second.status)
        assertEquals(4_000L, nowMs - 2_000L)

        // Later join call within the SAME attempt reuses failure without stacking another 4s wait
        val lateSameAttempt = coordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { false },
            shizukuReady = { true },
            exec = { _, _, _ ->
                execCount.incrementAndGet()
                ExecResult(0, "", "")
            },
            source = "wifi-join",
            attemptKey = 7L,
        )
        assertEquals(1, execCount.get())
        assertEquals(AutoWifiEnabler.Status.FAILED, lateSameAttempt.status)
        assertEquals(4_000L, nowMs - 2_000L)

        // A NEW connection attempt must NOT reuse the old attempt's failure
        var wifiOn = false
        val nextAttempt = coordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { wifiOn },
            shizukuReady = { true },
            exec = { _, _, _ ->
                execCount.incrementAndGet()
                wifiOn = true
                ExecResult(0, "", "")
            },
            source = "acl-connect",
            attemptKey = 8L,
        )
        assertEquals(2, execCount.get())
        assertEquals(AutoWifiEnabler.Status.ENABLED_BY_SHELL, nextAttempt.status)
    }

    @Test
    fun engineDropDuringPollingExitsImmediatelyAndSameAttemptNeverReExecutes() = runTest {
        var nowMs = 1_000L
        var engineReady = true
        var polls = 0
        val execCount = AtomicInteger(0)
        val coordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { nowMs },
            sleepMs = { dt ->
                nowMs += dt
                polls++
                engineReady = false // Engine drops on first poll
            },
            workerScope = backgroundScope,
            readyTimeoutMs = 4_000L,
            pollIntervalMs = 200L,
        )

        val dropped = coordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { false },
            shizukuReady = { engineReady },
            exec = { _, _, _ ->
                execCount.incrementAndGet()
                ExecResult(0, "", "")
            },
            attemptKey = 55L,
        )
        assertEquals(AutoWifiEnabler.Status.SKIPPED_NO_SHELL, dropped.status)
        assertEquals(1, polls)
        assertEquals(200L, nowMs - 1_000L) // Exited immediately instead of waiting full 4s

        // Even if engine recovers during the SAME attempt, command is NOT dispatched a second time
        engineReady = true
        val retrySameAttempt = coordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { false },
            shizukuReady = { engineReady },
            exec = { _, _, _ ->
                execCount.incrementAndGet()
                ExecResult(0, "", "")
            },
            attemptKey = 55L,
        )
        assertEquals(1, execCount.get())
        assertEquals(AutoWifiEnabler.Status.SKIPPED_NO_SHELL, retrySameAttempt.status)
    }

    @Test
    fun cancelledFirstCallerAfterDispatchSharesRemainingDeadlineWithoutReExecuting() = runTest {
        var nowMs = 5_000L
        var firstCallerAlive = true
        val execCount = AtomicInteger(0)
        val execStarted = CompletableDeferred<Unit>()
        val releaseExec = CompletableDeferred<Unit>()
        val waiterEntered = CompletableDeferred<Unit>()
        val coordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { nowMs },
            sleepMs = { dt -> nowMs += dt },
            workerScope = backgroundScope,
            readyTimeoutMs = 4_000L,
            pollIntervalMs = 500L,
        )

        val warmup = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { false },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execCount.incrementAndGet()
                    execStarted.complete(Unit)
                    nowMs += 1_500L
                    releaseExec.await()
                    ExecResult(0, "", "")
                },
                stillCurrent = { firstCallerAlive },
                attemptKey = 99L,
            )
        }
        execStarted.await()

        val joinWaiter = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { false },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execCount.incrementAndGet()
                    ExecResult(0, "", "")
                },
                stillCurrent = { true },
                attemptKey = 99L,
                onWaitEntered = { waiterEntered.complete(Unit) },
            )
        }
        waiterEntered.await()
        // First caller loses liveness and cancels while worker exec finishes
        firstCallerAlive = false
        warmup.cancelAndJoin()
        releaseExec.complete(Unit)

        val outcome = joinWaiter.await()
        assertEquals(1, execCount.get()) // Must NOT dispatch a second shell command
        assertEquals(AutoWifiEnabler.Status.FAILED, outcome.status)
        assertEquals("timeout", outcome.errorSnippet)
        assertEquals(4_000L, nowMs - 5_000L) // Shared exact 4s deadline from first caller
    }

    @Test
    fun firstCallerAndWaiterBothReturnWithinSharedDeadlineWhenBinderBlocksIndefinitely() = runTest {
        val execStarted = CompletableDeferred<Unit>()
        val neverReturns = CompletableDeferred<ExecResult>()
        val coordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { testScheduler.currentTime },
            sleepMs = { delay(it) },
            workerScope = backgroundScope,
            readyTimeoutMs = 4_000L,
            pollIntervalMs = 200L,
        )

        val firstCaller = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { false },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execStarted.complete(Unit)
                    neverReturns.await() // Simulates synchronous Binder newProcess() hanging forever
                },
                attemptKey = 77L,
            )
        }
        execStarted.await()
        testScheduler.advanceTimeBy(1_200L)

        val secondWaiter = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { false },
                shizukuReady = { true },
                attemptKey = 77L,
            )
        }

        // Advance past the shared 4s deadline without manually cancelling firstCaller
        testScheduler.advanceTimeBy(2_801L)
        val firstOutcome = firstCaller.await()
        val secondOutcome = secondWaiter.await()
        assertEquals(AutoWifiEnabler.Status.FAILED, firstOutcome.status)
        assertEquals("timeout", firstOutcome.errorSnippet)
        assertEquals(AutoWifiEnabler.Status.FAILED, secondOutcome.status)
        assertEquals("timeout", secondOutcome.errorSnippet)

        // A subsequent new connection attempt is NOT blocked by the expired hung flight
        var wifiOn = false
        val nextAttempt = coordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { wifiOn },
            shizukuReady = { true },
            exec = { _, _, _ ->
                wifiOn = true
                ExecResult(0, "", "")
            },
            attemptKey = 78L,
        )
        assertEquals(AutoWifiEnabler.Status.ENABLED_BY_SHELL, nextAttempt.status)
    }

    @Test
    fun cancellingFirstCallerUnblocksImmediatelyEvenWhileBinderIsBlocked() = runTest {
        val execStarted = CompletableDeferred<Unit>()
        val neverReturns = CompletableDeferred<ExecResult>()
        val coordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { testScheduler.currentTime },
            sleepMs = { delay(it) },
            workerScope = backgroundScope,
            readyTimeoutMs = 4_000L,
        )

        val job = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { false },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execStarted.complete(Unit)
                    neverReturns.await()
                },
                attemptKey = 88L,
            )
        }
        execStarted.await()
        job.cancelAndJoin() // Must complete immediately without waiting for stuck Binder IPC
        assertTrue(job.isCancelled)
    }

    @Test
    fun disablingToggleAfterWaiterSuspendedPreventsNewShellCommand() = runTest {
        var nowMs = 1_000L
        var toggleEnabled = true
        val execCount = AtomicInteger(0)
        val prevStarted = CompletableDeferred<Unit>()
        val waiterEntered = CompletableDeferred<Unit>()
        val releasePrev = CompletableDeferred<Unit>()
        val coordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { nowMs },
            sleepMs = { dt -> nowMs += dt },
            workerScope = backgroundScope,
            readyTimeoutMs = 600L,
            pollIntervalMs = 200L,
        )

        val oldAttempt = async {
            coordinator.ensureEnabled(
                enabled = { true },
                isWifiEnabled = { false },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execCount.incrementAndGet()
                    prevStarted.complete(Unit)
                    releasePrev.await()
                    ExecResult(1, "", "failed")
                },
                attemptKey = 1L,
            )
        }
        prevStarted.await()

        val newAttempt = async {
            coordinator.ensureEnabled(
                enabled = { toggleEnabled },
                isWifiEnabled = { false },
                shizukuReady = { true },
                exec = { _, _, _ ->
                    execCount.incrementAndGet()
                    ExecResult(0, "", "")
                },
                attemptKey = 2L,
                onWaitEntered = { waiterEntered.complete(Unit) },
            )
        }
        // Wait until attempt 2 has actually entered suspended wait before flipping the toggle
        waiterEntered.await()
        toggleEnabled = false
        releasePrev.complete(Unit)

        oldAttempt.await()
        val outcome = newAttempt.await()
        assertEquals(1, execCount.get())
        assertEquals(AutoWifiEnabler.Status.SKIPPED_DISABLED, outcome.status)
    }

    @Test
    fun joinGateReverifiesLiveWifiHardwareStateAndBlocksScanWhenOff() = runTest {
        var scans = 0
        var requests = 0
        suspend fun runJoinGate(
            wifiOn: () -> Boolean,
            engineReady: () -> Boolean,
            autoEnable: () -> Boolean,
            enablerOutcome: AutoWifiEnabler.Outcome,
        ): Pair<Boolean, String?> {
            val (ready, reason) = AutoWifiEnabler.ensureReadyForJoin(
                isWifiEnabled = wifiOn,
                shizukuReady = engineReady,
                autoEnableEnabled = autoEnable,
                ensureEnabled = { enablerOutcome },
            )
            if (!ready) return false to reason
            scans++
            requests++
            return true to null
        }

        val cases = listOf(
            // Command failed
            Triple(true, true, AutoWifiEnabler.Outcome(AutoWifiEnabler.Status.FAILED, exitCode = 1, errorSnippet = "permission denied")),
            // Hardware readiness timeout
            Triple(true, true, AutoWifiEnabler.Outcome(AutoWifiEnabler.Status.FAILED, exitCode = 0, errorSnippet = "timeout")),
            // Stale success outcome while hardware Wi-Fi turned back off before join
            Triple(true, true, AutoWifiEnabler.Outcome(AutoWifiEnabler.Status.ENABLED_BY_SHELL, exitCode = 0)),
            // Built-in engine dropped
            Triple(false, true, AutoWifiEnabler.Outcome(AutoWifiEnabler.Status.SKIPPED_NO_SHELL)),
            // Toggle disabled
            Triple(true, false, AutoWifiEnabler.Outcome(AutoWifiEnabler.Status.SKIPPED_DISABLED)),
        )
        for ((engineReady, autoEnable, outcome) in cases) {
            val (ready, reason) = runJoinGate(
                wifiOn = { false },
                engineReady = { engineReady },
                autoEnable = { autoEnable },
                enablerOutcome = outcome,
            )
            assertFalse(ready)
            assertNotNull(reason)
        }
        assertEquals(0, scans)
        assertEquals(0, requests)
    }

    @Test
    fun returnsFailedCleanlyOnTimeoutOrAbortedAttempt() = runTest {
        var nowMs = 5_000L
        val logs = mutableListOf<String>()
        val coordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { nowMs },
            sleepMs = { dt -> nowMs += dt },
            workerScope = backgroundScope,
            readyTimeoutMs = 600L,
            pollIntervalMs = 200L,
        )

        val timedOut = coordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { false },
            shizukuReady = { true },
            exec = { _, _, _ -> ExecResult(1, "", "permission denied") },
            log = logs::add,
        )
        assertEquals(AutoWifiEnabler.Status.FAILED, timedOut.status)
        assertFalse(timedOut.wifiReady)
        assertEquals(1, timedOut.exitCode)
        assertEquals("permission denied", timedOut.errorSnippet)
        assertTrue(logs.any { "AUTO-WIFI:" in it && "permission denied" in it })

        var stillCurrent = true
        var sleepCount = 0
        val abortCoordinator = AutoWifiEnabler.Coordinator(
            nowElapsedMs = { 5_000L },
            sleepMs = {
                sleepCount++
                stillCurrent = false
            },
            workerScope = backgroundScope,
            readyTimeoutMs = 4_000L,
            pollIntervalMs = 150L,
        )
        val aborted = abortCoordinator.ensureEnabled(
            enabled = { true },
            isWifiEnabled = { false },
            shizukuReady = { true },
            exec = { _, _, _ -> ExecResult(0, "", "") },
            stillCurrent = { stillCurrent },
        )
        assertEquals(AutoWifiEnabler.Status.FAILED, aborted.status)
        assertEquals("aborted", aborted.errorSnippet)
        assertEquals(1, sleepCount)
    }
}
