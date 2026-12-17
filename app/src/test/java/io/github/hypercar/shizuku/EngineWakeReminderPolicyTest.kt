package io.github.hypercar.shizuku

import io.github.hypercar.shizuku.adb.EngineTileKind
import io.github.hypercar.shizuku.adb.EngineWakeReminderPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineWakeReminderPolicyTest {

    @Test
    fun bootReminderOnlyTriggersWhenPairedAndNotAuthorizedReady() {
        assertTrue(EngineWakeReminderPolicy.shouldNotifyOnBoot(internalAdbPaired = true, isAuthorizedReady = false))
        assertFalse(EngineWakeReminderPolicy.shouldNotifyOnBoot(internalAdbPaired = true, isAuthorizedReady = true))
        assertFalse(EngineWakeReminderPolicy.shouldNotifyOnBoot(internalAdbPaired = false, isAuthorizedReady = false))
        assertFalse(EngineWakeReminderPolicy.shouldNotifyOnBoot(internalAdbPaired = false, isAuthorizedReady = true))
    }

    @Test
    fun carAclReminderEnforcesCooldownAndAuthorizedReadiness() {
        val cooldown = EngineWakeReminderPolicy.DEFAULT_CAR_ACL_COOLDOWN_MS
        assertTrue(
            EngineWakeReminderPolicy.shouldNotifyOnCarAcl(
                internalAdbPaired = true,
                isAuthorizedReady = false,
                nowMs = 10_000L,
                lastNotifiedMs = 0L,
            ),
        )
        assertFalse(
            EngineWakeReminderPolicy.shouldNotifyOnCarAcl(
                internalAdbPaired = true,
                isAuthorizedReady = false,
                nowMs = 10_000L + cooldown - 1L,
                lastNotifiedMs = 10_000L,
            ),
        )
        assertTrue(
            EngineWakeReminderPolicy.shouldNotifyOnCarAcl(
                internalAdbPaired = true,
                isAuthorizedReady = false,
                nowMs = 10_000L + cooldown,
                lastNotifiedMs = 10_000L,
            ),
        )
        assertFalse(
            EngineWakeReminderPolicy.shouldNotifyOnCarAcl(
                internalAdbPaired = true,
                isAuthorizedReady = true,
                nowMs = 500_000L,
                lastNotifiedMs = 0L,
            ),
        )
        assertFalse(
            EngineWakeReminderPolicy.shouldNotifyOnCarAcl(
                internalAdbPaired = false,
                isAuthorizedReady = false,
                nowMs = 500_000L,
                lastNotifiedMs = 0L,
            ),
        )
    }

    @Test
    fun tileStateRespectsAuthorizationAndUnauthorizedExternalShizuku() {
        val builtIn = EngineWakeReminderPolicy.resolveTileState(
            brokerKind = ShellBrokerKind.BuiltIn,
            isAuthorizedReady = true,
            internalAdbPaired = true,
            isBusy = false,
        )
        assertEquals(EngineTileKind.ACTIVE, builtIn.kind)
        assertEquals("内置已就绪", builtIn.subtitle)

        val externalGranted = EngineWakeReminderPolicy.resolveTileState(
            brokerKind = ShellBrokerKind.ExternalShizuku,
            isAuthorizedReady = true,
            internalAdbPaired = false,
            isBusy = false,
        )
        assertEquals(EngineTileKind.ACTIVE, externalGranted.kind)
        assertEquals("Shizuku 已就绪", externalGranted.subtitle)

        // 外部 Shizuku Binder 存活但未授权：绝不能误判为 ACTIVE
        val externalNotGrantedUnpaired = EngineWakeReminderPolicy.resolveTileState(
            brokerKind = ShellBrokerKind.ExternalShizuku,
            isAuthorizedReady = false,
            internalAdbPaired = false,
            isBusy = false,
        )
        assertEquals(EngineTileKind.INACTIVE, externalNotGrantedUnpaired.kind)
        assertEquals("Shizuku 待授权", externalNotGrantedUnpaired.subtitle)

        val externalNotGrantedPaired = EngineWakeReminderPolicy.resolveTileState(
            brokerKind = ShellBrokerKind.ExternalShizuku,
            isAuthorizedReady = false,
            internalAdbPaired = true,
            isBusy = false,
        )
        assertEquals(EngineTileKind.INACTIVE, externalNotGrantedPaired.kind)
        assertEquals("需唤醒", externalNotGrantedPaired.subtitle)

        val busy = EngineWakeReminderPolicy.resolveTileState(
            brokerKind = ShellBrokerKind.None,
            isAuthorizedReady = false,
            internalAdbPaired = true,
            isBusy = true,
        )
        assertEquals(EngineTileKind.BUSY, busy.kind)
        assertEquals("正在唤醒…", busy.subtitle)

        val unpaired = EngineWakeReminderPolicy.resolveTileState(
            brokerKind = ShellBrokerKind.None,
            isAuthorizedReady = false,
            internalAdbPaired = false,
            isBusy = false,
        )
        assertEquals(EngineTileKind.INACTIVE, unpaired.kind)
        assertEquals("需先配对", unpaired.subtitle)
    }

    @Test
    fun staleWakeFailureIsSuppressedWhenReadyOrSuperseded() {
        assertTrue(
            EngineWakeReminderPolicy.shouldPostWakeFailure(
                isAuthorizedReady = false,
                currentWakeSeq = 3L,
                requestWakeSeq = 3L,
            ),
        )
        assertFalse(
            EngineWakeReminderPolicy.shouldPostWakeFailure(
                isAuthorizedReady = true,
                currentWakeSeq = 3L,
                requestWakeSeq = 3L,
            ),
        )
        assertFalse(
            EngineWakeReminderPolicy.shouldPostWakeFailure(
                isAuthorizedReady = false,
                currentWakeSeq = 4L,
                requestWakeSeq = 3L,
            ),
        )
    }
}
