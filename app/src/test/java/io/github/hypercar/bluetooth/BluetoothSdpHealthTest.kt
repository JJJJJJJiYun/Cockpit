package io.github.hypercar.bluetooth

import io.github.hypercar.iap2.BmwCaffProbe
import io.github.hypercar.iap2.RfcommConnections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class BluetoothSdpHealthTest {

    @Test
    fun stalePolicy_blocksWhenNotRunningOrSessionActiveEvenIfForced() {
        val notRunning = BluetoothSdpRefreshPolicy.evaluate(
            running = false,
            hasBlockingSessionState = false,
            lastFreshAtElapsedMs = 1_000L,
            lastRefreshAtElapsedMs = 0L,
            nowElapsedMs = 10L * 3_600_000L,
            force = true,
        )
        assertFalse(notRunning.shouldRefresh)
        assertEquals(BluetoothSdpRefreshResult.REJECTED_NOT_RUNNING, notRunning.result)

        val activeSession = BluetoothSdpRefreshPolicy.evaluate(
            running = true,
            hasBlockingSessionState = true,
            lastFreshAtElapsedMs = 1_000L,
            lastRefreshAtElapsedMs = 0L,
            nowElapsedMs = 10L * 3_600_000L,
            force = true,
        )
        assertFalse(activeSession.shouldRefresh)
        assertEquals(BluetoothSdpRefreshResult.REJECTED_ACTIVE_SESSION, activeSession.result)
    }

    @Test
    fun stalePolicy_skipsDaytimeShortTripsAndTriggersAfterTwoHours() {
        val twoHours = BluetoothSdpRefreshPolicy.STALE_LISTENER_AGE_MS
        val freshDaytime = BluetoothSdpRefreshPolicy.evaluate(
            running = true,
            hasBlockingSessionState = false,
            lastFreshAtElapsedMs = 10_000L,
            lastRefreshAtElapsedMs = 0L,
            nowElapsedMs = 10_000L + twoHours - 1L,
        )
        assertFalse(freshDaytime.shouldRefresh)
        assertEquals(BluetoothSdpRefreshResult.REJECTED_STILL_FRESH, freshDaytime.result)

        val overnightStale = BluetoothSdpRefreshPolicy.evaluate(
            running = true,
            hasBlockingSessionState = false,
            lastFreshAtElapsedMs = 10_000L,
            lastRefreshAtElapsedMs = 0L,
            nowElapsedMs = 10_000L + twoHours,
        )
        assertTrue(overnightStale.shouldRefresh)
        assertEquals(BluetoothSdpRefreshResult.INITIATED, overnightStale.result)
        assertEquals(twoHours, overnightStale.ageMs)
    }

    @Test
    fun stalePolicy_requiresFreshBaselineUnlessForcedAndEnforcesCooldown() {
        val noBaseline = BluetoothSdpRefreshPolicy.evaluate(
            running = true,
            hasBlockingSessionState = false,
            lastFreshAtElapsedMs = 0L,
            lastRefreshAtElapsedMs = 0L,
            nowElapsedMs = 500_000L,
            force = false,
        )
        assertFalse(noBaseline.shouldRefresh)
        assertEquals(BluetoothSdpRefreshResult.REJECTED_NO_BASELINE, noBaseline.result)

        val forcedNoBaseline = BluetoothSdpRefreshPolicy.evaluate(
            running = true,
            hasBlockingSessionState = false,
            lastFreshAtElapsedMs = 0L,
            lastRefreshAtElapsedMs = 0L,
            nowElapsedMs = 500_000L,
            force = true,
        )
        assertTrue(forcedNoBaseline.shouldRefresh)
        assertEquals(BluetoothSdpRefreshResult.INITIATED, forcedNoBaseline.result)

        val inCooldown = BluetoothSdpRefreshPolicy.evaluate(
            running = true,
            hasBlockingSessionState = false,
            lastFreshAtElapsedMs = 1_000L,
            lastRefreshAtElapsedMs = 500_000L,
            nowElapsedMs = 500_000L + BluetoothSdpRefreshPolicy.EMERGENCY_REFRESH_COOLDOWN_MS - 1L,
            cooldownMs = BluetoothSdpRefreshPolicy.EMERGENCY_REFRESH_COOLDOWN_MS,
            force = true,
        )
        assertFalse(inCooldown.shouldRefresh)
        assertEquals(BluetoothSdpRefreshResult.REJECTED_COOLDOWN, inCooldown.result)

        val afterCooldown = BluetoothSdpRefreshPolicy.evaluate(
            running = true,
            hasBlockingSessionState = false,
            lastFreshAtElapsedMs = 1_000L,
            lastRefreshAtElapsedMs = 500_000L,
            nowElapsedMs = 500_000L + BluetoothSdpRefreshPolicy.EMERGENCY_REFRESH_COOLDOWN_MS,
            cooldownMs = BluetoothSdpRefreshPolicy.EMERGENCY_REFRESH_COOLDOWN_MS,
            force = true,
        )
        assertTrue(afterCooldown.shouldRefresh)
    }

    @Test
    fun bmwProbeStates_waitingAndFinishedAllowRefreshWhileDialInFlightBlocks() {
        val probe = BmwCaffProbe(attempt = 1L, inboundGraceMs = 3_000L)
        // 1. Waiting state (offline / insufficient online time) -> MUST NOT block SDP self-heal
        assertEquals(BmwCaffProbe.Decision.WAIT, probe.poll(null, 1_000L, ctrlReady = false))
        assertFalse(BluetoothSdpRefreshPolicy.isBmwProbeInFlight(probe.attempted, probe.finished))

        assertEquals(BmwCaffProbe.Decision.WAIT, probe.poll("9C:DF:03:7F:1D:2B", 2_000L, ctrlReady = false))
        assertFalse(BluetoothSdpRefreshPolicy.isBmwProbeInFlight(probe.attempted, probe.finished))

        // 1b. ENTER_CTRL_GRACE (ctrl ready waiting grace) -> STILL NOT in flight, MUST allow SDP refresh
        assertEquals(BmwCaffProbe.Decision.ENTER_CTRL_GRACE, probe.poll("9C:DF:03:7F:1D:2B", 2_500L, ctrlReady = true))
        assertFalse(BluetoothSdpRefreshPolicy.isBmwProbeInFlight(probe.attempted, probe.finished))

        // 2. Actively entering DIAL (SDP fetch / RFCOMM dial in flight) -> MUST block SDP refresh
        assertEquals(BmwCaffProbe.Decision.DIAL, probe.poll("9C:DF:03:7F:1D:2B", 18_000L, ctrlReady = true))
        assertTrue(BluetoothSdpRefreshPolicy.isBmwProbeInFlight(probe.attempted, probe.finished))

        // 3. Finished / cancelled -> MUST NOT block subsequent refreshes
        probe.cancel()
        assertFalse(BluetoothSdpRefreshPolicy.isBmwProbeInFlight(probe.attempted, probe.finished))
    }

    @Test
    fun rfcommAwaitingHandshake_blocksRefreshUntilRetiredOrAdmittedAndCleared() {
        val rfcomm = RfcommConnections<java.io.Closeable>()
        assertFalse(rfcomm.hasActiveOrAwaiting())

        // Accepted socket registered before sessionOwner/admit is set -> MUST block refresh
        val transport = rfcomm.register(java.io.Closeable {})
        assertTrue(rfcomm.hasActiveOrAwaiting())

        // Admitted to active session -> STILL blocks refresh
        rfcomm.admit(transport)
        assertTrue(rfcomm.hasActiveOrAwaiting())

        // Session forgotten -> allows refresh again
        rfcomm.forget(transport)
        assertFalse(rfcomm.hasActiveOrAwaiting())

        // Rejected/cancelled awaiting socket removes itself on finish
        val rejected = rfcomm.register(java.io.Closeable {})
        assertTrue(rfcomm.hasActiveOrAwaiting())
        rejected.finish()
        assertFalse(rfcomm.hasActiveOrAwaiting())
    }

    @Test
    fun rfcommRunIfIdle_atomicallyExcludesConcurrentRegisterDuringGenerationBump() {
        val rfcomm = RfcommConnections<java.io.Closeable>()
        val generation = AtomicInteger(1)
        val enteredIdleSection = CountDownLatch(1)
        val releaseIdleSection = CountDownLatch(1)
        val registerFinished = CountDownLatch(1)
        val observedGenAfterRegister = AtomicInteger(-1)

        val refreshThread = Thread {
            val bumped = rfcomm.runIfIdle {
                enteredIdleSection.countDown()
                releaseIdleSection.await(2, TimeUnit.SECONDS)
                generation.incrementAndGet()
            }
            assertEquals(2, bumped)
        }
        refreshThread.start()
        assertTrue(enteredIdleSection.await(2, TimeUnit.SECONDS))

        // Concurrent inbound accept tries to rfcomm.register() while refresh holds the RFCOMM lock
        val acceptThread = Thread {
            val transport = rfcomm.register(java.io.Closeable {})
            observedGenAfterRegister.set(generation.get())
            transport.finish()
            registerFinished.countDown()
        }
        acceptThread.start()

        // Register MUST block until runIfIdle finishes bumping generation
        assertFalse(registerFinished.await(80, TimeUnit.MILLISECONDS))
        releaseIdleSection.countDown()
        refreshThread.join(2_000)
        acceptThread.join(2_000)
        assertTrue(registerFinished.await(2, TimeUnit.SECONDS))
        assertEquals(2, observedGenAfterRegister.get())

        // Conversely, once a socket is registered in awaitingHandshake, runIfIdle MUST return null
        val held = rfcomm.register(java.io.Closeable {})
        assertEquals(null, rfcomm.runIfIdle { generation.incrementAndGet() })
        assertEquals(2, generation.get())
        held.finish()
    }

    @Test
    fun twoPhaseRefresh_handlesConcurrentStopDuplicateRefreshAndCallerGuardChange() {
        val lock = Any()
        var running = true
        var generation = 1L
        var workerActive = true
        val launchedGenerations = AtomicInteger(0)

        val enteredSettle = CountDownLatch(1)
        val allowFinishSettle = CountDownLatch(1)
        val firstResult = AtomicReference<BluetoothSdpRefreshResult>()
        val secondResult = AtomicReference<BluetoothSdpRefreshResult>()

        fun runRefresh(stillValid: () -> Boolean, settleHook: (() -> Unit)? = null): BluetoothSdpRefreshResult =
            BluetoothSdpRefreshPolicy.executeTwoPhaseRefresh(
                reserve = {
                    synchronized(lock) {
                        if (!running) return@synchronized BluetoothSdpRefreshResult.REJECTED_NOT_RUNNING to null
                        if (!stillValid()) return@synchronized BluetoothSdpRefreshResult.REJECTED_GUARD to null
                        if (!workerActive) return@synchronized BluetoothSdpRefreshResult.REJECTED_ACTIVE_SESSION to null
                        generation += 1L
                        workerActive = false
                        BluetoothSdpRefreshResult.INITIATED to generation
                    }
                },
                closeAndSettle = { settleHook?.invoke() },
                relaunch = { targetGen ->
                    synchronized(lock) {
                        if (!running || generation != targetGen) {
                            return@synchronized BluetoothSdpRefreshResult.ABORTED_LIFECYCLE
                        }
                        workerActive = true
                        launchedGenerations.incrementAndGet()
                        if (!stillValid()) BluetoothSdpRefreshResult.REJECTED_GUARD
                        else BluetoothSdpRefreshResult.INITIATED
                    }
                },
            )

        // 1. Concurrent duplicate refresh + concurrent stop() during settle window
        val t1 = Thread {
            firstResult.set(runRefresh(stillValid = { true }) {
                enteredSettle.countDown()
                allowFinishSettle.await(2, TimeUnit.SECONDS)
            })
        }
        t1.start()
        assertTrue(enteredSettle.await(2, TimeUnit.SECONDS))

        // Duplicate refresh while first is in settle window must be rejected immediately
        secondResult.set(runRefresh(stillValid = { true }))
        assertEquals(BluetoothSdpRefreshResult.REJECTED_ACTIVE_SESSION, secondResult.get())

        // stop() arrives during settle window -> first refresh MUST abort cleanly without relaunching
        synchronized(lock) {
            running = false
            generation += 1L
        }
        allowFinishSettle.countDown()
        t1.join(2_000)
        assertEquals(BluetoothSdpRefreshResult.ABORTED_LIFECYCLE, firstResult.get())
        assertEquals(0, launchedGenerations.get())
        assertFalse(workerActive)

        // 2. Caller guard invalidates mid-settle while listener stays running -> listener MUST NOT stay headless
        synchronized(lock) {
            running = true
            workerActive = true
        }
        var guardValid = true
        val guardResult = runRefresh(stillValid = { guardValid }) {
            guardValid = false
        }
        assertEquals(BluetoothSdpRefreshResult.REJECTED_GUARD, guardResult)
        assertEquals(1, launchedGenerations.get())
        assertTrue(workerActive)
    }

    @Test
    fun wifiHandoffPolicy_blocksLiveInviteOrCredentialsButAllowsProactiveWifiWait() {
        // Proactive CAR-WIFI-RESUME pre-bound saved 5GHz with 0 ctrl invite & 0 announced credentials -> allow self-heal
        assertFalse(
            BluetoothSdpRefreshPolicy.hasLiveWifiOrAirPlayHandoff(
                streaming = false,
                hasAirPlayTransport = false,
                hasCtrlInvite = false,
                hasRoundAnnouncedHotspot = false,
            ),
        )
        // Live Wi-Fi ctrl invite -> MUST block refresh
        assertTrue(
            BluetoothSdpRefreshPolicy.hasLiveWifiOrAirPlayHandoff(
                streaming = false,
                hasAirPlayTransport = false,
                hasCtrlInvite = true,
                hasRoundAnnouncedHotspot = false,
            ),
        )
        // Live round announced Wi-Fi credentials -> MUST block refresh
        assertTrue(
            BluetoothSdpRefreshPolicy.hasLiveWifiOrAirPlayHandoff(
                streaming = false,
                hasAirPlayTransport = false,
                hasCtrlInvite = false,
                hasRoundAnnouncedHotspot = true,
            ),
        )
        // Active AirPlay transport -> MUST block refresh
        assertTrue(
            BluetoothSdpRefreshPolicy.hasLiveWifiOrAirPlayHandoff(
                streaming = false,
                hasAirPlayTransport = true,
                hasCtrlInvite = false,
                hasRoundAnnouncedHotspot = false,
            ),
        )
    }

    @Test
    fun bounceDetector_detectsStormDoesNotBurnCooldownOnRejectedRefreshAndEnforcesCooldownAfterInit() {
        val detector = BluetoothAclBounceDetector()
        val peer = "9c:df:03:7f:1d:2b"

        // Bounce #1: 296ms
        detector.onAclConnected(peer, 10_000L)
        val first = detector.onAclDisconnected(peer, 10_296L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertFalse(first.detected)
        assertEquals(1, first.count)

        // Duplicate disconnect without connect must NOT double-count
        val dup = detector.onAclDisconnected(peer, 10_350L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertFalse(dup.detected)

        // Bounce #2: 511ms (uppercase peer tests case-insensitivity)
        detector.onAclConnected("9C:DF:03:7F:1D:2B", 11_596L)
        val second = detector.onAclDisconnected(peer, 12_107L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertFalse(second.detected)
        assertEquals(2, second.count)

        // Bounce #3: 247ms -> triggers alert + eligible for auto SDP refresh
        detector.onAclConnected(peer, 13_141L)
        val third = detector.onAclDisconnected(peer, 13_388L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertTrue(third.detected)
        assertTrue(third.shouldAutoRefreshSdp)
        assertEquals(3, third.count)
        assertEquals("9C:DF:03:7F:1D:2B", third.peer)

        // Suppose refresh #3 was temporarily rejected (did NOT call markAutoRefreshInitiated) ->
        // Bounce #4 STILL gets an opportunity to auto-refresh!
        detector.onAclConnected(peer, 15_000L)
        val fourthRetry = detector.onAclDisconnected(peer, 15_300L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertTrue(fourthRetry.detected)
        assertTrue(fourthRetry.shouldAutoRefreshSdp)

        // Once auto-refresh actually initiates, cooldown is burned for 30s
        detector.markAutoRefreshInitiated(15_310L)
        detector.onAclConnected(peer, 18_640L)
        val fifthInCooldown = detector.onAclDisconnected(peer, 18_946L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertTrue(fifthInCooldown.detected)
        assertFalse(fifthInCooldown.shouldAutoRefreshSdp)
    }

    @Test
    fun bounceDetector_enforcesExact2sAnd20sBoundariesAndPreservesFirstConnectedTimestamp() {
        val detector = BluetoothAclBounceDetector()
        val peer = "9C:DF:03:7F:1D:2B"

        // Duplicate ACL_CONNECTED must preserve original 1_000L timestamp so 1_000 -> 4_000 is treated as 3s long link
        detector.onAclConnected(peer, 1_000L)
        detector.onAclConnected(peer, 3_500L)
        val longWithDupConnect = detector.onAclDisconnected(peer, 4_000L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertFalse(longWithDupConnect.detected)
        assertEquals(0, longWithDupConnect.count)

        // Exact 2001ms duration (> 2000ms) -> ignored
        detector.onAclConnected(peer, 10_000L)
        val over2s = detector.onAclDisconnected(peer, 12_001L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertFalse(over2s.detected)
        assertEquals(0, over2s.count)

        // Exact 2000ms duration -> counted (#1 at t=22_000)
        detector.onAclConnected(peer, 20_000L)
        val exact2s = detector.onAclDisconnected(peer, 22_000L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertFalse(exact2s.detected)
        assertEquals(1, exact2s.count)

        // Drop #2 at t=30_000
        detector.onAclConnected(peer, 29_500L)
        detector.onAclDisconnected(peer, 30_000L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)

        // Drop #3 at t=42_001 (20_001ms after #1 at 22_000 -> #1 expires, only #2 and #3 remain => count=2)
        detector.onAclConnected(peer, 41_500L)
        val justOutside20s = detector.onAclDisconnected(peer, 42_001L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertFalse(justOutside20s.detected)
        assertEquals(2, justOutside20s.count)

        // Drop #4 at t=50_000 (exact 20_000ms after #2 at 30_000 -> #2 still in window => count=3 -> triggers!)
        detector.onAclConnected(peer, 49_500L)
        val exactInside20s = detector.onAclDisconnected(peer, 50_000L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertTrue(exactInside20s.detected)
        assertEquals(3, exactInside20s.count)
    }

    @Test
    fun bounceDetector_ignoresEarlyIap2AndAirPlayAndIsolatesDifferentPeers() {
        val detector = BluetoothAclBounceDetector()
        val peer = "9C:DF:03:7F:1D:2B"

        detector.onAclConnected(peer, 10_000L)
        detector.onAclDisconnected(peer, 10_300L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        detector.onAclConnected(peer, 11_000L)
        detector.onAclDisconnected(peer, 11_400L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)

        // Early iAP2 accepted clears prior window
        detector.onIap2Accepted()
        detector.onAclConnected(peer, 12_000L)
        val afterIap2 = detector.onAclDisconnected(peer, 12_300L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = false)
        assertFalse(afterIap2.detected)
        assertEquals(1, afterIap2.count)

        // AirPlay/streaming active never triggers and clears window
        detector.onAclConnected(peer, 13_000L)
        val duringAirPlay = detector.onAclDisconnected(peer, 13_500L, hasAcceptedIap2ThisRound = false, hasAirPlayOrStreaming = true)
        assertFalse(duringAirPlay.detected)
        assertEquals(0, duringAirPlay.count)

        // Peer isolation
        detector.onAclConnected("AA:BB:CC:DD:EE:01", 20_000L)
        detector.onAclDisconnected("AA:BB:CC:DD:EE:01", 20_300L, false, false)
        detector.onAclConnected("AA:BB:CC:DD:EE:02", 21_000L)
        detector.onAclDisconnected("AA:BB:CC:DD:EE:02", 21_300L, false, false)
        detector.onAclConnected("AA:BB:CC:DD:EE:01", 22_000L)
        val secondOnPeer1 = detector.onAclDisconnected("AA:BB:CC:DD:EE:01", 22_300L, false, false)
        assertFalse(secondOnPeer1.detected)
        assertEquals(2, secondOnPeer1.count)
    }

    @Test
    fun manualRefreshAlertIdentity_rejectsSameAttemptPeerReplacementOrDismissal() {
        // Exact match (case-insensitive peer)
        assertTrue(
            BluetoothSdpRefreshPolicy.matchesExpectedBounceAlert(
                expectedAttempt = 5L,
                expectedPeer = "9C:DF:03:7F:1D:2B",
                currentAttempt = 5L,
                currentAlertAttempt = 5L,
                currentAlertPeer = "9c:df:03:7f:1d:2b",
            ),
        )
        // Same attempt, but alert was replaced by a different car -> MUST reject
        assertFalse(
            BluetoothSdpRefreshPolicy.matchesExpectedBounceAlert(
                expectedAttempt = 5L,
                expectedPeer = "9C:DF:03:7F:1D:2B",
                currentAttempt = 5L,
                currentAlertAttempt = 5L,
                currentAlertPeer = "AA:BB:CC:DD:EE:FF",
            ),
        )
        // Same attempt, alert already cleared/dismissed -> MUST reject
        assertFalse(
            BluetoothSdpRefreshPolicy.matchesExpectedBounceAlert(
                expectedAttempt = 5L,
                expectedPeer = "9C:DF:03:7F:1D:2B",
                currentAttempt = 5L,
                currentAlertAttempt = null,
                currentAlertPeer = null,
            ),
        )
        // Attempt changed -> MUST reject
        assertFalse(
            BluetoothSdpRefreshPolicy.matchesExpectedBounceAlert(
                expectedAttempt = 5L,
                expectedPeer = "9C:DF:03:7F:1D:2B",
                currentAttempt = 6L,
                currentAlertAttempt = 5L,
                currentAlertPeer = "9C:DF:03:7F:1D:2B",
            ),
        )
    }
}
