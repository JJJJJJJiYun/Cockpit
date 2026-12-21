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
            assertFalse("non-feedback peer close should not skip pinned AP for $reason", decision.skipPinnedApOnNextJoin)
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
        assertTrue(decision.skipPinnedApOnNextJoin)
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
            assertFalse("profile=$profileId should not skip pinned AP", feedbackFailed.skipPinnedApOnNextJoin)
            assertEquals("控制保活超时断连（车机 RTSP 疑似卡死）", feedbackFailed.wifiLeaseResetCause)
        }
    }

    @Test
    fun pinnedApSkipWindowScopesToPeerRespectsTtlAndClearsOnBind() {
        val window = BmwPeerDisconnectPolicy.PinnedApSkipWindow(ttlMs = 120_000L)
        val bmw = "9C:DF:03:7F:1D:2B"
        val other = "AA:BB:CC:DD:EE:FF"

        assertFalse(window.shouldSkip(bmw, 1_000L))

        window.arm(bmw, 10_000L)
        // 缓存抢跑与现场入网共享同一短窗口，重复查询在成功绑定前不会误消费。
        assertTrue(window.shouldSkip(bmw.lowercase(), 10_000L))
        assertTrue(window.shouldSkip(bmw, 130_000L))
        assertTrue(window.shouldSkip(null, 50_000L))
        assertFalse(window.shouldSkip(other, 50_000L))

        // 超过 120s TTL 自动失效且清零。
        assertFalse(window.shouldSkip(bmw, 130_001L))
        assertFalse(window.shouldSkip(bmw, 130_000L))

        // 成功绑定或手动断开后 clear() 立即恢复正常 5GHz 定向秒连。
        window.arm(bmw, 200_000L)
        assertTrue(window.shouldSkip(bmw, 210_000L))
        window.clear()
        assertFalse(window.shouldSkip(bmw, 210_001L))
    }

    @Test
    fun pinnedApSkipWindowPreservesCarIsolationForReconnectBudgetRetryKeys() {
        val window = BmwPeerDisconnectPolicy.PinnedApSkipWindow(ttlMs = 120_000L)
        val bmwA = "9C:DF:03:7F:1D:2B"
        val bmwB = "9C:DF:03:7F:1D:99"
        val retryKeyA = ReconnectBudget.receiverForRetry(HeadUnitProfiles.BMW_ID85.id, bmwA, null, null, null)

        window.arm(retryKeyA, 1_000L)
        assertTrue(window.shouldSkip(bmwA, 2_000L))
        assertTrue(window.shouldSkip(bmwA.lowercase(), 2_000L))
        assertFalse("must not leak skip window to another BMW ID8.5 car", window.shouldSkip(bmwB, 2_000L))

        // 即使遇到未知自定义键，也不得退化为 null 匹配任意车机。
        window.arm("custom-receiver-a", 10_000L)
        assertTrue(window.shouldSkip("CUSTOM-RECEIVER-A", 11_000L))
        assertFalse(window.shouldSkip(bmwB, 11_000L))
    }
}
