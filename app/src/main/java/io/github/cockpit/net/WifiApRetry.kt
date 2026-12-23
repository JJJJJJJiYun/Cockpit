package io.github.cockpit.net

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Pick a channel for each request and share one deadline across the initial join and fallback. */
internal object WifiApRetry {
    private const val HISTORICAL_CHECK_MS = 4_000L
    private const val MIN_FALLBACK_5GHZ_CHECK_MS = 2_000L
    private const val FULL_SCAN_RESERVE_MS = 4_000L
    private const val PROTOCOL_CHECK_MS = 12_000L
    private const val MISSING_AP_BACKOFF_MS = 2_000L

    fun matchingSuccessfulAp(
        ap: CarWifiApMemory.AccessPoint?,
        declaredFrequency: Int?,
        prefer5Ghz: Boolean = false,
    ): CarWifiApMemory.AccessPoint? =
        ap?.takeIf {
            it.frequency != null &&
                (declaredFrequency == null || it.frequency == declaredFrequency) &&
                (!prefer5Ghz || declaredFrequency != null || it.frequency >= 5000)
        }

    data class Budget(val associationWaitMs: Long, val deadlineMillis: Long, val hintCheckMillis: Long? = null,
        val repeatedFullScan: Boolean = false, val guardedFullScan: Boolean = false,
        val strictEarlyProtocolGuard: Boolean = false,
        val watchHintFailure: Boolean = false)

    data class Target(val ap: WifiApHint?, val protocolFrequency: Int? = null, val successfulAp: CarWifiApMemory.AccessPoint? = null,
        val advertisedBssid: String? = null) {
        val bssid: String? get() = advertisedBssid ?: successfulAp?.bssid ?: ap?.bssid
        val frequency: Int? get() = protocolFrequency ?: successfulAp?.frequency ?: ap?.takeIf {
            it.ageSeconds <= WifiApHint.MAX_SCAN_AGE_SECONDS && it.frequency in 2400..7125
        }?.frequency
        val source: String get() = when {
            advertisedBssid != null -> "iap2_ap"
            successfulAp != null -> "successful_ap"
            protocolFrequency != null -> "iap2"
            frequency != null -> "scan"
            else -> "full_scan"
        }
    }

    internal fun firstTarget(
        hint: WifiApHint?,
        protocolFrequency: Int? = null,
        preferSuccessfulAp: Boolean = false,
        successfulAp: CarWifiApMemory.AccessPoint? = null,
        declaredFrequency: Int? = protocolFrequency,
        advertisedBssid: String? = null,
    ): Target {
        val advertised = CarWifiApMemory.normalize(advertisedBssid)
        if (advertised != null) return Target(null, advertisedBssid = advertised)
        val confirmed = if (preferSuccessfulAp) matchingSuccessfulAp(successfulAp, declaredFrequency) else null
        val scanned = hint?.takeIf { declaredFrequency == null || it.frequency == declaredFrequency }
        return Target(scanned.takeIf { confirmed == null }, protocolFrequency, confirmed)
    }

