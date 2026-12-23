package io.github.cockpit.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WifiApRetryTest {
    @Test fun expiredLeaseGetsOneUninterruptedRequestWithinRemainingTime() = runTest {
        val ap = "02:11:22:33:44:55"
        for (source in listOf("iap2_ap", "scan", "full_scan")) {
            val deadline = testScheduler.currentTime + 55_000
            var calls = 0
            WifiApRetry.join<String>(WifiApHint(ap, 5785, if (source == "full_scan") 31.0 else 1.0),
                60_000, { true }, { false }, protocolFrequency = 5785,
                now = { testScheduler.currentTime }, singleSubmission = true, deadlineMillis = deadline,
                advertisedBssid = ap.takeIf { source == "iap2_ap" }) { target, budget ->
                calls++
                assertEquals(source, target.source)
                assertNull(budget.hintCheckMillis)
                assertFalse(budget.watchHintFailure)
                assertEquals(55_000L, budget.associationWaitMs)
                assertEquals(deadline, budget.deadlineMillis)
                null
            }
            assertEquals(1, calls)
        }
    }

    @Test fun singleRecoveryPreservesFreshSameNameApEvidence() = runTest {
        val ap = "02:11:22:33:44:55"
        val hint = requireNotNull(WifiApHint.fromScan(
            "02:11:22:33:44:66 5785 -42 1.0 Car  [WPA2]\n$ap 5785 -55 1.0 Car  [WPA2]",
            "Car", null, ap))
        assertTrue(hint.fromMemory)
        val result = WifiApRetry.join(hint, 60_000, { true }, { false }, protocolFrequency = 5785,
            now = { testScheduler.currentTime }, deadlineMillis = 60_000, singleSubmission = true,
            mayStartRequest = { delay(500); true }) { target, budget ->
            assertEquals(59_500L, budget.associationWaitMs)
            target.bssid
        }
        assertEquals(ap, result)
    }

    @Test fun nonBmwRecoveryCannotSubmitAfterSlowAdmission() = runTest {
        val result = WifiApRetry.join<String>(null, 60_000, { true }, { false },
            now = { testScheduler.currentTime }, deadlineMillis = 100L, singleSubmission = true,
            mayStartRequest = { delay(101); true }) { _, _ -> error("late request") }
        assertNull(result)
        assertEquals(100L, testScheduler.currentTime)
    }

    @Test fun volkswagenMatchingChannelLeavesTimeForAnUnrestrictedRetry() = runTest {
        val hint = WifiApHint(history.bssid, 5765, 26.738)
        val now = { testScheduler.currentTime }
        val requests = mutableListOf<WifiApRetry.Target>()
        val result = WifiApRetry.join(hint, 60_000, { true }, { false }, protocolFrequency = 5765, now = now) { target, budget ->
            requests += target
            assertEquals(60_000L, budget.deadlineMillis)
            assertTrue(budget.guardedFullScan)
            if (requests.size == 1) {
                assertEquals(hint.bssid, target.bssid)
                assertEquals(5765, target.frequency)
                assertEquals(VerifiedWifiWait.CallbackWait.HINT_EXPIRED,
                    VerifiedWifiWait.awaitCallback(budget.associationWaitMs, now, { true },
                        poll = { delay(it); false }, hintCheckMillis = budget.hintCheckMillis, keepHint = { false }))
                null
            } else {
                assertNull(target.bssid)
                assertNull(target.frequency)
                assertEquals(48_000L, budget.associationWaitMs)
                "joined"
            }
        }
        assertEquals("joined", result)
        assertEquals(2, requests.size)
    }

    @Test fun guardedFullScanStopsIfTheTargetStartsAssociatingOrTheProbeTimesOut() = runTest {
        for (timeout in listOf(false, true)) {
            var calls = 0
            val result = WifiApRetry.join<String>(history, 60_000, { true }, { false },
                protocolFrequency = history.frequency, now = { testScheduler.currentTime },
                associationInProgress = {
                    if (timeout) delay(1_000)
                    true
                }) { _, _ ->
                calls++
                null
            }
            assertNull(result)
            assertEquals(1, calls)
        }
    }
    @Test fun missingApRepeatsTheFullScanOnceWithinTheOriginalJoinDeadline() = runTest {
        for (channel in listOf(null, 5785)) {
            val failure = WifiApRetry.FallbackDecision()
            val requests = mutableListOf<WifiApRetry.Target>()
            val waits = mutableListOf<Long>()
            val start = testScheduler.currentTime
            WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = channel,
                preferSuccessfulAp = true, fullScanFailure = failure, now = { testScheduler.currentTime }) { target, budget ->
                requests += target
                waits += budget.associationWaitMs
                assertEquals(start + 60_000, budget.deadlineMillis)
                if (target.frequency != null) delay(4_000)
                else if (!budget.repeatedFullScan) {
                    delay(35_000)
                    failure.detachedUnavailable()
                    launch { delay(300); failure.record("ap_not_found") }
                }
                null
            }
            assertEquals(if (channel == null) listOf(null, null) else listOf(channel, null, null), requests.map { it.frequency })
            assertTrue(requests.all { it.bssid == null })
            assertEquals(if (channel == null) 23_000L else 19_000L, waits.last())
        }
    }

    @Test fun fullScanRetryRequiresDetachedRequestExactReasonCurrentOwnerAndIdleSystem() = runTest {
        for (stop in listOf("unknown", "authentication", "user_reject", "association", "no_reason", "live", "superseded", "system", "deadline")) {
            var current = true
            var calls = 0
            val failure = WifiApRetry.FallbackDecision()
            val timeout = if (stop == "deadline") 2_000L else 60_000L
            WifiApRetry.join<String>(null, timeout, { current }, { false }, fullScanFailure = failure,
                associationInProgress = { stop == "system" }, now = { testScheduler.currentTime }) { _, _ ->
                calls++
                if (stop != "live") failure.detachedUnavailable()
                if (stop !in listOf("no_reason", "unknown", "association")) failure.record("ap_not_found")
                if (stop in listOf("unknown", "authentication", "user_reject", "association")) failure.record(stop)
                if (stop == "superseded") launch { delay(500); current = false }
                null
            }
            assertEquals(stop, 1, calls)
        }
    }

    @Test fun definitiveLateFailureBlocksTheFallbackAndCannotBeOverwrittenByAnUnknownReason() {
        val denied = WifiApRetry.FallbackDecision()
        denied.record("authentication")
        denied.record("unknown")
        assertFalse(denied.submit { fail("fallback after authentication failure"); true })
        assertEquals(CarWifiFailure.AUTHENTICATION_FAILED.message, SpecifierJoinFailure.reported(denied.blockedByStage()))
        val accepted = WifiApRetry.FallbackDecision()
        accepted.record("ap_not_found")
        assertTrue(accepted.submit { true })
        accepted.record("authentication")
        assertNull(accepted.blockedByStage())
        assertFalse(accepted.submit { fail("fallback submitted twice"); true })
    }

    @Test fun lateUserRejectionAfterBackoffWinsBeforeFullScanSubmission() {
        val decision = WifiApRetry.FallbackDecision()
        decision.record("ap_not_found")
        decision.detachedUnavailable()
        assertTrue(decision.canRepeatFullScan())
        decision.record("user_reject")
        decision.record("ap_not_found")
        assertFalse(decision.submit(requireMissingAp = true) { fail("submitted after user rejection"); true })
        assertEquals(CarWifiFailure.USER_REJECTED.message, SpecifierJoinFailure.reported(decision.blockedByStage()))
    }

    @Test fun channelChangeWhileFallbackAdmissionSuspendsPreventsTheSecondRequest() = runTest {
        var current = true
        var admissions = 0
        var submits = 0
        WifiApRetry.join<String>(history, 60_000, { current }, { false }, mayStartRequest = {
            admissions++
            if (admissions == 2) {
                delay(100)
                current = false
            }
            true
        }) { _, _ ->
            submits++
            null
        }
        assertEquals(2, admissions)
        assertEquals(1, submits)
    }

    private val history = WifiApHint("3a:f9:f5:c6:8c:3c", 5745, 1.0, fromMemory = true)

    @Test fun currentBluetoothBssidWinsOverAllHintsAndDoesNotRetryAnotherAp() = runTest {
        val requests = mutableListOf<WifiApRetry.Target>()
        val announced = "02:03:04:05:06:07"
        val result = WifiApRetry.join<String>(history, 12_000, { true }, { false }, protocolFrequency = 5785,
            preferSuccessfulAp = true, successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            advertisedBssid = announced, now = { testScheduler.currentTime }) { target, budget ->
            requests += target
            assertEquals(12_000L, budget.associationWaitMs)
            null
        }
        assertNull(result)
        assertEquals(listOf(announced), requests.map { it.bssid })
        assertNull(requests.single().frequency)
        assertTrue(CarWifiApMemory.matchesAdvertised(announced, announced))
        assertFalse(CarWifiApMemory.matchesAdvertised(announced, history.bssid, announced))
        assertFalse(CarWifiApMemory.matchesAdvertised(announced, null))
        assertTrue(CarWifiApMemory.matchesAdvertised(announced, "02:00:00:00:00:00", announced))
    }

    @Test fun verifiedApUsesOneShortDirectedAttemptAndOneUnrestrictedFallback() = runTest {
        val requests = mutableListOf<WifiApRetry.Target>()
        val now = { testScheduler.currentTime }
        val result = WifiApRetry.join(null, 12_000, { true }, { false }, protocolFrequency = 5785,
            now = now, preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785)) { target, budget ->
            requests += target
            assertEquals(12_000L, budget.deadlineMillis)
            if (requests.size == 1) {
                assertEquals(4_000L, budget.hintCheckMillis)
                delay(4_000)
                null
            } else {
                assertEquals(8_000L, budget.associationWaitMs)
                "fallback"
            }
        }
        assertEquals("fallback", result)
        assertEquals(listOf(history.bssid, null), requests.map { it.bssid })
        assertEquals(listOf(5785, null), requests.map { it.frequency })
    }

    @Test fun conflictingOrMissingSuccessfulApDoesNotPinAndStillLeavesAFullScanWindow() = runTest {
        for (record in listOf(CarWifiApMemory.AccessPoint(history.bssid, 5745), null)) {
            val requests = mutableListOf<WifiApRetry.Target>()
            WifiApRetry.join<String>(history, 60_000, { true }, { false }, protocolFrequency = 5785,
                preferSuccessfulAp = true, successfulAp = record) { target, budget ->
                requests += target
                if (requests.size == 1) assertNotNull(budget.hintCheckMillis)
                null
            }
            assertEquals(listOf(null, null), requests.map { it.ap })
            assertEquals(listOf(5785, null), requests.map { it.frequency })
        }
    }

    @Test fun directedAttemptNeverReplacesDeliveredNetworkWhileItWaitsForAddresses() = runTest {
        var associated = false
        var calls = 0
        assertNull(WifiApRetry.join<String>(null, 12_000, { true }, { associated },
            preferSuccessfulAp = true, successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5745)) { target, _ ->
            calls++
            assertEquals(history.bssid, target.bssid)
            associated = true
            null
        })
        assertEquals(1, calls)
    }

    @Test fun scannedApFallbackKeepsObservingThePreviousRequestUntilSubmission() = runTest {
        val failure = WifiApRetry.FallbackDecision()
        var requests = 0
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, protocolFrequency = 5320,
            now = { testScheduler.currentTime }) { target, budget ->
            if (target.source == "iap2") {
                assertTrue(budget.watchHintFailure)
                requests++
                null
            } else {
                assertEquals("scan", target.source)
                assertFalse(budget.watchHintFailure)
                assertTrue(failure.observingFailure())
                failure.record("authentication")
                if (failure.submit { requests++; true }) "scanned AP" else null
            }
        }
        assertNull(result)
        assertEquals(1, requests)
    }

    @Test fun failedCarChannelRequestRetriesTheScannedAp() = runTest {
        val requests = mutableListOf<WifiApRetry.Target>()
        val waits = mutableListOf<Long>()
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, protocolFrequency = 5320,
            now = { testScheduler.currentTime }) { target, budget ->
            requests += target
            waits += budget.associationWaitMs
            if (requests.size == 1) { delay(5_000); null } else "scanned AP"
        }
        assertEquals("scanned AP", result)
        assertEquals(listOf("iap2", "scan"), requests.map { it.source })
        assertEquals(listOf(5320, 5745), requests.map { it.frequency })
        assertEquals(listOf(null, history), requests.map { it.ap })
        assertEquals(listOf(60_000L, 55_000L), waits)
    }

    @Test fun agreeingScanCanPinTheApWithoutRepeatingTheSameChannelRequest() = runTest {
        val requests = mutableListOf<WifiApRetry.Target>()
        WifiApRetry.join<String>(history, 60_000, { true }, { false }, protocolFrequency = history.frequency) { target, _ ->
            requests += target
            null
        }
        assertEquals(listOf("iap2", "full_scan"), requests.map { it.source })
        assertEquals(listOf(history, null), requests.map { it.ap })
    }

    @Test fun unchangedRequestCanReachTheScanFallbackWhenTheCarChannelHasNoProgress() = runTest {
        val now = { testScheduler.currentTime }
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, protocolFrequency = 5320, now = now) { target, budget ->
            if (target.source == "scan") return@join target.frequency
            val callback = VerifiedWifiWait.awaitCallback(budget.associationWaitMs, now, { true },
                poll = { delay(it); false }, hintCheckMillis = budget.hintCheckMillis, keepHint = { false })
            assertEquals(VerifiedWifiWait.CallbackWait.HINT_EXPIRED, callback)
            null
        }
        assertEquals(history.frequency, result)
        assertEquals(12_000L, now())
    }

    @Test fun channelFallbackSharesOneDeadlineAndExhaustedRequestsNeverRestart() = runTest {
        for (firstDuration in listOf(12_000L, 60_000L)) {
            val waits = mutableListOf<Long>()
            val result = WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = 5320,
                now = { testScheduler.currentTime }) { _, budget ->
                waits += budget.associationWaitMs
                if (waits.size == 1) { delay(firstDuration); null } else "full scan"
            }
            assertEquals(if (firstDuration == 60_000L) null else "full scan", result)
            assertEquals(if (firstDuration == 60_000L) listOf(60_000L) else listOf(60_000L, 48_000L), waits)
        }
    }

    @Test fun rejectedHintNeverSubmitsAnotherRequest() = runTest {
        var calls = 0
        assertNull(WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = 5320,
            retryAllowed = { false }) { _, _ -> calls++; null })
        assertEquals(1, calls)
    }

    @Test fun protocolChannelFailureFallsBackWithoutWithdrawingDeliveredAssociation() = runTest {
        for (delivered in listOf(false, true)) {
            val waits = mutableListOf<Long>()
            var associated = false
            val result = WifiApRetry.join<String>(null, 60_000, { true }, { associated }, protocolFrequency = 5320,
                now = { testScheduler.currentTime }) { _, budget ->
                waits += budget.associationWaitMs
                if (waits.size == 1) { associated = delivered; null } else "full scan"
            }
            assertEquals(if (delivered) null else "full scan", result)
            assertEquals(if (delivered) listOf(60_000L) else listOf(60_000L, 60_000L), waits)
        }
    }

    @Test fun disappearedHistoricalApGetsOneUnpinnedFallbackWithinCacheRestoreBudget() = runTest {
        val now = { testScheduler.currentTime }
        val requests = mutableListOf<Pair<WifiApHint?, Long>>()
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, now = now) { target, budget ->
            requests += target.ap to budget.associationWaitMs
            assertEquals(60_000L, budget.deadlineMillis)
            if (target.ap == null) {
                assertNull(budget.hintCheckMillis)
                return@join "new AP"
            }
            val callback = VerifiedWifiWait.awaitCallback(budget.associationWaitMs, now, { true },
                poll = { delay(it); false }, hintCheckMillis = budget.hintCheckMillis, keepHint = { false })
            assertEquals(VerifiedWifiWait.CallbackWait.HINT_EXPIRED, callback)
            null
        }
        assertEquals("new AP", result)
        assertEquals(listOf(history to 60_000L, null to 56_000L), requests)
        assertEquals(4_000L, testScheduler.currentTime)
    }

    @Test fun historicalApAssociatedNearFastDeadlineCanStillWaitForAddresses() = runTest {
        val now = { testScheduler.currentTime }
        var associated = false
        val network = WifiApRetry.join(history, 60_000, { true }, { associated }, now = now) { selected, budget ->
            assertEquals(history, selected.ap)
            assertEquals(4_000L, budget.hintCheckMillis)
            delay(3_500)
            associated = true
            val remaining = VerifiedWifiWait.addressBudget(budget.deadlineMillis - now(), associated)
            VerifiedWifiWait.await(remaining, now, { true }) {
                "same AP".takeIf { now() >= 7_500 }
            }
        }
        assertEquals("same AP", network)
        assertEquals(7_500L, now())
    }

    @Test fun historicalApCanDeliverItsFirstNetworkCallbackAfterFourSeconds() = runTest {
        val now = { testScheduler.currentTime }
        val requests = mutableListOf<WifiApHint?>()
        val result = WifiApRetry.join(history, 60_000, { true }, { false }, now = now) { target, budget ->
            requests += target.ap
            if (target.ap == null) return@join "replacement AP"
            assertEquals("scan", target.source)
            val callback = VerifiedWifiWait.awaitCallback(budget.associationWaitMs, now, { true }, poll = {
                delay(it)
                now() >= 7_000
            }, hintCheckMillis = budget.hintCheckMillis, keepHint = { true })
            "original AP".takeIf { callback == VerifiedWifiWait.CallbackWait.SIGNAL }
        }
        assertEquals("original AP", result)
        assertEquals(listOf(history), requests)
        assertEquals(7_000L, now())
    }

    @Test fun successfulExactJoinAndOrdinaryRequestsNeverCreateExtraRequests() = runTest {
        for (hint in listOf(history, history.copy(fromMemory = false), null)) {
            var calls = 0
            assertEquals("existing", WifiApRetry.join(hint, 60_000, { true }, { false }) { _, budget ->
                calls++
                assertEquals(60_000L, budget.associationWaitMs)
                "existing"
            })
            assertEquals(1, calls)
        }
        var calls = 0
        assertNull(WifiApRetry.join<String>(history.copy(fromMemory = false), 60_000, { true }, { false }) { _, _ ->
            calls++; null
        })
        assertEquals(1, calls)
    }

    @Test fun systemJoiningTheTargetPreventsEitherRequestBeforeItIsSubmitted() = runTest {
        for (systemAlreadyJoining in listOf(true, false)) {
            var systemJoining = systemAlreadyJoining
            val requests = mutableListOf<WifiApHint?>()
            val network = WifiApRetry.join<String>(history, 60_000, { true }, { false },
                mayStartRequest = { !systemJoining }) { target, _ ->
                requests += target.ap
                systemJoining = true // Android starts autojoin after the first request is released.
                null
            }
            assertNull(network)
            assertEquals(if (systemAlreadyJoining) emptyList() else listOf(history), requests)
        }
    }

    @Test fun targetSwitchAndDeliveredAssociationBothPreventRetry() = runTest {
        for (delivered in listOf(false, true)) {
            var current = true
            var associated = false
            var calls = 0
            assertNull(WifiApRetry.join<String>(history, 60_000, { current }, { associated }) { _, _ ->
                calls++
                if (delivered) associated = true else current = false
                null
            })
            assertEquals(1, calls)
        }
    }

    @Test fun cancellationPropagatesWithoutRetryOrUnregisteringLiveRequest() = runTest {
        var calls = 0
        try {
            WifiApRetry.join<String>(history, 60_000, { true }, { false }) { _, _ ->
                calls++
                throw CancellationException("car changed")
            }
            fail("cancellation swallowed")
        } catch (_: CancellationException) { }
        assertEquals(1, calls)
    }

    @Test fun exhaustedFallbackDoesNotLoop() = runTest {
        var calls = 0
        assertNull(WifiApRetry.join<String>(history, 60_000, { true }, { false }) { _, _ -> calls++; null })
        assertEquals(2, calls)
    }

    @Test fun automaticJoinClaimsItsAclOnceButRechecksTargetBeforeFallbackSubmission() {
        var current = true
        var claims = 0
        var submissions = 0
        val admission = WifiApRetry.Admission({ current }) { request ->
            claims++
            if (claims != 1) false else { request(); true }
        }
        assertFalse(admission.isCurrent())
        assertTrue(admission.submit { submissions++ })
        assertTrue(admission.submit { submissions++ })
        assertEquals(1, claims)
        assertEquals(2, submissions)
        current = false
        assertFalse(admission.isCurrent())
        assertFalse(admission.submit { fail("submitted to old car") })
    }

    @Test fun deniedInitialAdmissionDoesNotAuthorizeFallback() {
        val admission = WifiApRetry.Admission({ true }) { false }
        assertFalse(admission.submit { fail("unadmitted request") })
        assertFalse(admission.isCurrent())
    }

    @Test fun retryRejectsLateOldCallbackAndKeepsNewRequestReusable() = runTest {
        val state = WifiRequestAssociation<Any, String>()
        val old = Any()
        val fresh = Any()
        val joined = WifiApRetry.join(history, 60_000, { true }, { state.network() != null }) { target, _ ->
            if (target.ap != null) {
                assertTrue(state.register(old))
                assertSame(old, state.cancelPending(old))
                null
            } else {
                assertTrue(state.register(fresh))
                assertFalse(state.available(old, "old AP"))
                assertTrue(state.available(fresh, "new AP"))
                state.network()
            }
        }
        assertEquals("new AP", joined)
        assertEquals("new AP", state.finish(keepConnected = true) { fail("existing hotspot withdrawn") })
        assertTrue(state.owns("new AP"))
    }

    @Test fun prefer5GhzIgnoresRemembered24GhzApWhenChannelNotDeclared() {
        val ap24g = CarWifiApMemory.AccessPoint(history.bssid, 2462)
        val ap5g = CarWifiApMemory.AccessPoint(history.bssid, 5785)
        assertNull(WifiApRetry.matchingSuccessfulAp(ap24g, declaredFrequency = null, prefer5Ghz = true))
        assertEquals(ap24g, WifiApRetry.matchingSuccessfulAp(ap24g, declaredFrequency = null, prefer5Ghz = false))
        assertEquals(ap24g, WifiApRetry.matchingSuccessfulAp(ap24g, declaredFrequency = 2462, prefer5Ghz = true))
        assertEquals(ap5g, WifiApRetry.matchingSuccessfulAp(ap5g, declaredFrequency = null, prefer5Ghz = true))
    }

    @Test fun staleRemembered5GhzApTriesFresh5GhzScanBeforeFullScanAndPreservesFullScanFallback() = runTest {
        val now = { testScheduler.currentTime }
        val fresh5g = WifiApHint("aa:bb:cc:dd:ee:05", 5220, 1.0)
        val requests = mutableListOf<WifiApRetry.Target>()
        val decision = WifiApRetry.FallbackDecision()
        var first = true
        val joined = WifiApRetry.join(
            hint = null,
            normalWaitMs = 20_000,
            current = { true },
            associated = { false },
            now = now,
            preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            resolveFallback5Ghz = { fresh5g },
        ) { target, budget ->
            val accepted = if (first) {
                first = false
                true
            } else {
                decision.submit(consume = !budget.watchHintFailure) { true }
            }
            assertTrue("fallback submission blocked unexpectedly at ${target.source}", accepted)
            requests += target
            if (requests.size <= 2) {
                delay(4_000)
                null
            } else {
                "full_scan_ok"
            }
        }
        assertEquals("full_scan_ok", joined)
        assertEquals(listOf("successful_ap", "scan", "full_scan"), requests.map { it.source })
        assertEquals(listOf(5785, 5220, null), requests.map { it.frequency })
        assertEquals(listOf(history.bssid, fresh5g.bssid, null), requests.map { it.bssid })
    }

    @Test fun fresh5GhzFallbackStopsWhen5GhzSucceedsOrIgnores24GhzScan() = runTest {
        val fresh5g = WifiApHint("aa:bb:cc:dd:ee:05", 5745, 0.5)
        val seen5g = mutableListOf<String>()
        val result5g = WifiApRetry.join(
            hint = null,
            normalWaitMs = 20_000,
            current = { true },
            associated = { false },
            now = { testScheduler.currentTime },
            preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            resolveFallback5Ghz = { fresh5g },
        ) { target, _ ->
            seen5g += "${target.source}:${target.frequency ?: 0}"
            if (target.source == "scan") "joined_5g" else null
        }
        assertEquals("joined_5g", result5g)
        assertEquals(listOf("successful_ap:5785", "scan:5745"), seen5g)

        val scan24g = WifiApHint("aa:bb:cc:dd:ee:24", 2462, 0.5)
        val seen24g = mutableListOf<String>()
        val resultFull = WifiApRetry.join(
            hint = null,
            normalWaitMs = 20_000,
            current = { true },
            associated = { false },
            now = { testScheduler.currentTime },
            preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            resolveFallback5Ghz = { scan24g },
        ) { target, _ ->
            seen24g += "${target.source}:${target.frequency ?: 0}"
            if (target.source == "full_scan") "joined_full" else null
        }
        assertEquals("joined_full", resultFull)
        assertEquals(listOf("successful_ap:5785", "full_scan:0"), seen24g)
    }

    @Test fun twelveSecondCachedRejoinAlwaysReservesFullScanBudgetWhen5GhzScanIsSlow() = runTest {
        val now = { testScheduler.currentTime }
        val fresh5g = WifiApHint("aa:bb:cc:dd:ee:05", 5745, 0.5)

        // Slow 2.4s scan leaves 5.6s (< 6s threshold) -> skips optional 5GHz attempt, full_scan keeps 5.6s.
        val slowTargets = mutableListOf<Pair<String, Long>>()
        val slowResult = WifiApRetry.join(
            hint = null,
            normalWaitMs = 12_000,
            current = { true },
            associated = { false },
            now = now,
            preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            resolveFallback5Ghz = { delay(2_400); fresh5g },
        ) { target, budget ->
            slowTargets += target.source to budget.associationWaitMs
            if (target.source == "successful_ap") {
                delay(4_000)
                null
            } else {
                "full_scan_saved"
            }
        }
        assertEquals("full_scan_saved", slowResult)
        assertEquals(listOf("successful_ap" to 12_000L, "full_scan" to 5_600L), slowTargets)

        // Fast 500ms scan leaves 7.5s -> 5GHz attempt gets capped 3.5s check window so full_scan still keeps 4.0s.
        val fastTargets = mutableListOf<Triple<String, Long, Long?>>()
        val fastStart = now()
        val fastResult = WifiApRetry.join(
            hint = null,
            normalWaitMs = 12_000,
            current = { true },
            associated = { false },
            now = now,
            preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            resolveFallback5Ghz = { delay(500); fresh5g },
        ) { target, budget ->
            fastTargets += Triple(target.source, budget.associationWaitMs, budget.hintCheckMillis?.minus(fastStart))
            when (target.source) {
                "successful_ap" -> { delay(4_000); null }
                "scan" -> {
                    val waitUntil = checkNotNull(budget.hintCheckMillis)
                    delay((waitUntil - now()).coerceAtLeast(0))
                    null
                }
                else -> "full_scan_after_5g"
            }
        }
        assertEquals("full_scan_after_5g", fastResult)
        assertEquals(
            listOf(
                Triple("successful_ap", 12_000L, 4_000L),
                Triple("scan", 7_500L, 8_000L),
                Triple("full_scan", 4_000L, null),
            ),
            fastTargets,
        )
    }

    @Test fun live0x5703ChannelArrivingMidFlightUsesBssidLess5GhzBeforeFullScan() = runTest {
        val now = { testScheduler.currentTime }
        var liveFreq: Int? = null
        var scanCalled = false
        val requests = mutableListOf<WifiApRetry.Target>()
        val waits = mutableListOf<Long>()
        val result = WifiApRetry.join(
            hint = null,
            normalWaitMs = 12_000,
            current = { true },
            associated = { false },
            now = now,
            preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            liveProtocolFrequency = { liveFreq },
            resolveFallback5Ghz = { scanCalled = true; null },
        ) { target, budget ->
            requests += target
            waits += budget.associationWaitMs
            when (requests.size) {
                1 -> {
                    delay(1_440)
                    liveFreq = 5785 // 0x5703 channel=157 arrives mid-flight
                    delay(2_560)
                    null
                }
                2 -> {
                    assertNull(target.bssid)
                    assertEquals(5785, target.frequency)
                    assertEquals("iap2", target.source)
                    assertTrue(budget.watchHintFailure)
                    assertEquals(8_000L, budget.hintCheckMillis)
                    "joined_5g_no_bssid"
                }
                else -> fail("unexpected fallback after bssid-less 5GHz succeeded")
            }
        }
        assertEquals("joined_5g_no_bssid", result)
        assertFalse("live 0x5703 5GHz channel must skip slow start-scan", scanCalled)
        assertEquals(listOf(history.bssid, null), requests.map { it.bssid })
        assertEquals(listOf(5785, 5785), requests.map { it.frequency })
        assertEquals(listOf(12_000L, 8_000L), waits)
    }

    @Test fun live0x5703BssidLess5GhzStillReservesFullScanOnTimeout() = runTest {
        val now = { testScheduler.currentTime }
        val requests = mutableListOf<WifiApRetry.Target>()
        val waits = mutableListOf<Long>()
        val result = WifiApRetry.join(
            hint = null,
            normalWaitMs = 12_000,
            current = { true },
            associated = { false },
            now = now,
            preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            liveProtocolFrequency = { 5785 },
        ) { target, budget ->
            requests += target
            waits += budget.associationWaitMs
            when (requests.size) {
                1 -> { delay(4_000); null }
                2 -> { delay(4_000); null }
                else -> "full_scan_safety_net"
            }
        }
        assertEquals("full_scan_safety_net", result)
        assertEquals(listOf("successful_ap", "iap2", "full_scan"), requests.map { it.source })
        assertEquals(listOf(5785, 5785, null), requests.map { it.frequency })
        assertEquals(listOf(12_000L, 8_000L, 4_000L), waits)
    }

    @Test fun cachedAclJoinSuppressesUnfilteredFullScanWhenAllowFullScanFallbackIsFalse() = runTest {
        val now = { testScheduler.currentTime }
        val requests = mutableListOf<WifiApRetry.Target>()
        val result = WifiApRetry.join<String>(
            hint = null,
            normalWaitMs = 12_000,
            current = { true },
            associated = { false },
            now = now,
            preferSuccessfulAp = true,
            successfulAp = CarWifiApMemory.AccessPoint(history.bssid, 5785),
            liveProtocolFrequency = { null },
            resolveFallback5Ghz = { null },
            allowFullScanFallback = { false },
        ) { target, _ ->
            requests += target
            delay(4_000)
            null
        }
        assertNull(result)
        assertEquals(listOf("successful_ap"), requests.map { it.source })
    }

    @Test fun earlyProtocolCheckShortensUnseen5GhzWaitTo4500MsWithStrictAssociationGuard() = runTest {
        val now = { testScheduler.currentTime }
        val checks = mutableListOf<Long?>()
        val strictFlags = mutableListOf<Boolean>()
        val freqs = mutableListOf<Int?>()
        val result = WifiApRetry.join(
            hint = null,
            normalWaitMs = 60_000,
            current = { true },
            associated = { false },
            protocolFrequency = 5785,
            preferSuccessfulAp = true,
            successfulAp = null,
            now = now,
            associationInProgress = { false },
            earlyProtocolCheckMs = 4_500L,
        ) { target, budget ->
            freqs += target.frequency
            checks += budget.hintCheckMillis
            strictFlags += budget.strictEarlyProtocolGuard
            if (target.frequency != null) {
                delay(4_500L)
                null
            } else {
                "full-scan-connected"
            }
        }
        assertEquals("full-scan-connected", result)
        assertEquals(listOf(5785, null), freqs)
        assertEquals(4_500L, checks.first())
        assertEquals(listOf(true, false), strictFlags)

        // 若关联探测返回 true（或超时），严格守卫禁止退回全频扫描
        val blockedFreqs = mutableListOf<Int?>()
        val blocked = WifiApRetry.join<String>(
            hint = null,
            normalWaitMs = 60_000,
            current = { true },
            associated = { false },
            protocolFrequency = 5785,
            preferSuccessfulAp = true,
            successfulAp = null,
            now = now,
            associationInProgress = { true },
            earlyProtocolCheckMs = 4_500L,
        ) { target, _ ->
            blockedFreqs += target.frequency
            delay(4_500L)
            null
        }
        assertNull(blocked)
        assertEquals(listOf(5785), blockedFreqs)
    }

    @Test fun skipPinnedApBypassesOldBssidAndSharedDeadlineCapsRetryBudget() = runTest {
        val now = { testScheduler.currentTime }
        val seenTargets = mutableListOf<WifiApRetry.Target>()
        val seenBudgets = mutableListOf<WifiApRetry.Budget>()
        val result = WifiApRetry.join(
            hint = null,
            normalWaitMs = 60_000,
            current = { true },
            associated = { false },
            protocolFrequency = 5785,
            preferSuccessfulAp = true,
            successfulAp = null,
            now = now,
            deadlineMillis = 12_000L,
        ) { target, budget ->
            seenTargets += target
            seenBudgets += budget
            if (target.frequency != null) {
                delay(6_000L)
                null
            } else {
                "connected-24g"
            }
        }
        assertEquals("connected-24g", result)
        assertEquals(2, seenTargets.size)
        assertNull("skipPinnedAp must not pin stale 5GHz BSSID", seenTargets.first().bssid)
        assertEquals(5785, seenTargets.first().frequency)
        assertNull(seenTargets.last().frequency)
        assertEquals(listOf(12_000L, 12_000L), seenBudgets.map { it.deadlineMillis })
        assertEquals(6_000L, seenBudgets.last().associationWaitMs)

        // 对照 1：无历史 AP、无声明频率，skipPinnedAp=false 启用扫描提示与 2.4GHz 抑制；skipPinnedAp=true 两者均关闭。
        val normalScan = WifiJoiner.resolveSkipAwarePlan(
            preferSuccessfulAp = true,
            skipPinnedAp = false,
            successfulAp = null,
            declaredFrequency = null,
            prefer5Ghz = true,
            shizukuReady = true,
            announcedAp = null,
            require5GhzForCachedJoin = true,
        )
        assertNull(normalScan.directed)
        assertTrue(normalScan.shouldResolveScanHint)
        assertTrue(normalScan.suppressEarly2g)

        val skippedNoHistory = WifiJoiner.resolveSkipAwarePlan(
            preferSuccessfulAp = true,
            skipPinnedAp = true,
            successfulAp = null,
            declaredFrequency = null,
            prefer5Ghz = true,
            shizukuReady = true,
            announcedAp = null,
            require5GhzForCachedJoin = true,
        )
        assertNull(skippedNoHistory.directed)
        assertFalse(skippedNoHistory.shouldResolveScanHint)
        assertFalse(skippedNoHistory.suppressEarly2g)

        // 对照 2：保留历史 5GHz AP、无声明频率，skipPinnedAp=true 不锁定历史 AP 且解除 2.4GHz 抑制；skipPinnedAp=false 锁定历史 AP。
        val old5gAp = CarWifiApMemory.AccessPoint("aa:bb:cc:dd:ee:55", 5785)
        val skippedWithHistory = WifiJoiner.resolveSkipAwarePlan(
            preferSuccessfulAp = true,
            skipPinnedAp = true,
            successfulAp = old5gAp,
            declaredFrequency = null,
            prefer5Ghz = true,
            shizukuReady = true,
            announcedAp = null,
            require5GhzForCachedJoin = true,
        )
        assertNull(skippedWithHistory.directed)
        assertFalse(skippedWithHistory.shouldResolveScanHint)
        assertFalse(skippedWithHistory.suppressEarly2g)

        val normalWithHistory = WifiJoiner.resolveSkipAwarePlan(
            preferSuccessfulAp = true,
            skipPinnedAp = false,
            successfulAp = old5gAp,
            declaredFrequency = null,
            prefer5Ghz = true,
            shizukuReady = true,
            announcedAp = null,
            require5GhzForCachedJoin = true,
        )
        assertEquals(old5gAp, normalWithHistory.directed)
        assertFalse(normalWithHistory.shouldResolveScanHint)
        assertTrue(normalWithHistory.suppressEarly2g)
    }
}
