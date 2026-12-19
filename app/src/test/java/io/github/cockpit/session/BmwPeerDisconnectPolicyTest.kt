package io.github.cockpit.session

import io.github.cockpit.headunit.HeadUnitProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BmwPeerDisconnectPolicyTest {

    @Test
    fun bmwPeerCloseReleasesWifiLeaseAndSuppressesAutoReconnect() {
        val peerReasons = listOf(
            "事件通道关闭",
            "控制通道关闭",
            "车机主动结束",
            "车机请求结束，应答未完成",
        )
        for (reason in peerReasons) {
            val decision = BmwPeerDisconnectPolicy.decide(
                profileId = HeadUnitProfiles.BMW_ID85.id,
                reason = reason,
                graceful = false,
                wifiLost = false,
            )
            assertTrue("expected wifi reset for $reason", decision.forceResetWifiLease)
            assertTrue("expected reconnect suppression for $reason", decision.suppressAutoReconnect)
            assertEquals("宝马车机主动关闭通道（$reason）", decision.wifiLeaseResetCause)
        }
    }

    @Test
    fun bmwFeedbackFailedReleasesWifiLeaseWithKeepaliveCauseAndSuppressesAutoReconnect() {
        val decision = BmwPeerDisconnectPolicy.decide(
            profileId = HeadUnitProfiles.BMW_ID85.id,
            reason = "控制保活失败",
            graceful = false,
            wifiLost = false,
        )
        assertTrue(decision.forceResetWifiLease)
        assertTrue(decision.suppressAutoReconnect)
        assertEquals("控制保活超时断连（车机 RTSP 疑似卡死）", decision.wifiLeaseResetCause)
    }

    @Test
    fun bmwConfirmedWifiLossKeepsWifiLossRetryPathIntact() {
        val eventClosed = BmwPeerDisconnectPolicy.decide(
            profileId = HeadUnitProfiles.BMW_ID85.id,
            reason = "事件通道关闭",
            graceful = false,
            wifiLost = true,
        )
        assertFalse(eventClosed.forceResetWifiLease)
        assertFalse(eventClosed.suppressAutoReconnect)
        assertNull(eventClosed.wifiLeaseResetCause)

        val networkLost = BmwPeerDisconnectPolicy.decide(
            profileId = HeadUnitProfiles.BMW_ID85.id,
            reason = "车机局域网请求丢失",
            graceful = false,
            wifiLost = true,
        )
        assertFalse(networkLost.forceResetWifiLease)
        assertFalse(networkLost.suppressAutoReconnect)
        assertNull(networkLost.wifiLeaseResetCause)

        val feedbackFailedOnWifiLoss = BmwPeerDisconnectPolicy.decide(
            profileId = HeadUnitProfiles.BMW_ID85.id,
            reason = "控制保活失败",
            graceful = false,
            wifiLost = true,
        )
        assertTrue(feedbackFailedOnWifiLoss.forceResetWifiLease)
        assertFalse(feedbackFailedOnWifiLoss.suppressAutoReconnect)
        assertEquals("控制保活超时断连（车机 RTSP 疑似卡死）", feedbackFailedOnWifiLoss.wifiLeaseResetCause)
    }

    @Test
    fun bmwGracefulStopAndNonPeerReasonsKeepExistingBehavior() {
        val graceful = BmwPeerDisconnectPolicy.decide(
            profileId = HeadUnitProfiles.BMW_ID85.id,
            reason = "事件通道关闭",
            graceful = true,
            wifiLost = false,
        )
        assertFalse(graceful.forceResetWifiLease)
        assertFalse(graceful.suppressAutoReconnect)
        assertNull(graceful.wifiLeaseResetCause)

        val other = BmwPeerDisconnectPolicy.decide(
            profileId = HeadUnitProfiles.BMW_ID85.id,
            reason = "用户断开当前会话",
            graceful = false,
            wifiLost = false,
        )
        assertFalse(other.forceResetWifiLease)
        assertFalse(other.suppressAutoReconnect)
        assertNull(other.wifiLeaseResetCause)
    }

    @Test
    fun nonBmwProfilesRemainUnchanged() {
        val otherProfiles = listOf(
            HeadUnitProfiles.BMW_ID6.id,
            HeadUnitProfiles.LINCOLN_ID,
            HeadUnitProfiles.TOYOTA_WILDLANDER_ID,
            HeadUnitProfiles.MOTORCYCLE_ID,
        )
        for (profileId in otherProfiles) {
            val eventClosed = BmwPeerDisconnectPolicy.decide(
                profileId = profileId,
                reason = "事件通道关闭",
                graceful = false,
                wifiLost = false,
            )
            assertFalse("profile=$profileId should not reset wifi on event close", eventClosed.forceResetWifiLease)
            assertFalse("profile=$profileId should not suppress reconnect", eventClosed.suppressAutoReconnect)
            assertNull(eventClosed.wifiLeaseResetCause)

            val feedbackFailed = BmwPeerDisconnectPolicy.decide(
                profileId = profileId,
                reason = "控制保活失败",
                graceful = false,
                wifiLost = false,
            )
            assertTrue("profile=$profileId should still reset wifi on feedback fail", feedbackFailed.forceResetWifiLease)
            assertFalse("profile=$profileId should not suppress reconnect on feedback fail", feedbackFailed.suppressAutoReconnect)
            assertEquals("控制保活超时断连（车机 RTSP 疑似卡死）", feedbackFailed.wifiLeaseResetCause)
        }
    }
}
