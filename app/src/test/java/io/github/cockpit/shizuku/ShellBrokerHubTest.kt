package io.github.cockpit.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ShellBrokerHubTest {

    private class FakeBinder(var alive: Boolean = true)

    @Test
    fun builtInLifecyclePublishesDeathOnceWithoutDuplicateNotification() {
        val builtIn = FakeBinder(alive = true)
        val arbitrator = BrokerArbitrator<FakeBinder>(
            isAlive = { it.alive },
        )

        val s1 = arbitrator.resolve()
        assertEquals(ShellBrokerKind.None, s1.kind)
        assertNull(s1.binder)
        assertFalse(s1.changed)

        val s2 = arbitrator.setBuiltIn(builtIn, pid = 4321, versionCode = 10800)
        assertEquals(ShellBrokerKind.BuiltIn, s2.kind)
        assertSame(builtIn, s2.binder)
        assertEquals(4321, s2.builtInPid)
        assertTrue(s2.changed)

        // BuiltIn dies and business thread calls resolve() BEFORE DeathRecipient arrives
        builtIn.alive = false
        val s3 = arbitrator.resolve()
        assertEquals(ShellBrokerKind.None, s3.kind)
        assertNull(s3.binder)
        assertNull(s3.builtInPid)
        assertTrue(s3.changed)

        // Late DeathRecipient fires afterward: must NOT emit a duplicate notification
        val s4 = arbitrator.onBuiltInDied(builtIn)
        assertEquals(ShellBrokerKind.None, s4.kind)
        assertNull(s4.binder)
        assertFalse(s4.changed)
        assertFalse(arbitrator.resolve().changed)
    }

    @Test
    fun monotonicSnapshotPublisherDropsOutOfOrderStaleSnapshot() {
        val builtIn = FakeBinder(alive = true)
        val arbitrator = BrokerArbitrator<FakeBinder>(
            isAlive = { it.alive },
        )
        var publishedKind: ShellBrokerKind? = null
        var publishedPid: Int? = null
        val publisher = MonotonicSnapshotPublisher<FakeBinder> { snap ->
            publishedKind = snap.kind
            publishedPid = snap.builtInPid
        }

        // Thread A computes built-in snapshot (version 1) and pauses before publishing
        val staleSnap = arbitrator.setBuiltIn(builtIn, pid = 9001, versionCode = 1)
        // Thread B sees built-in death (version 2) and publishes immediately
        builtIn.alive = false
        val newerSnap = arbitrator.onBuiltInDied(builtIn)
        assertTrue(newerSnap.version > staleSnap.version)

        assertEquals(true to false, publisher.publish(newerSnap))
        assertEquals(ShellBrokerKind.None, publishedKind)
        assertNull(publishedPid)

        // Thread A resumes and attempts to publish stale version 1 -> MUST be dropped!
        assertEquals(false to false, publisher.publish(staleSnap))
        assertEquals(ShellBrokerKind.None, publishedKind)
        assertNull(publishedPid)

        // Out-of-order same-binder case: higher version read-only snapshot (changed=false) commits FIRST
        // -> publisher still detects identity change against last committed (None -> BuiltIn)!
        val builtIn2 = FakeBinder(alive = true)
        val snapA = arbitrator.setBuiltIn(builtIn2, pid = 9002, versionCode = 2)
        val snapB = arbitrator.resolve() // higher version, changed=false in arbitrator
        assertFalse(snapB.changed)
        assertEquals(true to true, publisher.publish(snapB))
        assertEquals(ShellBrokerKind.BuiltIn, publishedKind)
        assertEquals(9002, publishedPid)
        assertEquals(false to false, publisher.publish(snapA))
    }

    @Test
    fun rapidBuiltInReplacementIgnoresLateDeathOfPreviousInstance() {
        val first = FakeBinder(alive = true)
        val second = FakeBinder(alive = true)
        val arbitrator = BrokerArbitrator<FakeBinder>(
            isAlive = { it.alive },
        )

        val s1 = arbitrator.setBuiltIn(first, pid = 1001, versionCode = 1)
        assertTrue(s1.changed)

        val s2 = arbitrator.setBuiltIn(second, pid = 2002, versionCode = 2)
        assertTrue(s2.changed)
        assertSame(second, s2.binder)
        assertEquals(2002, s2.builtInPid)

        first.alive = false
        val s3 = arbitrator.onBuiltInDied(first)
        assertFalse(s3.changed)
        assertSame(second, s3.binder)
        assertEquals(2002, s3.builtInPid)

        second.alive = false
        val s4 = arbitrator.onBuiltInDied(second)
        assertTrue(s4.changed)
        assertEquals(ShellBrokerKind.None, s4.kind)
        assertNull(s4.builtInPid)
    }

    @Test
    fun boundedProcessIoDestroysHungStdoutOnTimeoutAndFailsWhenReaderRemainsStuck() {
        val destroyed = AtomicBoolean(false)
        val pipeUnblocked = CountDownLatch(1)

        val timeoutResult = ShizukuTools.runBoundedProcessIO(
            timeoutMs = 80L,
            readStdout = {
                pipeUnblocked.await(3, TimeUnit.SECONDS)
                "partial-out".toByteArray()
            },
            readStderr = { ByteArray(0) },
            waitForTimeout = { false },
            destroy = {
                destroyed.set(true)
                pipeUnblocked.countDown()
            },
            exitValue = { 0 },
        )
        assertTrue(destroyed.get())
        assertEquals(-1, timeoutResult.code)
        assertEquals("partial-out", timeoutResult.out)
        assertTrue(timeoutResult.err.contains("超时"))

        // Even if waitForTimeout returns true, a reader thread stuck past join(500) must NOT return exit=0!
        val stuckDestroyCalled = AtomicBoolean(false)
        val stuckGate = CountDownLatch(1)
        try {
            val stuckResult = ShizukuTools.runBoundedProcessIO(
                timeoutMs = 50L,
                readStdout = {
                    try {
                        stuckGate.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Simulate uninterruptible native read by sleeping briefly before returning
                        Thread.sleep(600L)
                    }
                    ByteArray(0)
                },
                readStderr = { ByteArray(0) },
                waitForTimeout = { true },
                destroy = { stuckDestroyCalled.set(true) },
                exitValue = { 0 },
            )
            assertTrue(stuckDestroyCalled.get())
            assertEquals(-1, stuckResult.code)
            assertTrue(stuckResult.err.contains("管道读取超时"))
        } finally {
            stuckGate.countDown()
        }
    }

    @Test
    fun incompatibleProtocolVersionIsRejectedWithoutReplacingActiveBroker() {
        val liveBuiltIn = FakeBinder(alive = true)
        val staleProtocolBinder = FakeBinder(alive = true)
        val arbitrator = BrokerArbitrator<FakeBinder>(isAlive = { it.alive })
        val initial = arbitrator.setBuiltIn(liveBuiltIn, pid = 4001, versionCode = 10804)
        assertEquals(ShellBrokerKind.BuiltIn, initial.kind)

        fun tryDeliver(protocolVersion: Int, binder: FakeBinder, pid: Int, ver: Int): Boolean {
            if (!ShellBrokerHub.isCompatibleProtocolVersion(protocolVersion)) return false
            arbitrator.setBuiltIn(binder, pid, ver)
            return true
        }

        assertFalse(tryDeliver(0, staleProtocolBinder, pid = 3999, ver = 10803))
        assertFalse(tryDeliver(1, staleProtocolBinder, pid = 3999, ver = 10803))
        assertFalse(tryDeliver(ShellBrokerHub.IPC_PROTOCOL_VERSION + 1, staleProtocolBinder, pid = 4002, ver = 10805))

        val afterReject = arbitrator.resolve()
        assertEquals(ShellBrokerKind.BuiltIn, afterReject.kind)
        assertSame(liveBuiltIn, afterReject.binder)
        assertEquals(4001, afterReject.builtInPid)
        assertFalse(afterReject.changed)

        assertTrue(tryDeliver(ShellBrokerHub.IPC_PROTOCOL_VERSION, staleProtocolBinder, pid = 4003, ver = 10804))
        val afterAccept = arbitrator.resolve()
        assertSame(staleProtocolBinder, afterAccept.binder)
        assertEquals(4003, afterAccept.builtInPid)
    }
}
