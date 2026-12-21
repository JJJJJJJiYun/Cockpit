package io.github.cockpit.bluetooth

import android.bluetooth.BluetoothClass.Device
import android.bluetooth.BluetoothDevice
import io.github.cockpit.bluetooth.CarTargetPolicy.Peer
import org.junit.Assert.*
import org.junit.Test

class CarTargetPolicyTest {
    private val bmw = "AA:BB:CC:DD:EE:01"
    private val diplay = "AA:BB:CC:DD:EE:02"
    private val headset = "AA:BB:CC:DD:EE:03"

    private fun scan(
        acl: String?,
        peers: List<Peer>,
        at: Long = 0L,
        current: () -> Boolean = { true },
        probe: (String) -> Boolean = { false },
    ): Sequence<String> {
        val byAddress = peers.associateBy { it.address }
        return CarTargetPolicy.automaticOutgoingCandidates(acl, peers.map { it.address }, at, current, byAddress::getValue, probe)
    }

    private fun ready(acl: String?, bonded: List<String>, hasIap2: (String) -> Boolean): List<String> =
        scan(acl, bonded.map { Peer(it, hasIap2(it)) }).toList()

    @Test fun clearingBmwTargetAllowsDiPlayEvenWhenOldAclArrivesAgain() {
        val bonded = listOf(diplay, bmw, headset)
        val services = setOf(diplay)
        assertTrue(CarTargetPolicy.matchesSelectedBond(bmw, bmw, bonded = true))
        assertEquals(listOf(bmw, diplay), ready(bmw, bonded) { it in services })
        assertTrue(CarTargetPolicy.acceptsIncoming(null, diplay))
        assertFalse(CarTargetPolicy.acceptsIncoming(bmw, diplay))
    }

    @Test fun onlyTheSelectedCarsCompletedSystemBondCanWakeItsOutboundDial() {
        assertTrue(CarTargetPolicy.matchesSelectedBond(bmw.lowercase(), bmw, bonded = true))
        assertFalse(CarTargetPolicy.matchesSelectedBond(bmw, bmw, bonded = false))
        assertFalse(CarTargetPolicy.matchesSelectedBond(bmw, diplay, bonded = true))
        assertFalse(CarTargetPolicy.matchesSelectedBond(bmw, null, bonded = true))
        assertFalse(CarTargetPolicy.matchesSelectedBond(null, bmw, bonded = true))
        assertTrue(CarTargetPolicy.acceptsIncoming(bmw, bmw.lowercase()))
        assertFalse(CarTargetPolicy.acceptsIncoming(bmw, diplay))
    }

    @Test fun automaticWithoutAclIncludesOnlyIap2Devices() {
        assertEquals(listOf(diplay), ready(null, listOf(headset, diplay)) { it == diplay })
    }

    @Test fun staleAclCannotInventAnUnpairedCandidate() {
        assertEquals(listOf(diplay), ready(bmw, listOf(headset, diplay)) { it == diplay })
    }

    @Test fun headsetCannotUseAccessoryUuidOrAclToWakeOrDial() {
        val accessories = listOf(
            Peer(headset, true, name = "Razer BlackShark V2 HS BT"),
            Peer("unnamed", true, deviceClass = Device.AUDIO_VIDEO_HEADPHONES),
            Peer("wearable", false, deviceClass = Device.AUDIO_VIDEO_WEARABLE_HEADSET),
            Peer("other", false, name = "无线耳机"),
            Peer("buds", true, name = "Galaxy Buds3", deviceClass = Device.AUDIO_VIDEO_HANDSFREE),
            Peer("misclassified", true, name = "AirPods Pro", deviceClass = Device.AUDIO_VIDEO_CAR_AUDIO),
            Peer("tws", true, name = "TWS-01"),
        )
        for (peer in accessories) {
            assertFalse(CarTargetPolicy.acceptsAcl(null, peer.address, peer.name, false, true, peer.deviceClass))
            assertTrue(scan(peer.address, accessories, 0) { error("headset SDP") }.none())
        }
        assertTrue(scan(null, listOf(Peer("LE", false, type = BluetoothDevice.DEVICE_TYPE_LE)), 0) {
            error("LE SDP")
        }.none())
    }

