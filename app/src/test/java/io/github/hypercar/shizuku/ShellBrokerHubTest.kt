package io.github.hypercar.shizuku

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
    fun prefersBuiltInOverExternalAndFallsBackOnceWithoutDuplicateNotification() {
        val external = FakeBinder(alive = true)
        val builtIn = FakeBinder(alive = true)
        val arbitrator = BrokerArbitrator<FakeBinder>(
            isAlive = { it.alive },
            externalProvider = { external },
        )

        val s1 = arbitrator.resolve()
        assertEquals(ShellBrokerKind.ExternalShizuku, s1.kind)
        assertSame(external, s1.binder)
        assertTrue(s1.changed)

        val s2 = arbitrator.setBuiltIn(builtIn, pid = 4321, versionCode = 10800)
        assertEquals(ShellBrokerKind.BuiltIn, s2.kind)
        assertSame(builtIn, s2.binder)
        assertEquals(4321, s2.builtInPid)
        assertTrue(s2.changed)

        // BuiltIn dies and business thread calls resolve() BEFORE DeathRecipient arrives
        builtIn.alive = false
        val s3 = arbitrator.resolve()
        assertEquals(ShellBrokerKind.ExternalShizuku, s3.kind)
        assertSame(external, s3.binder)
        assertNull(s3.builtInPid)
        assertTrue(s3.changed)

        // Late DeathRecipient fires afterward: must NOT emit a duplicate notification
        val s4 = arbitrator.onBuiltInDied(builtIn)
        assertEquals(ShellBrokerKind.ExternalShizuku, s4.kind)
        assertSame(external, s4.binder)
        assertFalse(s4.changed)

        external.alive = false
        val s5 = arbitrator.resolve()
        assertEquals(ShellBrokerKind.None, s5.kind)
        assertNull(s5.binder)
        assertTrue(s5.changed)
        assertFalse(arbitrator.resolve().changed)
    }

    @Test
    fun monotonicSnapshotPublisherDropsOutOfOrderStaleSnapshot() {
        val external = FakeBinder(alive = true)
        val builtIn = FakeBinder(alive = true)
        val arbitrator = BrokerArbitrator<FakeBinder>(
            isAlive = { it.alive },
            externalProvider = { external },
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

        assertEquals(true to true, publisher.publish(newerSnap))
        assertEquals(ShellBrokerKind.ExternalShizuku, publishedKind)
        assertNull(publishedPid)

        // Thread A resumes and attempts to publish stale version 1 -> MUST be dropped!
        assertEquals(false to false, publisher.publish(staleSnap))
        assertEquals(ShellBrokerKind.ExternalShizuku, publishedKind)
        assertNull(publishedPid)

        // Out-of-order same-binder case: higher version read-only snapshot (changed=false) commits FIRST
        // -> publisher still detects identity change against last committed (ExternalShizuku -> BuiltIn)!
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
            externalProvider = { null },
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
}
