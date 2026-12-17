package io.github.hypercar.shizuku.adb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SelfSignedX509CertTest {

    @Test
    fun generatesValidVerifiableSelfSignedX509v3Cert() {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val kp = kpg.generateKeyPair()
        val now = System.currentTimeMillis()

        val cert = SelfSignedX509Cert.generate(kp, commonName = "Cockpit", nowMillis = now, validityDays = 365L * 30L)

        assertEquals(3, cert.version)
        assertEquals("CN=Cockpit", cert.subjectX500Principal.name)
        assertEquals("CN=Cockpit", cert.issuerX500Principal.name)
        cert.verify(kp.public)
        cert.checkValidity()
        assertTrue(cert.notAfter.time - now > 25L * 365L * 86_400_000L)
    }

    @Test
    fun launchCommandPassesFullUidQuotesSpecialCharactersAndChecksLiveness() {
        val trickyApk = "/data/app/it's a \"test\"/io.github.hypercar/base.apk"
        val cmd = LocalAdbManager.buildLaunchCommand(
            appUid = 1_010_250,
            apkPath = trickyApk,
            versionCode = 10800,
        )
        assertTrue(cmd.contains("--uid=1010250"))
        assertTrue(cmd.contains("/data/local/tmp/cockpit_shell_u10.log"))
        assertFalse(cmd.contains("--pkg="))
        assertTrue(cmd.contains("setsid"))
        assertTrue(cmd.contains("nohup"))
        assertTrue(cmd.contains("CockpitShellServer"))
        assertTrue(cmd.contains("--ver=10800"))
        assertTrue(cmd.contains("kill -0"))
        assertTrue(cmd.contains(LocalAdbManager.LAUNCH_MARKER))
        val innerQuoted = io.github.hypercar.shizuku.shellQuote(trickyApk)
        val doubleQuotedFragment = innerQuoted.replace("'", "'\\''")
        assertTrue(cmd.contains(doubleQuotedFragment))
        val eval = ProcessBuilder("/bin/sh", "-c", "printf '%s' $innerQuoted").start()
        val decoded = eval.inputStream.bufferedReader().readText()
        assertEquals(0, eval.waitFor())
        assertEquals(trickyApk, decoded)
    }

    @Test
    fun lockFreeDeadlineRunnerDoesNotDeadlockWhenCleanupContendsOnWorkerLockAndNextOpRecovers() {
        val executor = Executors.newCachedThreadPool()
        val sharedLock = Any()
        val workerEnteredLock = CountDownLatch(1)
        val releaseStuckWorker = CountDownLatch(1)
        val asyncCleanupStarted = CountDownLatch(1)
        try {
            val startedAt = System.currentTimeMillis()
            try {
                LockFreeDeadlineRunner.run(
                    executor = executor,
                    timeoutMs = 120L,
                    onTimeoutAsync = {
                        asyncCleanupStarted.countDown()
                        // Simulates libadb AbsAdbConnectionManager.disconnect() contending on mLock!
                        synchronized(sharedLock) { }
                    },
                ) {
                    synchronized(sharedLock) {
                        workerEnteredLock.countDown()
                        // Simulates an uninterruptible TLS handshake holding mLock
                        while (releaseStuckWorker.count > 0) {
                            try {
                                releaseStuckWorker.await(5, TimeUnit.SECONDS)
                            } catch (_: InterruptedException) {
                                // Ignore interrupt to prove LockFreeDeadlineRunner STILL returns promptly
                            }
                        }
                    }
                    "never"
                }
                fail("Expected timeout InterruptedException")
            } catch (_: InterruptedException) {
                val elapsed = System.currentTimeMillis() - startedAt
                assertTrue("Timeout handler deadlocked or delayed: ${elapsed}ms", elapsed < 1_000L)
            }
            assertTrue(asyncCleanupStarted.await(1, TimeUnit.SECONDS))

            // Next isolated operation recovers immediately even while the old worker still holds old mLock
            val nextResult = LockFreeDeadlineRunner.run(
                executor = executor,
                timeoutMs = 1_000L,
                onTimeoutAsync = {},
            ) { "recovered-fresh-instance" }
            assertEquals("recovered-fresh-instance", nextResult)
        } finally {
            releaseStuckWorker.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun keyStoreSingleFileAtomicPersistenceDistinguishesTransientIoFromCorruption() {
        val tmpDir = Files.createTempDirectory("cockpit-adb-ks-test").toFile()
        try {
            val regeneratedCount = AtomicInteger(0)
            val store1 = LocalAdbKeyStore(tmpDir, onKeyRegenerated = { regeneratedCount.incrementAndGet() })
            val (key1, cert1) = store1.loadOrCreate()
            assertEquals(0, regeneratedCount.get())
            val identityFile = File(tmpDir, "adb_identity.bin")
            assertTrue(identityFile.exists())
            val originalBytes = identityFile.readBytes()

            // 1. Reload returns identical persisted keypair
            val store2 = LocalAdbKeyStore(tmpDir, onKeyRegenerated = { regeneratedCount.incrementAndGet() })
            val (key2, cert2) = store2.loadOrCreate()
            assertArrayEquals(key1.encoded, key2.encoded)
            assertArrayEquals(cert1.encoded, cert2.encoded)
            assertEquals(0, regeneratedCount.get())

            // 2. Transient read IOException MUST preserve existing file untouched and throw IOException!
            val transientFailStore = LocalAdbKeyStore(
                dir = tmpDir,
                onKeyRegenerated = { regeneratedCount.incrementAndGet() },
                readFileBytes = { throw IOException("transient EIO") },
            )
            try {
                transientFailStore.loadOrCreate()
                fail("Expected IOException on transient read error")
            } catch (_: IOException) {
            }
            assertEquals(0, regeneratedCount.get())
            assertArrayEquals(originalBytes, identityFile.readBytes())

            // 3. Atomic move failure must throw IOException and leave original file intact with no leftover .tmp
            val failingMoveStore = LocalAdbKeyStore(
                dir = tmpDir,
                onKeyRegenerated = { regeneratedCount.incrementAndGet() },
                readFileBytes = { byteArrayOf(1, 2, 3, 4) }, // simulate corrupt content triggering regen
                atomicMove = { _, _ -> throw IOException("EXDEV atomic move failed") },
            )
            try {
                failingMoveStore.loadOrCreate()
                fail("Expected IOException when atomicMove fails")
            } catch (_: IOException) {
            }
            assertEquals(0, regeneratedCount.get())
            assertFalse(File(tmpDir, "adb_identity.bin.tmp").exists())
            assertArrayEquals(originalBytes, identityFile.readBytes())

            // 4. Genuine mismatched key+cert inside container triggers atomic regeneration AND clears pairing flag
            val otherKp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val mismatchedCert = SelfSignedX509Cert.generate(otherKp, commonName = "Other")
            identityFile.writeBytes(store1.encodeContainer(key1.encoded, mismatchedCert.encoded))

            val store3 = LocalAdbKeyStore(tmpDir, onKeyRegenerated = { regeneratedCount.incrementAndGet() })
            val (key3, cert3) = store3.loadOrCreate()
            assertEquals(1, regeneratedCount.get())
            assertNotEquals(key1.encoded.toList(), key3.encoded.toList())
            assertTrue(store3.matchesKeyPair(key3, cert3 as java.security.cert.X509Certificate))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun serialOperationGuardTracksActiveOpAndResetsOnCancellationAndException() = runTest {
        val guard = SerialOperationGuard()
        val busy = AtomicBoolean(false)

        val job = async {
            guard.runSerialized(
                onStart = { busy.set(true) },
                onFinallyBusyReset = { busy.set(false) },
            ) {
                assertTrue(guard.activeOpId() > 0L)
                delay(10_000L)
            }
        }
        delay(50L)
        assertTrue(busy.get())
        assertTrue(guard.activeOpId() > 0L)
        job.cancel()
        try {
            job.await()
        } catch (_: CancellationException) {
        }
        assertFalse(busy.get())
        assertEquals(0L, guard.activeOpId())

        try {
            guard.runSerialized(
                onStart = { busy.set(true) },
                onFinallyBusyReset = { busy.set(false) },
            ) {
                throw IllegalStateException("boom")
            }
            fail("Expected exception")
        } catch (_: IllegalStateException) {
        }
        assertFalse(busy.get())
        assertEquals(0L, guard.activeOpId())
    }
}