    @Test fun knownAndExplicitCarsSurviveMisreportedClassAndHandsFreeIsNotAHeadset() {
        val misreported = Device.AUDIO_VIDEO_WEARABLE_HEADSET
        assertTrue(CarTargetPolicy.acceptsAcl(null, bmw, "BMW", true, false, misreported))
        assertTrue(CarTargetPolicy.acceptsAcl(diplay, diplay, "Receiver", false, false, misreported))
        val plan = scan(bmw, listOf(
            Peer(diplay, true, deviceClass = Device.AUDIO_VIDEO_HANDSFREE),
            Peer(bmw, false, knownCar = true, deviceClass = misreported),
        ), 0)
        assertEquals(listOf(bmw, diplay), plan.toList())
    }

    @Test fun cachedCarDialsBeforeAnySlowSdpAndOneProbeIsLazy() {
        val unknown = (1..20).map { Peer("unknown$it", false) }
        val probes = mutableListOf<String>()
        val sequence = scan(null, unknown +
            Peer("Tucson", false, deviceClass = Device.AUDIO_VIDEO_CAR_AUDIO) + Peer(diplay, true), 0) {
            probes.add(it)
        }.iterator()
        assertEquals(diplay, sequence.next())
        assertTrue(probes.isEmpty())
        assertEquals("Tucson", sequence.next())
        assertFalse(sequence.hasNext())
        assertEquals(listOf("Tucson"), probes)
        assertTrue(scan(null, listOf(Peer(bmw, true)) + unknown, 0) { probes.add(it); false }.toList() == listOf(bmw))
        assertEquals(2, probes.size)
    }

    @Test fun staleMissCannotStarveLaterPeersAndNewCacheWinsImmediately() {
        val old = Peer(bmw, false, knownCar = true, lastMiss = 1)
        assertTrue(scan(null, listOf(old), 10_000) { error("cached miss") }.none())
        assertEquals(bmw, scan(null, listOf(old), 10_001) { true }.single())
        assertEquals(diplay, scan(null, listOf(old, Peer(diplay, false)), 10_001) { true }.single())
        assertEquals(bmw, scan(null, listOf(old.copy(cachedIap2 = true)), 2).single())
    }

    @Test fun inboundOrSelectionChangeCancelsPendingAndLateSdp() {
        val peers = listOf(Peer(diplay, false), Peer(bmw, false))
        assertTrue(scan(null, peers, 0, { false }) { error("stale probe") }.none())
        var current = true
        assertTrue(scan(null, peers, 0, { current }) { current = false; true }.none())
    }

    @Test fun newAclPreemptsLongScanAndDialsBeforeReadingUnrelatedMetadata() {
        val bonds = List(200) { "device$it" } + bmw
        var acl: String? = null
        val probes = mutableListOf<String>()
        val original = CarTargetPolicy.automaticOutgoingCandidates(null, bonds, 0, { acl == null },
            { Peer(it, false) }, { probes.add(it); acl = bmw; false })
        assertTrue(original.none())
        assertEquals(1, probes.size)
        val next = CarTargetPolicy.automaticOutgoingCandidates(acl, bonds, 1, { true },
            { assertEquals(bmw, it); Peer(it, false) }, { error("ACL should dial immediately") })
        assertEquals(bmw, next.first())
    }

    @Test fun automaticWakeRecognisesDiPlayByServiceOrPriorCarPlayConnection() {
        assertTrue(CarTargetPolicy.acceptsAcl(null, diplay, "Xiaomi phone", false, true))
        assertTrue(CarTargetPolicy.acceptsAcl(null, diplay, "Xiaomi phone", true, false))
        assertFalse(CarTargetPolicy.acceptsAcl(null, headset, "Headset", false, false))
        assertTrue(CarTargetPolicy.acceptsAcl(null, bmw, "BMW 1234", false, false))
    }

    @Test fun explicitBmwStillRejectsOtherKnownOrAdvertisedReceivers() {
        assertFalse(CarTargetPolicy.acceptsAcl(bmw, diplay, "DiPlay", true, true))
        assertTrue(CarTargetPolicy.acceptsAcl(bmw, bmw.lowercase(), "BMW", false, false))
    }

    @Test fun missingNameDoesNotHideASelectedKnownOrServiceIdentifiedCar() {
        assertTrue(CarTargetPolicy.acceptsAcl(bmw, bmw.lowercase(), null, false, false))
        assertTrue(CarTargetPolicy.acceptsAcl(null, diplay, null, true, false))
        assertTrue(CarTargetPolicy.acceptsAcl(null, diplay, null, false, true))
        assertFalse(CarTargetPolicy.acceptsAcl(bmw, diplay, null, true, true))
        assertFalse(CarTargetPolicy.acceptsAcl(null, headset, null, false, false))
    }

