package io.github.cockpit.net

import android.net.wifi.SupplicantState
import io.github.cockpit.net.WifiJoinDiagnostics.StationProgress
import org.junit.Assert.assertEquals
import org.junit.Test

class WifiJoinDiagnosticsTest {
    @Test fun emptyCacheIsNotEvidenceOfMissingHotspot() {
        assertEquals("unknown", WifiJoinDiagnostics.targetVisibility(0, false))
        assertEquals("false", WifiJoinDiagnostics.targetVisibility(1, false))
        assertEquals("true", WifiJoinDiagnostics.targetVisibility(1, true))
    }

    @Test fun opaqueCallbackCannotBeReportedAsUserRejectionOrMissingDialog() {
        fun summary(stage: String?, delivered: Boolean = false) =
            WifiJoinDiagnostics.authorizationSummary(true, delivered, true, stage)
        assertEquals("result=unavailable approval=unknown approval_ui=unobservable", summary(null))
        assertEquals("result=user_reject approval=rejected approval_ui=unobservable", summary("user_reject"))
        assertEquals("result=network_delivered approval=unknown approval_ui=unobservable", summary("user_reject", true))
        for (stage in listOf("authentication", "ap_not_found", "ip_provisioning"))
            assertEquals("result=$stage approval=unknown approval_ui=unobservable", summary(stage))
    }

    @Test fun lossClassificationUsesObservedReleaseOrderAndSingleStationEvidence() {
        val completed = SupplicantState.COMPLETED
        val disconnected = SupplicantState.DISCONNECTED
        fun classify(releaseFirst: Boolean = false, singleSta: Boolean = true, before: Boolean = true,
            match: String = "false", state: SupplicantState = completed, handleVisible: Boolean = false) =
            WifiJoinDiagnostics.lossCategory(releaseFirst, singleSta, before, match, state, handleVisible)

        assertEquals("app_release", classify(releaseFirst = true))
        assertEquals("system_wifi_switch", classify())
        assertEquals("hotspot_link_disconnected", classify(match = "unknown", state = disconnected))
        assertEquals("undetermined", classify(singleSta = false))
        assertEquals("undetermined", classify(before = false))
        assertEquals("undetermined", classify(handleVisible = true))
        assertEquals("undetermined", classify(match = "unknown"))
    }

    @Test fun redactedStationIsUnknownEvenWhenAnotherNetworkIsConnected() {
        for (name in listOf(null, "", "<unknown ssid>")) {
            assertEquals("unknown", WifiJoinDiagnostics.ssidMatch(name, "Car"))
        }
        assertEquals("false", WifiJoinDiagnostics.ssidMatch("\"Phone hotspot\"", "Car"))
        assertEquals("true", WifiJoinDiagnostics.ssidMatch("\"Car\"", "Car"))
    }

    @Test fun ambiguousStationCanProbeNetworkHandlesWithoutClaimingAssociation() {
        assertEquals(true, StationProgress.ACTIVE.mayVerifyNetwork)
        assertEquals(true, StationProgress.UNKNOWN.mayVerifyNetwork)
        assertEquals(false, StationProgress.IDLE.mayVerifyNetwork)
    }

    @Test fun frameworkCodesKeepSelectionAssociationAndIpFailuresSeparate() {
        val reasons = listOf("unknown", "association", "authentication", "ip_provisioning",
            "ap_not_found", "ap_no_response", "user_reject")
        for ((code, reason) in reasons.withIndex()) {
            assertEquals(reason, WifiJoinDiagnostics.failureReason(code))
        }
        assertEquals("unknown", WifiJoinDiagnostics.failureReason(31))
    }

    @Test fun stationProgressKeepsTheExactRequestDuringAssociationOrWhenProgressIsUnobservable() {
        for (state in listOf(SupplicantState.AUTHENTICATING, SupplicantState.ASSOCIATING,
            SupplicantState.ASSOCIATED, SupplicantState.FOUR_WAY_HANDSHAKE, SupplicantState.GROUP_HANDSHAKE)) {
            assertEquals(StationProgress.ACTIVE, WifiJoinDiagnostics.stationProgress("true", state, false))
            assertEquals(StationProgress.ACTIVE, WifiJoinDiagnostics.stationProgress("unknown", state, false))
        }
        assertEquals(StationProgress.ACTIVE, WifiJoinDiagnostics.stationProgress("true", SupplicantState.COMPLETED, false))
        assertEquals(StationProgress.IDLE, WifiJoinDiagnostics.stationProgress("false", SupplicantState.COMPLETED, false))
        assertEquals(StationProgress.IDLE, WifiJoinDiagnostics.stationProgress("unknown", SupplicantState.SCANNING, false))
        assertEquals(StationProgress.COMPLETED_HIDDEN, WifiJoinDiagnostics.stationProgress("unknown", SupplicantState.COMPLETED, false))
        assertEquals(StationProgress.COMPLETED_HIDDEN, WifiJoinDiagnostics.stationProgress("unknown", SupplicantState.COMPLETED, true))
        assertEquals(StationProgress.UNKNOWN, WifiJoinDiagnostics.stationProgress("false", SupplicantState.COMPLETED, true))
    }

    @Test fun hiddenCompletedStationProtectsPendingBmwRequestUntilUnavailable() {
        assertEquals(true, StationProgress.COMPLETED_HIDDEN.mayVerifyNetwork)
        assertEquals(true, StationProgress.COMPLETED_HIDDEN.ambiguous)
        assertEquals(true, StationProgress.COMPLETED_HIDDEN.protectBmwRequest)
        assertEquals(true, StationProgress.COMPLETED_HIDDEN.blocksBmwFallback(joining = false, unavailable = false, delivered = false))
        assertEquals(false, StationProgress.COMPLETED_HIDDEN.blocksBmwFallback(joining = false, unavailable = true, delivered = false))
        assertEquals(true, StationProgress.COMPLETED_HIDDEN.blocksBmwFallback(joining = false, unavailable = true, delivered = true))
        assertEquals(null, WifiJoinDiagnostics.visibilityHint(fine = false, location = false, shizukuReady = true))
        assertEquals(CarWifiFailure.LOCATION_DISABLED.message, WifiJoinDiagnostics.visibilityHint(fine = false, location = false, shizukuReady = false))
        assertEquals(CarWifiFailure.SSID_HIDDEN.message, WifiJoinDiagnostics.visibilityHint(fine = false, location = true, shizukuReady = false))
    }

    @Test fun vpnDefaultNetworkClassifiesBindRefusalWithActionableReason() {
        assertEquals(CarWifiFailure.BIND_REFUSED_VPN, CarWifiFailure.classifyBindRefusal(defaultNetworkIsVpn = true))
        assertEquals(CarWifiFailure.BIND_REFUSED, CarWifiFailure.classifyBindRefusal(defaultNetworkIsVpn = false))
        assertEquals(true, CarWifiFailure.isVpnBindRefusalReason(CarWifiFailure.BIND_REFUSED_VPN.message))
        assertEquals(true, CarWifiFailure.isVpnBindRefusalReason("会话异常: ${CarWifiFailure.BIND_REFUSED_VPN.message}"))
        assertEquals(false, CarWifiFailure.isVpnBindRefusalReason(CarWifiFailure.BIND_REFUSED.message))
        assertEquals(false, CarWifiFailure.isVpnBindRefusalReason("其他连接错误"))
    }
}