    suspend fun <T> join(hint: WifiApHint?, normalWaitMs: Long, current: () -> Boolean,
        associated: () -> Boolean, protocolFrequency: Int? = null, retryAllowed: () -> Boolean = { true },
        now: () -> Long = { System.nanoTime() / 1_000_000 },
        mayStartRequest: suspend () -> Boolean = { true },
        preferSuccessfulAp: Boolean = false, successfulAp: CarWifiApMemory.AccessPoint? = null,
        declaredFrequency: Int? = protocolFrequency,
        fullScanFailure: FallbackDecision? = null, associationInProgress: suspend () -> Boolean = { false },
        advertisedBssid: String? = null,
        liveProtocolFrequency: (() -> Int?)? = null,
        resolveFallback5Ghz: (suspend () -> WifiApHint?)? = null,
        allowFullScanFallback: () -> Boolean = { true },
        earlyProtocolCheckMs: Long? = null,
        deadlineMillis: Long? = null,
        singleSubmission: Boolean = false,
        attempt: suspend (Target, Budget) -> T?): T? {
        val started = now()
        val deadline = minOf(started + normalWaitMs, deadlineMillis ?: Long.MAX_VALUE)
        suspend fun admitted(): Boolean {
            if (!preferSuccessfulAp && deadlineMillis == null) return mayStartRequest()
            return withTimeoutOrNull(deadline - now()) { mayStartRequest() } == true && now() < deadline
        }
        val first = firstTarget(hint, protocolFrequency, preferSuccessfulAp, successfulAp, declaredFrequency, advertisedBssid)
        if (first.advertisedBssid != null) {
            if (!admitted()) return null
            // Search for the exact AP without imposing a potentially ambiguous channel number.
            return attempt(first, Budget(deadline - now(), deadline))
        }
        // With just one submission there is no fallback to take over an early
        // hint timeout. Keep the request alive through the original deadline.
        if (singleSubmission) {
            if (!admitted()) return null
            val scanned = hint?.takeIf { declaredFrequency == null || it.frequency == declaredFrequency }
            val fresh = scanned?.takeIf { it.ageSeconds in 0.0..WifiApHint.MAX_SCAN_AGE_SECONDS }
            return attempt(Target(fresh), Budget(deadline - now(), deadline))
        }
        // Only pin the AP on the first request if its scan agrees with the supplied channel.
        // An exact BSSID can otherwise go straight through Android's cached approval path.
        val fallback = when {
            preferSuccessfulAp -> Target(null).takeIf { first.bssid != null || first.frequency != null }
            protocolFrequency != null -> Target(hint?.takeUnless { it.frequency == protocolFrequency })
            hint?.fromMemory == true -> Target(null)
            else -> null
        }
        val guardedFullScan = !preferSuccessfulAp && protocolFrequency != null && fallback?.ap == null
        val strictEarlyProtocolGuard = earlyProtocolCheckMs != null &&
            preferSuccessfulAp && first.bssid == null && first.frequency != null && fallback?.ap == null
        val protocolCapMs = earlyProtocolCheckMs?.coerceIn(1_000L, PROTOCOL_CHECK_MS) ?: PROTOCOL_CHECK_MS
        val checkAfter = when {
            preferSuccessfulAp && first.bssid != null -> HISTORICAL_CHECK_MS
            preferSuccessfulAp && first.frequency != null -> minOf(protocolCapMs, normalWaitMs / 2)
            guardedFullScan -> minOf(protocolCapMs, normalWaitMs / 2)
            protocolFrequency != null && fallback?.ap != null -> PROTOCOL_CHECK_MS
            protocolFrequency == null && hint?.fromMemory == true -> HISTORICAL_CHECK_MS
            else -> null
        }
        val hintCheck = checkAfter?.let { started + it }?.takeIf { it < deadline }
        if (!admitted()) return null
        // Android applies the requestNetwork timeout before the app can inspect STA progress.
        attempt(first, Budget(deadline - started, deadline, hintCheck, guardedFullScan = guardedFullScan,
            strictEarlyProtocolGuard = strictEarlyProtocolGuard,
            watchHintFailure = fallback != null))?.let { return it }
        // A delivered request, including one still waiting for DHCP/capabilities, belongs
        // to the Wi-Fi lifetime. Do not withdraw or replace it to retry an AP hint.
        suspend fun remainingForRetry(allowed: () -> Boolean): Long {
            currentCoroutineContext().ensureActive()
            if (!current() || associated() || !allowed() || !admitted()) return 0
            currentCoroutineContext().ensureActive()
            if (!current() || associated() || !allowed()) return 0
            // A BMW station can start joining while the old request is being
            // retired or while the re-admission check is suspended.
            if (preferSuccessfulAp) {
                val probeMs = (deadline - now()).coerceIn(0L, 500L)
                if (withTimeoutOrNull(probeMs) { associationInProgress() } != false) return 0
                currentCoroutineContext().ensureActive()
                if (!current() || associated() || !allowed()) return 0
            }
            return (deadline - now()).coerceIn(0, normalWaitMs)
        }
        if (fallback != null) {
            if ((guardedFullScan || strictEarlyProtocolGuard) && withTimeoutOrNull(500L) { associationInProgress() } != false) return null
            if (preferSuccessfulAp && first.successfulAp != null && fallback.bssid == null && fallback.frequency == null &&
                (liveProtocolFrequency != null || resolveFallback5Ghz != null)) {
                currentCoroutineContext().ensureActive()
                val minBudgetForOptional5g = FULL_SCAN_RESERVE_MS + MIN_FALLBACK_5GHZ_CHECK_MS
                if (current() && !associated() && retryAllowed() && deadline - now() >= minBudgetForOptional5g) {
                    val live5gFreq = liveProtocolFrequency?.invoke()?.takeIf { it in 5000..5925 }
                    val intermediate5g = if (live5gFreq != null) {
                        Target(null, protocolFrequency = live5gFreq)
                    } else {
                        resolveFallback5Ghz?.invoke()?.takeIf { it.frequency in 5000..5925 }?.let { Target(it) }
                    }
                    if (intermediate5g != null) {
                        val retry5g = remainingForRetry(retryAllowed)
                        val checkWindow = (retry5g - FULL_SCAN_RESERVE_MS).coerceAtMost(HISTORICAL_CHECK_MS)
                        if (checkWindow >= MIN_FALLBACK_5GHZ_CHECK_MS) {
                            val check5g = now() + checkWindow
                            attempt(
                                intermediate5g,
                                Budget(retry5g, deadline, hintCheckMillis = check5g, watchHintFailure = true),
                            )?.let { return it }
                        }
                    }
                }
            }
            if (fallback.bssid == null && fallback.frequency == null && !allowFullScanFallback()) {
                return null
            }
            val remaining = remainingForRetry(retryAllowed)
            if (remaining == 0L) return null
            attempt(fallback, Budget(remaining, deadline, guardedFullScan = guardedFullScan))?.let { return it }
            if (guardedFullScan) return null
        }
        val lastTarget = fallback ?: first
        if (fullScanFailure == null || lastTarget.bssid != null || lastTarget.frequency != null ||
            !fullScanFailure.mayAwaitMissingAp() || !current() || associated()) return null
        val remaining = deadline - now()
        if (remaining <= MISSING_AP_BACKOFF_MS) return null
        // Android reports the reason and onUnavailable independently. Keep the failed
        // request's listener through the backoff, including the final submission decision.
        val systemIdle = withTimeoutOrNull(remaining) {
            delay(MISSING_AP_BACKOFF_MS)
            // BMW checks again after mayStartRequest, within the remaining budget.
            current() && !associated() && fullScanFailure.canRepeatFullScan() &&
                (preferSuccessfulAp || !associationInProgress())
        } == true
        if (!systemIdle) return null
        val retryWait = remainingForRetry(fullScanFailure::canRepeatFullScan)
        if (retryWait == 0L) return null
        return attempt(Target(null), Budget(retryWait, deadline, repeatedFullScan = true))
    }

