package io.github.cockpit.shizuku.server

import io.github.cockpit.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class ServerIdentityAndRegistryTest {

    private class FakeBinder(var alive: Boolean = true)
    private class FakeConn(val id: String)
    private class FakeDeath(val id: String)
    private class FakeProcess(val id: String)

    @Test
    fun identityVerifierEnforcesSecondaryUserUidFixedPackageAndContinuousApkPath() {
        val secondaryUid = 1_010_250 // userId = 10
        val validSecondary = VerifiedAppIdentity(
            packageName = BuildConfig.APPLICATION_ID,
            userId = 10,
            uid = secondaryUid,
            sourceDir = "/data/app/cockpit/base.apk",
            nativeLibraryDir = "/data/app/cockpit/lib/arm64",
        )
        assertNotNull(ServerIdentityVerifier.verify(secondaryUid, validSecondary, "/data/app/cockpit/base.apk"))
        assertEquals(
            "/data/app/cockpit/lib/arm64${File.pathSeparator}/data/app/cockpit/base.apk!/lib/arm64-v8a",
            validSecondary.buildNativeLibraryPath(),
        )

        // Blank expectedApkPath must fail closed
        assertNull(ServerIdentityVerifier.verify(secondaryUid, validSecondary, ""))

        // APK path changed after app update -> startup verify rejects, while runtime classify recognizes UpgradedApk
        val updatedApk = validSecondary.copy(sourceDir = "/data/app/cockpit-v2/base.apk")
        assertNull(ServerIdentityVerifier.verify(secondaryUid, updatedApk, "/data/app/cockpit/base.apk"))
        assertEquals(
            HostIdentityCheck.UpgradedApk(updatedApk),
            ServerIdentityVerifier.classify(secondaryUid, updatedApk, "/data/app/cockpit/base.apk"),
        )
        assertEquals(
            HostIdentityCheck.SameApk(validSecondary),
            ServerIdentityVerifier.classify(secondaryUid, validSecondary, "/data/app/cockpit/base.apk"),
        )
        assertEquals(
            HostIdentityCheck.Missing,
            ServerIdentityVerifier.classify(secondaryUid, null, "/data/app/cockpit/base.apk"),
        )

        // User 0 resolved UID must be rejected when secondary user requested startup
        val userZeroMismatch = validSecondary.copy(userId = 0, uid = 10_250)
        assertNull(ServerIdentityVerifier.verify(secondaryUid, userZeroMismatch, "/data/app/cockpit/base.apk"))
        assertEquals(
            HostIdentityCheck.Invalid,
            ServerIdentityVerifier.classify(secondaryUid, userZeroMismatch, "/data/app/cockpit/base.apk"),
        )

        // Foreign package name must be rejected
        val foreignPkg = validSecondary.copy(packageName = "com.evil.spoof")
        assertNull(ServerIdentityVerifier.verify(secondaryUid, foreignPkg, "/data/app/cockpit/base.apk"))
        assertEquals(
            HostIdentityCheck.Invalid,
            ServerIdentityVerifier.classify(secondaryUid, foreignPkg, "/data/app/cockpit/base.apk"),
        )
    }

    @Test
    fun missingIdentityGraceToleratesTransientUpgradeSwapAndExitsOnSustainedUninstall() {
        val grace = MissingIdentityGrace(maxConsecutiveMissing = 4)
        assertFalse(grace.onMissing())
        assertFalse(grace.onMissing())
        assertFalse(grace.onMissing())
        // Package reappears after upgrade swap -> counter resets
        grace.reset()
        assertFalse(grace.onMissing())
        assertFalse(grace.onMissing())
        assertFalse(grace.onMissing())
        // 4th consecutive missing check triggers uninstall shutdown
        assertTrue(grace.onMissing())
    }

    @Test
    fun reexecShellCommandPassesNewApkUidSelfVersionAndQuotesSpecialChars() {
        val apkPath = "/data/app/~~a'b==/io.github.cockpit-v2/base.apk"
        val cmd = CockpitShellServer.buildReexecShellCommand(appUid = 1_010_250, newApkPath = apkPath)
        assertTrue(cmd.contains("setsid sh -c"))
        assertTrue(cmd.contains("nohup sh -c"))
        assertTrue(cmd.contains("--uid=1010250"))
        assertTrue(cmd.contains("--ver=0"))
        assertTrue(cmd.contains("cockpit_shell_u10.log"))
        assertTrue(cmd.contains(CockpitShellServer::class.java.name))
        assertEquals("'a'\"'\"'b'", CockpitShellServer.posixShellQuote("a'b"))
    }

    @Test
    fun userServiceRegistryIsolatesGenerationsRebindsCarriedConnsAndDestroysChildProcesses() {
        val registry = UserServiceRegistry<FakeBinder, FakeConn, FakeDeath, FakeProcess>(
            isAlive = { it.alive },
            connectionKey = { it.id },
        )

        val c1 = FakeConn("c1")
        val add1 = registry.add("spike", 100, "SpikeShellService", "spike", c1) { "tok-1" }
        assertEquals("tok-1", add1.spawnToken)
        assertEquals(1L, add1.entry.generation)
        assertTrue(registry.setConnectionDeath("spike", 1L, c1, FakeDeath("dc1-g1")))
        val proc1 = FakeProcess("proc-g1")
        assertTrue(registry.registerSpawnedProcess("spike", 1L, proc1))

        // Unknown token must fail explicitly without touching gen 1
        val badAttach = registry.attach("wrong-token", FakeBinder()) { FakeDeath("s-bad") }
        assertTrue(badAttach is UserServiceRegistry.AttachResult.Rejected)

        // Valid token attaches gen 1
        val b1 = FakeBinder(alive = true)
        val okAttach = registry.attach("tok-1", b1) { FakeDeath("s1") }
        assertTrue(okAttach is UserServiceRegistry.AttachResult.Attached)

        // b1 dies BEFORE its death callback runs; c2 triggers a new add() -> gen 2, c1 carried for death rebind
        b1.alive = false
        val c2 = FakeConn("c2")
        val add2 = registry.add("spike", 100, "SpikeShellService", "spike", c2) { "tok-2" }
        assertEquals(2L, add2.entry.generation)
        assertEquals("tok-2", add2.spawnToken)
        assertEquals(proc1, add2.staleProcessToDestroy)
        assertEquals(1, add2.carriedConnectionsToRebind.size)
        assertEquals("dc1-g1", add2.carriedConnectionsToRebind[0].second?.id)
        // Stale gen 1 death registration must be rejected
        assertFalse(registry.setConnectionDeath("spike", 1L, c2, FakeDeath("stale")))
        assertTrue(registry.setConnectionDeath("spike", 2L, c2, FakeDeath("dc2-g2")))
        val proc2 = FakeProcess("proc-g2")
        assertTrue(registry.registerSpawnedProcess("spike", 2L, proc2))

        // Late death callback for gen 1 arrives -> must NOT touch gen 2!
        val (lateDrop, lateProc) = registry.onServiceDied("spike", generation = 1L, binder = b1)
        assertTrue(lateDrop.isEmpty())
        assertNull(lateProc)

        // Failed attach (linkToDeath returns null) must atomically remove gen 2 AND return proc2 + connections!
        val failedAttach = registry.attach("tok-2", FakeBinder(alive = true)) { null }
        assertTrue(failedAttach is UserServiceRegistry.AttachResult.Rejected)
        val rejected = failedAttach as UserServiceRegistry.AttachResult.Rejected
        assertEquals(proc2, rejected.processToDestroy)
        assertEquals(2, rejected.droppedConnections.size)

        // Stuck pending spawn timeout clears record AND returns real child process handle to destroy
        val c3 = FakeConn("c3")
        val add3 = registry.add("map-u0", 100, "SpikeShellService", "spike_map", c3) { "tok-3" }
        val proc3 = FakeProcess("proc-g3")
        assertTrue(registry.registerSpawnedProcess("map-u0", add3.entry.generation, proc3))
        val timedOut = registry.onPendingFailedOrTimedOut("tok-3")
        assertNotNull(timedOut)
        assertEquals(proc3, timedOut!!.third)
        assertEquals(1, timedOut.second.size)
        assertTrue(registry.attach("tok-3", FakeBinder()) { FakeDeath("late") } is UserServiceRegistry.AttachResult.Rejected)
    }

    @Test
    fun singletonFileLockFailsClosedOnContentionAndUnwritablePath() {
        val tmpDir = Files.createTempDirectory("cockpit-singleton-test").toFile()
        try {
            val lockFile = File(tmpDir, "cockpit_shell_u0.lock")
            val pidFile = File(tmpDir, "cockpit_shell_u0.pid")

            val firstLock = SingletonFileLock.acquire(
                lockFile = lockFile,
                pidFile = pidFile,
                myPid = 12345,
                terminatePrevious = {},
                waitLimitMs = 150L,
            )
            try {
                // Second concurrent acquire while firstLock is held must fail closed with IOException!
                try {
                    SingletonFileLock.acquire(
                        lockFile = lockFile,
                        pidFile = pidFile,
                        myPid = 54321,
                        terminatePrevious = {},
                        sleepMs = { Thread.sleep(20L) },
                        waitLimitMs = 120L,
                    )
                    fail("Expected IOException when singleton lock is already held")
                } catch (_: IOException) {
                }
            } finally {
                firstLock.close()
            }

            // Once released, next acquire succeeds cleanly
            SingletonFileLock.acquire(
                lockFile = lockFile,
                pidFile = pidFile,
                myPid = 54321,
                terminatePrevious = {},
                waitLimitMs = 150L,
            ).use {
                assertEquals("54321", pidFile.readText().trim())
            }

            // Unwritable directory (a regular file as parent) must throw IOException
            val blocker = File(tmpDir, "blocker").apply { writeText("x") }
            try {
                SingletonFileLock.acquire(
                    lockFile = File(blocker, "nested.lock"),
                    pidFile = File(blocker, "nested.pid"),
                    myPid = 999,
                    terminatePrevious = {},
                )
                fail("Expected IOException on unwritable lock path")
            } catch (_: IOException) {
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun reattachWatcherGateHandlesDoubleDeathAndAbortCleanly() {
        val gate = ReattachWatcherGate()
        assertTrue(gate.requestWatch())
        assertTrue(gate.isActive())

        gate.markAttached()
        assertFalse(gate.requestWatch()) // rapid second death before tryFinish
        assertFalse(gate.tryFinish(clientStillDead = false, shuttingDown = false))
        assertTrue(gate.isActive())

        gate.markAttached()
        assertTrue(gate.tryFinish(clientStillDead = false, shuttingDown = false))
        assertFalse(gate.isActive())

        assertTrue(gate.requestWatch())
        gate.releaseOnAbort()
        assertFalse(gate.isActive())
        assertTrue(gate.requestWatch())
    }

    @Test
    fun activeProcessRegistrySynchronizesDeathAndLateRegistration() {
        val destroyed = mutableListOf<String>()
        val registry = ActiveProcessRegistry<String> { destroyed.add(it) }
        assertTrue(registry.register("proc-1"))
        assertTrue(registry.register("proc-2"))
        registry.unregister("proc-1")
        assertEquals(1, registry.count())

        // Client dies -> destroys active proc-2 AND rejects late registration until client re-attaches
        val reaped = registry.suspendAndDestroyAll()
        assertEquals(1, reaped)
        assertEquals(listOf("proc-2"), destroyed)
        assertFalse(registry.register("late-proc"))

        // Client re-attaches -> accepting resumes
        registry.resumeAccepting()
        assertTrue(registry.register("proc-3"))

        // Server exit permanently closes accepting
        assertEquals(1, registry.closeAndDestroyAll())
        registry.resumeAccepting()
        assertFalse(registry.register("after-exit"))
    }
}