    @Test fun autoServiceWakeInterruptsPendingScanForNewDeviceAndDefersActiveProbe() {
        var wakes = 0
        val wake = io.github.cockpit.iap2.AutoServiceWake { wakes++ }
        val activeLatch = java.util.concurrent.CountDownLatch(1)
        wake.begin(headset, activeLatch::countDown)
        // 正在探测的设备收到 UUID 时等待其自然收尾，不提前打断其阻塞锁存器。
        wake.report(headset)
        assertEquals(0, wakes)
        assertEquals(1L, activeLatch.count)
        wake.finish(found = true)
        assertEquals(0, wakes)

        // 另一台设备在 SDP 阻塞等待中途报告 UUID 时，必须先置取消标记再打断 latch，
        // 即使唤醒线程抢先恢复（或通过 close() 结束）也必看到 cancelled=true 而不会写入负缓存。
        val blockedLatch = java.util.concurrent.CountDownLatch(1)
        val probeStarted = java.util.concurrent.CountDownLatch(1)
        val probeCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Pair<Boolean, Boolean>> {
                wake.begin(diplay) {
                    probeCancelled.set(true)
                    blockedLatch.countDown()
                }
                probeStarted.countDown()
                val released = blockedLatch.await(2_500L, java.util.concurrent.TimeUnit.MILLISECONDS)
                released to probeCancelled.get()
            }
            assertTrue(probeStarted.await(1, java.util.concurrent.TimeUnit.SECONDS))
            wake.report(bmw)
            val (released, sawCancelled) = future.get(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertTrue("other device UUID must immediately release blocked SDP latch", released)
            assertTrue("woken probe must observe probeCancelled=true before caching negative result", sawCancelled)
            assertEquals(1, wakes)
            wake.finish(found = false)
            assertEquals(bmw, wake.close())

            // close() 也必须置 probeCancelled=true 并释放阻塞等待，不依赖 wake() 信号。
            val closeWake = io.github.cockpit.iap2.AutoServiceWake { fail("close must not trigger wake") }
            val closeLatch = java.util.concurrent.CountDownLatch(1)
            val closeCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            val closeStarted = java.util.concurrent.CountDownLatch(1)
            val closeFuture = executor.submit<Boolean> {
                closeWake.begin(diplay) {
                    closeCancelled.set(true)
                    closeLatch.countDown()
                }
                closeStarted.countDown()
                closeLatch.await(2_500L, java.util.concurrent.TimeUnit.MILLISECONDS) && closeCancelled.get()
            }
            assertTrue(closeStarted.await(1, java.util.concurrent.TimeUnit.SECONDS))
            closeWake.close()
            assertTrue(closeFuture.get(500, java.util.concurrent.TimeUnit.MILLISECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun bmwFallbackCandidateExemptsKnownBmwRejectsHeadsetLeAndNonBmwCars() {
        val misreportedHeadset = Device.AUDIO_VIDEO_WEARABLE_HEADSET
        // 已配对宝马即使类别误报为耳麦也必须豁免放行。
        assertTrue(CarTargetPolicy.isBmwFallbackCandidate("BMW 16194", knownCar = true, misreportedHeadset, BluetoothDevice.DEVICE_TYPE_CLASSIC))
        // 未配对耳麦（即使名字含 BMW）与纯 LE 设备必须被拦截。
        assertFalse(CarTargetPolicy.isBmwFallbackCandidate("BMW 16194", knownCar = false, misreportedHeadset, BluetoothDevice.DEVICE_TYPE_CLASSIC))
        assertFalse(CarTargetPolicy.isBmwFallbackCandidate("BMW 16194", knownCar = true, Device.AUDIO_VIDEO_CAR_AUDIO, BluetoothDevice.DEVICE_TYPE_LE))
        // 已配对非宝马车机不得混入宝马 CAFF 兜底候选。
        assertFalse(CarTargetPolicy.isBmwFallbackCandidate("Audi MMI", knownCar = true, Device.AUDIO_VIDEO_CAR_AUDIO, BluetoothDevice.DEVICE_TYPE_CLASSIC))
    }
}
