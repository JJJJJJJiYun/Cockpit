package io.github.hypercar.bluetooth

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import io.github.hypercar.iap2.BmwCaffProbe
import io.github.hypercar.net.WifiApRetry
import io.github.hypercar.session.CarHotspotReconnect
import io.github.hypercar.session.OppoQuickConnectGuard
import io.github.hypercar.shizuku.ExecResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BluetoothBondMonitorTest {

    @Test
    fun deviceFilter_respectsExplicitTargetAndIgnoresUnrelatedIdleDevices() {
        val target = "9C:DF:03:7F:1D:2B"
        assertTrue(BluetoothBondEventPolicy.shouldLogDeviceEvent("9c:df:03:7f:1d:2b", target, isPairedCar = false, hasCurrentSession = false))
        assertFalse(BluetoothBondEventPolicy.shouldLogDeviceEvent("AA:BB:CC:DD:EE:FF", target, isPairedCar = true, hasCurrentSession = true))

        // Without explicit target, only paired car or active session devices are logged
        assertFalse(BluetoothBondEventPolicy.shouldLogDeviceEvent("AA:BB:CC:DD:EE:FF", null, isPairedCar = false, hasCurrentSession = false))
        assertTrue(BluetoothBondEventPolicy.shouldLogDeviceEvent("AA:BB:CC:DD:EE:FF", null, isPairedCar = true, hasCurrentSession = false))
        assertTrue(BluetoothBondEventPolicy.shouldLogDeviceEvent("AA:BB:CC:DD:EE:FF", null, isPairedCar = false, hasCurrentSession = true))
        assertFalse(BluetoothBondEventPolicy.shouldLogDeviceEvent(null, null, isPairedCar = true, hasCurrentSession = true))
    }

    @Test
    fun pairingHoldTracker_holdsDuringBondingAndForExact30sAfterKeyMissing() {
        val tracker = BluetoothBondEventPolicy.PairingHoldTracker(holdMs = 30_000L, bondingMaxHoldMs = 120_000L)
        val peer = "9C:DF:03:7F:1D:2B"
        assertFalse(tracker.isHolding(peer, 1_000L))

        // Active BOND_BONDING holds up to bondingMaxHoldMs and releases immediately on BOND_BONDED
        tracker.onBondState(peer, BluetoothDevice.BOND_BONDING, 1_000L)
        assertTrue(tracker.isHolding(peer, 100_000L))
        assertFalse(tracker.isHolding("AA:BB:CC:DD:EE:FF", 100_000L))

        // Once BOND_BONDED arrives even within 30s, hold ends immediately
        tracker.onBondState(peer, BluetoothDevice.BOND_BONDED, 5_000L)
        assertFalse(tracker.isHolding(peer, 5_000L))

        // KEY_MISSING holds for [t, t + 30_000) and releases at exact t + 30_000; early BOND_BONDED also clears it
        tracker.onKeyMissingOrPairingRequest("9c:df:03:7f:1d:2b", 200_000L)
        assertTrue(tracker.isHolding(peer, 229_999L))
        assertFalse(tracker.isHolding(peer, 230_000L))
        tracker.onKeyMissingOrPairingRequest(peer, 250_000L)
        assertTrue(tracker.isHolding(peer, 255_000L))
        tracker.onBondState(peer, BluetoothDevice.BOND_BONDED, 255_000L)
        assertFalse(tracker.isHolding(peer, 255_000L))
    }

    @Test
    fun pairingHoldTracker_clearsOnTargetSwitchTerminalEventMissedBroadcastReconcileCapAndBtOff() {
        val tracker = BluetoothBondEventPolicy.PairingHoldTracker(holdMs = 30_000L, bondingMaxHoldMs = 120_000L)
        val peerA = "9C:DF:03:7F:1D:2B"
        val peerB = "AA:BB:CC:DD:EE:FF"

        // 1. Target A enters BOND_BONDING, user switches to target B; terminal event for A still clears via isTracked
        tracker.onBondState(peerA, BluetoothDevice.BOND_BONDING, 1_000L)
        assertTrue(tracker.isTracked(peerA))
        assertFalse(BluetoothBondEventPolicy.shouldLogDeviceEvent(peerA, peerB, isPairedCar = true, hasCurrentSession = true))
        if (tracker.isTracked(peerA)) {
            tracker.onBondState(peerA, BluetoothDevice.BOND_BONDED, 4_000L)
        }
        assertFalse(tracker.isHolding(peerA, 4_000L))
        assertFalse(tracker.isHolding(null, 4_000L))

        // 2. Missed terminal broadcast: applyLiveBondState detects actual BOND_BONDED and clears immediately
        tracker.onBondState(peerA, BluetoothDevice.BOND_BONDING, 10_000L)
        assertTrue(tracker.isHolding(peerA, 15_000L))
        val snapshot = tracker.bondingEntriesSnapshot()
        assertEquals(10_000L, snapshot[peerA])
        tracker.applyLiveBondState(peerA, expectedStartedAt = 10_000L, liveState = BluetoothDevice.BOND_BONDED, nowElapsedMs = 15_000L)
        assertFalse(tracker.isHolding(peerA, 15_000L))

        // 2b. Stale clock snapshot (now < startedAt) MUST NOT clear a newer BOND_BONDING, and ABA expectedStartedAt mismatch is ignored
        tracker.onBondState(peerA, BluetoothDevice.BOND_BONDING, 18_000L)
        assertTrue(tracker.isHolding(peerA, 17_500L))
        assertTrue(tracker.isHolding(null, 17_500L))
        assertEquals(18_000L, tracker.bondingEntriesSnapshot()[peerA])
        tracker.applyLiveBondState(peerA, expectedStartedAt = 10_000L, liveState = BluetoothDevice.BOND_NONE, nowElapsedMs = 18_500L)
        assertTrue(tracker.isHolding(peerA, 18_500L))
        tracker.onKeyMissingOrPairingRequest(peerB, 19_000L)
        assertTrue(tracker.isHolding(peerB, 18_500L))

        // 3. Even if broadcast AND reconcile never run, BOND_BONDING expires at bondingMaxHoldMs
        tracker.onBondState(peerA, BluetoothDevice.BOND_BONDING, 20_000L)
        assertTrue(tracker.isHolding(peerA, 139_999L))
        assertFalse(tracker.isHolding(peerA, 140_000L))

        // 4. Bluetooth turning OFF clears all active hold state immediately
        tracker.onBondState(peerA, BluetoothDevice.BOND_BONDING, 200_000L)
        tracker.onKeyMissingOrPairingRequest(peerB, 200_000L)
        assertTrue(tracker.isHolding(peerA, 201_000L))
        assertTrue(tracker.isHolding(peerB, 201_000L))
        tracker.clear()
        assertFalse(tracker.isHolding(peerA, 201_000L))
        assertFalse(tracker.isHolding(peerB, 201_000L))
        assertFalse(tracker.isHolding(null, 201_000L))
    }

    @Test
    fun systemDiscoverableLease_invalidatesEarlyForWatcherWithoutDisturbingShellReservation() = runTest {
        var nowMs = 1_000L
        val reservation = DiscoverabilityReservation()
        val lease = SystemDiscoverableLease(reservation, backgroundScope) { nowMs }
        val policy = ReconnectDiscoverabilityPolicy(allowSecondAclWindow = true)
        val logs = mutableListOf<String>()

        // Open first ACL system window (120s)
        assertTrue(reservation.acquire())
        assertTrue(
            policy.shouldAttempt(
                enabled = true,
                networkKey = null,
                servicesReady = false,
                sessionStarted = false,
                now = nowMs,
                aclPreparationKey = "bt:9C:DF:03:7F:1D:2B",
                aclObservedAt = nowMs,
            ),
        )
        val timerJob = lease.start(120)
        assertEquals(DiscoverabilityReservation.Phase.STARTED, reservation.phase)
        assertTrue(policy.discoverableWindowOpen())

        // Watcher waits on system window; early invalidation at +3s exits immediately instead of waiting 120s
        val waitJob = async {
            awaitSystemWindow(seconds = 120, timerJob = timerJob, keepOpen = { true })
        }
        advanceTimeBy(3_000L)
        nowMs = 4_000L
        assertFalse(waitJob.isCompleted)

        assertTrue(lease.invalidate("scanMode=CONNECTABLE(21)", logs::add))
        runCurrent()
        assertEquals(DiscoverabilityReservation.Phase.IDLE, reservation.phase)
        assertEquals(4_000L, reservation.lastWindowClosedAt)
        assertTrue("watcher must exit immediately on system window invalidation", waitJob.isCompleted)
        waitJob.await()

        // Watcher closes policy window and can promptly accept a subsequent ACL edge
        policy.noteWindowClosed()
        assertFalse(policy.discoverableWindowOpen())
        assertTrue(
            policy.shouldAttempt(
                enabled = true,
                networkKey = null,
                servicesReady = false,
                sessionStarted = false,
                now = 20_000L,
                leaseOpen = false,
                aclPreparationKey = "bt:9C:DF:03:7F:1D:2B",
                aclObservedAt = 20_000L,
                leaseClosedAt = reservation.lastWindowClosedAt,
            ),
        )

        // Active Shell reservation (no systemWindowJob) must NOT be disturbed by system invalidation
        assertTrue(reservation.acquire())
        reservation.start()
        assertFalse(lease.invalidate("bt-scan-mode-changed", logs::add))
        assertEquals(DiscoverabilityReservation.Phase.STARTED, reservation.phase)
        reservation.release(21_000L)
        assertEquals(DiscoverabilityReservation.Phase.IDLE, reservation.phase)
    }

    @Test
    fun bmwCaffProbe_offlineResetOnBondLossRestartsFreshInboundGraceAfterRepair() {
        val peer = "9C:DF:03:7F:1D:2B"

        // ID8.5 (3s inbound grace): online for 2.5s -> bond lost (offline poll) -> re-bonded at t=10s -> must wait full 3s
        val id85Probe = BmwCaffProbe(attempt = 1L, inboundGraceMs = BmwCaffProbe.NORMAL_GRACE_MS)
        assertEquals(BmwCaffProbe.Decision.WAIT, id85Probe.poll(peer, now = 1_000L, ctrlReady = false))
        assertEquals(BmwCaffProbe.Decision.WAIT, id85Probe.poll(peer, now = 3_500L, ctrlReady = false))
        // Bond lost: reset probe offline without burning attempted/finished
        assertEquals(BmwCaffProbe.Decision.WAIT, id85Probe.poll(null, now = 4_000L, ctrlReady = false))
        assertFalse(id85Probe.attempted)
        assertFalse(id85Probe.finished)
        // Re-bonded same peer at t=10_000: must NOT dial immediately or at +2_999ms
        assertEquals(BmwCaffProbe.Decision.WAIT, id85Probe.poll(peer, now = 10_000L, ctrlReady = false))
        assertEquals(BmwCaffProbe.Decision.WAIT, id85Probe.poll(peer, now = 12_999L, ctrlReady = false))
        assertEquals(BmwCaffProbe.Decision.DIAL, id85Probe.poll(peer, now = 13_000L, ctrlReady = false))
        assertTrue(id85Probe.attempted)
        // Single-dial-per-attempt limit preserved
        assertEquals(BmwCaffProbe.Decision.WAIT, id85Probe.poll(peer, now = 20_000L, ctrlReady = false))

        // Compatibility mode (8s inbound grace)
        val compatProbe = BmwCaffProbe(attempt = 2L, inboundGraceMs = 8_000L)
        assertEquals(BmwCaffProbe.Decision.WAIT, compatProbe.poll(peer, now = 1_000L, ctrlReady = false))
        assertEquals(BmwCaffProbe.Decision.WAIT, compatProbe.poll(null, now = 6_000L, ctrlReady = false))
        assertEquals(BmwCaffProbe.Decision.WAIT, compatProbe.poll(peer, now = 10_000L, ctrlReady = false))
        assertEquals(BmwCaffProbe.Decision.WAIT, compatProbe.poll(peer, now = 17_999L, ctrlReady = false))
        assertEquals(BmwCaffProbe.Decision.DIAL, compatProbe.poll(peer, now = 18_000L, ctrlReady = false))
    }

    @Test
    fun formatters_renderExpectedReadableLabelsWithoutSensitiveKeys() {
        assertEquals("BONDED", BluetoothBondEventPolicy.formatBondState(BluetoothDevice.BOND_BONDED))
        assertEquals("BONDING", BluetoothBondEventPolicy.formatBondState(BluetoothDevice.BOND_BONDING))
        assertEquals("NONE", BluetoothBondEventPolicy.formatBondState(BluetoothDevice.BOND_NONE))
        assertEquals("ON", BluetoothBondEventPolicy.formatAdapterState(BluetoothAdapter.STATE_ON))
        assertEquals("OFF", BluetoothBondEventPolicy.formatAdapterState(BluetoothAdapter.STATE_OFF))
        assertEquals("DISCOVERABLE(23)", BluetoothBondEventPolicy.formatScanMode(BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE))
        assertEquals("CONNECTABLE(21)", BluetoothBondEventPolicy.formatScanMode(BluetoothAdapter.SCAN_MODE_CONNECTABLE))
    }

    @Test
    fun restoreAttempt_releasesUnsubmittedManualOnBondLossAndAllowsSameTriggerFallbackSubmissions() {
        val peer = "9C:DF:03:7F:1D:2B"
        val manual = CarHotspotReconnect.RestoreAttempt(null)
        assertFalse(manual.isManualClaimed)

        // Step 1: Claimed when initially bonded, then bond drops during 2s wait before submit -> release succeeds
        val first = manual.candidate(peer, 1_000L)
        assertNotNull(first)
        assertTrue(manual.isManualClaimed)
        assertNull(manual.candidate(peer, 1_500L))
        assertTrue(manual.releaseUnsubmittedManual(first!!))
        assertFalse(manual.isManualClaimed)
        // Released stale trigger cannot submit later
        assertFalse(manual.submit(first, 2_000L) { error("stale trigger must not run") })

        // Step 2: Bond restored -> fresh candidate claimed; stale first trigger cannot release second
        val second = manual.candidate(peer, 5_000L)
        assertNotNull(second)
        assertTrue(manual.isManualClaimed)
        assertFalse(manual.releaseUnsubmittedManual(first))
        assertTrue(manual.isManualClaimed)

        // Step 2b: Synchronous exception on first submit rolls back submitted state
        try {
            manual.submit(second!!, 5_100L) { throw IllegalStateException("transient") }
        } catch (_: IllegalStateException) {
        }
        assertTrue(manual.isManualClaimed)

        // Step 3: WifiApRetry.Admission(recheck = true) performs initial 5GHz AP + fallback submissions on the SAME trigger
        var submittedCount = 0
        val admission = WifiApRetry.Admission(current = { true }, recheck = true) { request ->
            manual.submit(second!!, 5_500L, request)
        }
        assertTrue(admission.submit { submittedCount++ })
        assertTrue(admission.submit { submittedCount++ })
        assertTrue(admission.submit { submittedCount++ })
        assertEquals(3, submittedCount)

        // Step 4: Once submitted, release MUST be refused and no new candidate can be claimed
        assertFalse(manual.releaseUnsubmittedManual(second!!))
        assertTrue(manual.isManualClaimed)
        assertNull(manual.candidate(peer, 6_000L))
    }

    @Test
    fun oppoQuickConnect_logsUsvcFallbackReasonOnProbeAndShellChange() = runTest {
        var backup = ""
        val logs = mutableListOf<String>()
        val guard = OppoQuickConnectGuard(
            exec = { cmd, _ ->
                if ("GET_secure" in cmd && "PUT_secure" !in cmd) {
                    ExecResult(code = 0, out = "oplus_app_secure/key_settings_strengthen_service_oaf=1\n", err = "")
                } else {
                    ExecResult(code = 0, out = "changed:0\n", err = "")
                }
            },
            userServiceGet = { _, _ -> "err provider_null" },
            userServicePut = { _, _, _ -> "err security_denied" },
            shizukuReady = { true },
            debugLogEnabled = { false },
            readBackup = { backup },
            writeBackup = { backup = it; true },
            worker = backgroundScope,
        )

        val changed = guard.suspendIfEnabled(attempt = 7L, enabled = true, log = logs::add)
        assertEquals(1, changed)
        assertTrue(
            "expected probe fallback log, got: $logs",
            logs.any { "国行开关=oplus_app_secure/key_settings_strengthen_service_oaf=1" in it && "channel=shell" in it && "usvc_fallback=[oplus_app_secure:err provider_null" in it },
        )
        assertTrue(
            "expected suspend channel+fallback log, got: $logs",
            logs.any { "已确认暂停 1/1 项" in it && "channel=shell" in it && "usvc_fallback=[put:err security_denied]" in it },
        )
    }

    @Test
    fun oppoQuickConnect_logsUsvcFallbackWhenDomesticMissesAndFallsBackWithoutDebug() = runTest {
        var backup = ""
        val logs = mutableListOf<String>()
        val guard = OppoQuickConnectGuard(
            exec = { cmd, _ ->
                if ("GET_secure" in cmd) {
                    ExecResult(code = 0, out = "miss:oplus_app_secure:null\n", err = "")
                } else {
                    ExecResult(code = 1, out = "", err = "denied")
                }
            },
            userServiceGet = { _, _ -> "err provider_null" },
            shizukuReady = { true },
            debugLogEnabled = { false },
            readBackup = { backup },
            writeBackup = { backup = it; true },
            worker = backgroundScope,
        )

        val changed = guard.suspendIfEnabled(attempt = 8L, enabled = true, log = logs::add)
        assertEquals(0, changed)
        assertTrue(
            "expected overseas fallback usvc_fallback log without debug, got: $logs",
            logs.any { "国行开关未命中" in it && "channel=shell" in it && "usvc_fallback=[oplus_app_secure:err provider_null" in it },
        )
    }
}