    /** A framework failure and the submission that would replace its request share one lock. */
    class FallbackDecision {
        private var blockingStage: String? = null
        private var submitted = false
        private var detachedUnavailable = false
        private var missingAp = false

        @Synchronized fun record(stage: String) {
            if (submitted) return
            if (!CarWifiJoinPolicy.canRetryHint(stage, timedOut = true)) blockingStage = stage
            if (stage != "unknown") missingAp = stage == "ap_not_found"
        }

        @Synchronized fun detachedUnavailable() { detachedUnavailable = true }
        @Synchronized fun observingFailure(): Boolean = !submitted
        @Synchronized fun blockedByStage(): String? = blockingStage
        @Synchronized fun mayAwaitMissingAp(): Boolean = detachedUnavailable && blockingStage == null && !submitted
        @Synchronized fun canRepeatFullScan(): Boolean = mayAwaitMissingAp() && missingAp

        @Synchronized fun submit(requireMissingAp: Boolean = false, consume: Boolean = true, request: () -> Boolean): Boolean {
            if (blockingStage != null || submitted || requireMissingAp && !canRepeatFullScan()) return false
            val accepted = request()
            if (consume) submitted = accepted
            return accepted
        }
    }

    /** All network requests in this join share the same automatic ACL admission. */
    class Admission(private val current: () -> Boolean, private val recheck: Boolean = false,
                    private val claim: (() -> Unit) -> Boolean) {
        private var admitted = false
        fun isCurrent(): Boolean = admitted && current()
        fun submit(request: () -> Unit): Boolean {
            if (!current()) return false
            if (!admitted || recheck) return claim(request).also { if (it) admitted = true }
            request()
            return true
        }
    }
}
