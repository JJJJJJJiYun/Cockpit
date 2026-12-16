package io.github.hypercar.session

import io.github.hypercar.carui.CarVoiceAssistant
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.VideoStats
import io.github.hypercar.ui.screens.showId85MacWarning
import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class OppoColorOsControllerTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun oplusBrandDetection() {
        for (brand in listOf("OPPO", "OnePlus", "realme")) {
            assertTrue(OplusDeviceBrand.isOplus(brand, ""))
            assertTrue(OplusDeviceBrand.isOplus("", brand))
        }
        assertFalse(OplusDeviceBrand.isOplus("Xiaomi", "Redmi"))
        assertFalse(OplusDeviceBrand.isOplus("Google", "google"))
    }

    @Test fun probeRunsEntirelyOnIoAndBoundsChild() = runBlocking {
        val caller = Thread.currentThread()
        val result = ShizukuTools.probeShellHealth({
            assertNotSame(caller, Thread.currentThread())
            true
        }) { command, timeout ->
            assertNotSame(caller, Thread.currentThread())
            assertTrue(command.startsWith("timeout 2 sh -c "))
            assertEquals(2_500L, timeout)
            ExecResult(0, "", "")
        }
        assertTrue(result.ok)
    }

    @Test fun probeConvertsReadinessAndExecErrorsButPropagatesCancellation() = runBlocking {
        assertFalse(ShizukuTools.probeShellHealth({ error("binder") }) { _, _ -> error("unexpected") }.ok)
        assertFalse(ShizukuTools.probeShellHealth({ true }) { _, _ -> error("failure") }.ok)
        try {
            ShizukuTools.probeShellHealth({ true }) { _, _ -> throw CancellationException() }
            fail("cancel swallowed")
        } catch (_: CancellationException) { }
    }

    @Test fun cancellationBeforeFirstDispatchReleasesPreparedInboundAndConnectingFlag() = runTest {
        val connecting = AtomicLong(1)
        val cancelled = mutableListOf<Long>()
        val job = launchConnectionAttempt(1, { cancelled.add(it) }, { connecting.compareAndSet(it, 0) }) {
            fail("cancelled before dispatch")
        }
        job.cancelAndJoin()
        assertEquals(listOf(1L), cancelled)
        assertEquals(0L, connecting.get())
    }

    @Test fun cancelDuringQuickConnectReleasesOnlyOwningAttempt() = runTest {
        val connecting = AtomicLong(1)
        val cancelled = mutableListOf<Long>()
        val entered = CompletableDeferred<Unit>()
        val guard = OppoQuickConnectGuard(
            exec = { _, _ -> entered.complete(Unit); awaitCancellation() },
            shizukuReady = { true }, readBackup = { "" }, debugLogEnabled = { false }, worker = backgroundScope,
        )
        val job = launchConnectionAttempt(1, { cancelled.add(it) }, { connecting.compareAndSet(it, 0) }) {
            guard.suspendIfEnabled(1, true) {}
            fail("must not enter runConnect")
        }
        entered.await()
        connecting.set(2)
        job.cancelAndJoin()
        assertEquals(listOf(1L), cancelled)
        assertEquals(2L, connecting.get())
    }

    // Execute the actual batched shell, including quotes, comparisons and per-key receipts.
    private inner class Quick(
        initialOplusAppOaf: String? = null,
        initialHeytapAppOaf: String? = null,
        initialLegacyKey: String? = "1",
    ) {
        val dir = temp.newFolder()
        val key = File(dir, "secure.oplus_quick_connect_switch")
        val oplusAppFile = File(dir, "app.oplus.key_settings_strengthen_service_oaf")
        val heytapAppFile = File(dir, "app.heytap.key_settings_strengthen_service_oaf")
        var backup = ""
        var ready = true
        var debug = false
        var persist = true
        val logs = mutableListOf<String>()
        val commands = mutableListOf<String>()
        val puts get() = File(dir, "writes").takeIf { it.exists() }?.readLines().orEmpty()
        val guard = OppoQuickConnectGuard(
            exec = { command, ms ->
                if (command.contains("content call")) {
                    val isRestoreBatch = command.contains("GET_secure") && command.contains("PUT_secure")
                    val expectedSec = if (isRestoreBatch) OppoQuickConnectGuard.CONTENT_CALL_RESTORE_TIMEOUT_SEC
                        else OppoQuickConnectGuard.CONTENT_CALL_FAST_TIMEOUT_SEC
                    val expectedMs = if (isRestoreBatch) OppoQuickConnectGuard.CONTENT_CALL_RESTORE_EXEC_MS
                        else OppoQuickConnectGuard.CONTENT_CALL_FAST_EXEC_MS
                    assertTrue(command.startsWith("timeout $expectedSec sh -c "))
                    assertEquals(expectedMs, ms)
                } else {
                    assertTrue(command.startsWith("timeout 2 sh -c "))
                    assertEquals(2_000L, ms)
                }
                commands.add(command)
                if ("settings put" in command || "PUT_secure" in command) assertTrue(backup.isNotEmpty())
                val builder = ProcessBuilder("sh", "-c", command).directory(dir)
                builder.environment()["PATH"] = "$dir:" + System.getenv("PATH")
                val child = builder.start()
                ExecResult(child.waitFor(), child.inputStream.bufferedReader().readText(),
                    child.errorStream.bufferedReader().readText())
            },
            shizukuReady = { ready }, readBackup = { backup },
            writeBackup = { if (persist) backup = it; persist }, debugLogEnabled = { debug },
            userServiceGet = { _, _ -> "unbound" }, userServicePut = { _, _, _ -> "unbound" },
        )

        init {
            if (initialLegacyKey != null) key.writeText(initialLegacyKey)
            if (initialOplusAppOaf != null) oplusAppFile.writeText(initialOplusAppOaf)
            if (initialHeytapAppOaf != null) heytapAppFile.writeText(initialHeytapAppOaf)
            val content = File(dir, "content")
            content.writeText("""#!/bin/sh
                uri=""
                method=""
                arg=""
                extra=""
                while [ "${'$'}#" -gt 0 ]; do
                  case "${'$'}1" in
                    --uri) uri="${'$'}2"; shift 2 ;;
                    --method) method="${'$'}2"; shift 2 ;;
                    --arg) arg="${'$'}2"; shift 2 ;;
                    --extra) extra="${'$'}2"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                case "${'$'}uri" in
                  content://com.oplus.appplatform.settings/secure) f="app.oplus.${'$'}arg" ;;
                  content://com.heytap.appplatform.settings/secure) f="app.heytap.${'$'}arg" ;;
                  *) echo "Result: null"; exit 0 ;;
                esac
                case "${'$'}method" in
                  GET_secure)
                    if [ -f fail-next ]; then rm fail-next; echo "Result: Bundle[{value=$(cat "${'$'}f")}]"; exit 1; fi
                    if [ -f "${'$'}f" ]; then echo "Result: Bundle[{value=$(cat "${'$'}f")}]"; else echo "Result: null"; fi ;;
                  PUT_secure)
                    val="${'$'}{extra#value:s:}"
                    echo "${'$'}f=${'$'}val" >> writes
                    [ ! -f denied ] || exit 1
                    printf %s "${'$'}val" > "${'$'}f"
                    if [ -f fail-verify ]; then touch fail-next; fi
                    echo "Result: null" ;;
                esac
            """.trimIndent())
            check(content.setExecutable(true))
            val settings = File(dir, "settings")
            settings.writeText("""#!/bin/sh
                case "$1" in
                  list) for f in "$2".*; do
                    [ -f "${'$'}f" ] && echo "${'$'}{f#*.}=$(cat "${'$'}f")"
                  done ;;
                  get) if [ -f fail-next ]; then rm fail-next; echo "$(cat "$2.$3")"; exit 1; fi
                    cat "$2.$3" ;;
                  put) echo "$2.$3=$4" >> writes
                    [ ! -f denied ] || exit 1
                    printf %s "$4" > "$2.$3"
                    if [ -f fail-verify ]; then touch fail-next; fi ;;
                esac
            """)
            check(settings.setExecutable(true))
        }

        suspend fun pause(attempt: Long = 1) = guard.suspendIfEnabled(attempt, true, logs::add)
        suspend fun restore(attempt: Long = 1) = guard.restoreIfNeeded(attempt, "disconnect", logs::add)
    }

    @Test fun colorOs17DomesticAppSettingsProviderPausesAndRestoresWithoutTouchingSettingsList() = runBlocking {
        val q = Quick(initialOplusAppOaf = "1", initialLegacyKey = null)
        assertEquals(1, q.pause())
        assertEquals("0", q.oplusAppFile.readText())
        assertEquals("oplus_app_secure|key_settings_strengthen_service_oaf|1", q.backup)
        // Probe GET + verified PUT->GET suspend batch (never trusts PUT exit 0 alone; no settings list).
        assertEquals(2, q.commands.size)
        assertTrue(q.commands[0].contains("GET_secure") && !q.commands[0].contains("PUT_secure"))
        // Guard against Android mksh treating unquoted `|` in `${pair%%|*}` / `${pair#*|}` as alternation.
        assertFalse(q.commands[0].contains("%%|*"))
        assertFalse(q.commands[0].contains("#*|"))
        assertTrue(q.commands[1].contains("PUT_secure") && q.commands[1].contains("GET_secure"))
        assertTrue(q.commands.none { "settings list" in it })
        assertEquals(listOf("app.oplus.key_settings_strengthen_service_oaf=0"), q.puts)
        // Restore still performs full GET -> PUT -> GET readback verification.
        assertEquals(1, q.restore())
        assertTrue(q.commands[2].contains("GET_secure") && q.commands[2].contains("PUT_secure"))
        assertEquals("1", q.oplusAppFile.readText())
        assertEquals("", q.backup)
        // Verify audit logs contain exact key, transition, exit code and elapsedMs for both pause & restore.
        assertTrue(q.logs.any { "oplus_app_secure/key_settings_strengthen_service_oaf:1->0" in it && "code=0" in it && "elapsedMs=" in it })
        assertTrue(q.logs.any { "oplus_app_secure/key_settings_strengthen_service_oaf->1" in it && "code=0" in it && "elapsedMs=" in it })
    }

    @Test fun colorOs17DomesticAlreadyOffRecordsBackupAndTurnsOnAtDisconnect() = runBlocking {
        val q = Quick(initialOplusAppOaf = "0", initialLegacyKey = "1")
        assertEquals(0, q.pause())
        assertEquals("0", q.oplusAppFile.readText())
        assertEquals("1", q.key.readText())
        assertEquals("oplus_app_secure|key_settings_strengthen_service_oaf|1", q.backup)
        assertTrue(q.puts.isEmpty())
        assertEquals(1, q.commands.size)
        assertTrue(q.logs.any { "已登记断连自动开启" in it })
        assertEquals(1, q.restore())
        assertEquals("1", q.oplusAppFile.readText())
        assertEquals("", q.backup)
        assertEquals(listOf("app.oplus.key_settings_strengthen_service_oaf=1"), q.puts)
    }

    @Test fun colorOsLegacyHeytapAuthorityFallbackWorksWhenOplusAuthorityEmpty() = runBlocking {
        val q = Quick(initialOplusAppOaf = null, initialHeytapAppOaf = "1", initialLegacyKey = null)
        assertEquals(1, q.pause())
        assertEquals("0", q.heytapAppFile.readText())
        assertEquals("heytap_app_secure|key_settings_strengthen_service_oaf|1", q.backup)
        assertEquals(1, q.restore())
        assertEquals("1", q.heytapAppFile.readText())
        assertEquals("", q.backup)
    }

    @Test fun colorOsDomesticContentCallFailureSurfacesRawErrorInLogs() = runBlocking {
        val q = Quick(initialOplusAppOaf = null, initialLegacyKey = null)
        File(q.dir, "content").writeText("""#!/bin/sh
            echo "Error while accessing provider: Permission denial" >&2
            exit 255
        """.trimIndent())
        check(File(q.dir, "content").setExecutable(true))
        assertEquals(0, q.pause())
        assertTrue(
            "expected raw content call error in CARPLUS-QC log, got: ${q.logs}",
            q.logs.any { "国行开关探测异常" in it && "rc=255" in it && "Permission denial" in it },
        )
    }

    @Test fun colorOsDomesticPutExitZeroWithoutActualChangeDoesNotFakeSuccess() = runBlocking {
        val q = Quick(initialOplusAppOaf = "1", initialLegacyKey = null)
        // Simulate AOSP Content.java catching a provider SecurityException and exiting 0 without changing value.
        File(q.dir, "content").writeText("""#!/bin/sh
            method=""
            while [ "${'$'}#" -gt 0 ]; do
              case "${'$'}1" in
                --method) method="${'$'}2"; shift 2 ;;
                *) shift ;;
              esac
            done
            case "${'$'}method" in
              GET_secure) echo "Result: Bundle[{value=1}]"; exit 0 ;;
              PUT_secure) echo "Error while accessing provider: SecurityException" >&2; exit 0 ;;
            esac
        """.trimIndent())
        check(File(q.dir, "content").setExecutable(true))
        assertEquals(0, q.pause())
        // Uncertain write safely retains backup; subsequent restore observes value already at original 1 and clears it.
        assertEquals("oplus_app_secure|key_settings_strengthen_service_oaf|1", q.backup)
        assertTrue(
            "expected 0/1 confirmed + SecurityException in CARPLUS-QC log, got: ${q.logs}",
            q.logs.any { "已确认暂停 0/1" in it && "SecurityException" in it },
        )
        assertEquals(1, q.restore())
        assertEquals("", q.backup)
    }

    @Test fun colorOsExportInvertedOafScanDisabledPausesWithOneAndRestoresZero() = runBlocking {
        val q = Quick(initialOplusAppOaf = null, initialLegacyKey = null)
        val exportKey = File(q.dir, "secure.oaf_scan_disabled").apply { writeText("0") }
        assertEquals(1, q.pause())
        assertEquals("1", exportKey.readText())
        assertEquals("secure|oaf_scan_disabled|0", q.backup)
        assertEquals(1, q.restore())
        assertEquals("0", exportKey.readText())
        assertEquals("", q.backup)
    }

    @Test fun colorOsExportAlreadyDisabledRegistersRestoreAndTurnsOnAtDisconnect() = runBlocking {
        val q = Quick(initialOplusAppOaf = null, initialLegacyKey = null)
        val exportKey = File(q.dir, "secure.oaf_scan_disabled").apply { writeText("1") }
        assertEquals(0, q.pause())
        assertEquals("1", exportKey.readText())
        assertEquals("secure|oaf_scan_disabled|0", q.backup)
        assertTrue(q.puts.isEmpty())
        assertEquals(1, q.restore())
        assertEquals("0", exportKey.readText())
        assertEquals("", q.backup)
    }

    @Test fun batchesMultipleKnownKeysAndConfirmsRestore() = runBlocking {
        val q = Quick()
        val second = File(q.dir, "global.coloros_quick_connect_enable").apply { writeText("true") }
        assertEquals(2, q.pause())
        assertEquals(3, q.commands.size)
        assertEquals("0", q.key.readText())
        assertEquals("false", second.readText())
        assertEquals(2, OppoQuickConnectGuard.parseBackup(q.backup).size)
        assertEquals(2, q.restore())
        assertEquals("1", q.key.readText())
        assertEquals("true", second.readText())
        assertEquals("", q.backup)
    }

    @Test fun dynamicKeysAreDiagnosticsOnlyAndOnlyWhenDebugEnabled() = runBlocking {
        val q = Quick()
        q.key.delete()
        val dynamic = File(q.dir, "secure.coloros_fast_connect_switch").apply { writeText("1") }
        File(q.dir, "secure.wifi_quick_connect").writeText("1")
        assertEquals(0, q.pause())
        assertTrue(q.logs.isEmpty())
        assertEquals(2, q.commands.size)
        assertTrue("settings list" in q.commands.last())
        assertFalse("settings get" in q.commands.last())
        q.debug = true
        assertEquals(0, q.pause())
        assertTrue(q.logs.single().contains("secure/coloros_fast_connect_switch=1"))
        assertFalse("wifi" in q.logs.single())
        assertEquals("1", dynamic.readText())
        assertEquals("", q.backup)
        assertTrue(q.puts.isEmpty())
    }

    @Test fun restoreAcceptsOnlyExactNamespacesKeysAndEnabledBooleanValues() = runBlocking {
        val q = Quick()
        q.backup = """
            secure|unrelated|1
            system|oplus_bt_quick_connect|1
            global|bluetooth_on|1
            secure|quick_connect_switch;echo bad|1
            secure|oplus_quick_connect_switch|0
            secure|oaf_scan_disabled|1
            oplus_app_secure|key_settings_strengthen_service_oaf|0
            secure|coloros_fast_connect_switch|true
            secure|quick_connect_switch|1;echo bad
        """.trimIndent()
        assertEquals(0, q.restore())
        assertTrue(q.commands.isEmpty())
        for ((ns, key) in OppoQuickConnectGuard.KNOWN_CANDIDATES) {
            val active = if (OppoQuickConnectGuard.isInvertedSwitch(ns, key)) "0" else "1"
            assertEquals(1, OppoQuickConnectGuard.parseBackup("$ns|$key|$active").size)
        }
    }

    @Test fun noMutationWhenDisabledOfflineOrCommitFails() = runBlocking {
        val q = Quick()
        assertEquals(0, q.guard.suspendIfEnabled(1, false) {})
        q.ready = false
        assertEquals(0, q.pause())
        assertTrue(q.commands.isEmpty())
        q.ready = true
        q.persist = false
        assertEquals(0, q.pause())
        assertTrue(q.puts.isEmpty())
        assertEquals("1", q.key.readText())
    }

    @Test fun failedReadbackEvenWithCorrectStdoutRetainsBackupUntilVerified() = runBlocking {
        val q = Quick()
        File(q.dir, "fail-verify").createNewFile()
        assertEquals(0, q.pause())
        assertEquals("0", q.key.readText())
        assertEquals("secure|oplus_quick_connect_switch|1", q.backup)
        q.ready = false
        assertEquals(0, q.restore())
        q.ready = true
        assertEquals(0, q.restore())
        assertEquals("1", q.key.readText())
        assertTrue(q.backup.isNotBlank())
        assertEquals(1, q.restore())
        assertEquals("", q.backup)
        assertEquals(2, q.puts.size)
    }

    @Test fun deniedWriteKeepsRecordUntilOriginalValueIsConfirmed() = runBlocking {
        val q = Quick()
        File(q.dir, "denied").createNewFile()
        assertEquals(0, q.pause())
        assertTrue(q.backup.isNotEmpty())
        assertEquals(1, q.restore())
        assertEquals("", q.backup)
        assertEquals(1, q.puts.size)
    }

    @Test fun restoreSkipsManualChangesAndReleasesUserOwnedEntry() = runBlocking {
        val q = Quick()
        File(q.dir, "global.quick_connect_switch").writeText("1")
        assertEquals(2, q.pause())
        q.key.writeText("manual")
        assertEquals(1, q.restore())
        assertEquals("manual", q.key.readText())
        assertEquals("", q.backup)
    }

    @Test fun quickConnectTurnedOffBeforePutStillRestoresOnDisconnect() = runTest {
        var backup = ""
        var current = "0"
        val commands = mutableListOf<String>()
        val guard = OppoQuickConnectGuard(
            exec = { cmd, _ ->
                commands.add(cmd)
                when {
                    cmd.contains("GET_secure") -> ExecResult(0, "", "")
                    cmd.contains("settings list") -> ExecResult(0, "secure/oplus_quick_connect_switch=1\n", "")
                    cmd.contains("settings put") && current == "0" -> {
                        if (cmd.contains("settings put secure oplus_quick_connect_switch 1")) {
                            current = "1"
                            ExecResult(0, "changed:0\n", "")
                        } else {
                            ExecResult(0, "already:0\n", "")
                        }
                    }
                    else -> ExecResult(0, "changed:0\n", "")
                }
            },
            shizukuReady = { true },
            readBackup = { backup },
            writeBackup = { backup = it; true },
            debugLogEnabled = { false },
            worker = backgroundScope,
        )
        assertEquals(0, guard.suspendIfEnabled(1, true) {})
        assertEquals("secure|oplus_quick_connect_switch|1", backup)
        assertEquals(1, guard.restoreIfNeeded(1, "disconnect", {}))
        assertEquals("1", current)
        assertEquals("", backup)
        assertEquals(4, commands.size)
    }

    @Test fun lateOldDisconnectCannotRestoreNewQuickConnectOwner() = runBlocking {
        val q = Quick()
        assertEquals(1, q.pause(1))
        assertEquals(0, q.pause(2))
        assertEquals(0, q.restore(1))
        assertEquals("0", q.key.readText())
        assertEquals(1, q.restore(2))
        assertEquals("1", q.key.readText())
    }

    @Test fun staleIdleRestoreDoesNotRunAndBinderFailureRetainsBackup() = runTest {
        var calls = 0
        var backup = "secure|quick_connect_switch|1"
        val guard = OppoQuickConnectGuard(
            exec = { _, _ -> calls++; error("binder died") },
            shizukuReady = { true }, readBackup = { backup }, writeBackup = { backup = it; true },
            debugLogEnabled = { false }, worker = backgroundScope,
        )
        assertEquals(0, guard.restoreIfNeeded(0, "idle", {}) { false })
        assertEquals(0, calls)
        assertEquals(0, guard.restoreIfNeeded(0, "idle", {}))
        assertEquals(1, calls)
        assertEquals("secure|quick_connect_switch|1", backup)
    }

    @Test fun totalQuickConnectBudgetIncludesBothBatches() = runTest {
        var backup = ""
        val guard = OppoQuickConnectGuard(
            exec = { cmd, _ ->
                delay(8_500)
                if ("PUT_secure" in cmd) ExecResult(0, "changed:0\n", "")
                else ExecResult(0, "oplus_app_secure/key_settings_strengthen_service_oaf=1\n", "")
            },
            shizukuReady = { true }, readBackup = { backup }, writeBackup = { backup = it; true },
            debugLogEnabled = { false }, worker = backgroundScope,
        )
        assertEquals(0, guard.suspendIfEnabled(1, true) {})
        assertEquals(OppoQuickConnectGuard.SUSPEND_TOTAL_TIMEOUT_MS, testScheduler.currentTime)
        assertEquals("oplus_app_secure|key_settings_strengthen_service_oaf|1", backup)
    }

    @Test fun bundleNullWithDefaultValueOneDoesNotFalseMatchAndSurfacesStderr() = runBlocking {
        val dir = temp.newFolder()
        val content = File(dir, "content")
        content.writeText("""#!/bin/sh
            echo "SecurityException: value=1 denied" >&2
            echo "Result: Bundle[{value=null, default_value=1}]"
            exit 0
        """.trimIndent())
        check(content.setExecutable(true))
        val settings = File(dir, "settings")
        settings.writeText("#!/bin/sh\nexit 0\n")
        check(settings.setExecutable(true))
        val logs = mutableListOf<String>()
        var backup = ""
        val guard = OppoQuickConnectGuard(
            exec = { command, _ ->
                val builder = ProcessBuilder("sh", "-c", command).directory(dir)
                builder.environment()["PATH"] = "$dir:" + System.getenv("PATH")
                val child = builder.start()
                ExecResult(child.waitFor(), child.inputStream.bufferedReader().readText(),
                    child.errorStream.bufferedReader().readText())
            },
            shizukuReady = { true }, readBackup = { backup }, writeBackup = { backup = it; true },
            debugLogEnabled = { true },
        )
        assertEquals(0, guard.suspendIfEnabled(1, true, logs::add))
        assertEquals("", backup)
        assertTrue("expected stderr anomaly log, got $logs",
            logs.any { "国行开关探测异常" in it && "SecurityException" in it })
    }

    @Test fun truncatedNestedAndDuplicateBundleValuesAreRejectedAndRetainBackup() = runBlocking {
        for (malformed in listOf(
            "Result: Bundle[{value=1",
            "Result: Bundle[{value=null, meta=Bundle[{a=x, value=1}]}]",
            "Result: Bundle[{a={x=1, value=1}}]",
            "Result: Bundle[{value=1{bad}}]",
            "Result: Bundle[{value=null}] foo [{value=1}]",
            "Result: Bundle[{value=0, value=1}]",
        )) {
            val dir = temp.newFolder()
            val content = File(dir, "content")
            content.writeText("#!/bin/sh\necho '$malformed'\nexit 0\n")
            check(content.setExecutable(true))
            val settings = File(dir, "settings")
            settings.writeText("#!/bin/sh\nexit 0\n")
            check(settings.setExecutable(true))
            var backup = ""
            val guard = OppoQuickConnectGuard(
                exec = { command, _ ->
                    val builder = ProcessBuilder("sh", "-c", command).directory(dir)
                    builder.environment()["PATH"] = "$dir:" + System.getenv("PATH")
                    val child = builder.start()
                    ExecResult(child.waitFor(), child.inputStream.bufferedReader().readText(),
                        child.errorStream.bufferedReader().readText())
                },
                shizukuReady = { true }, readBackup = { backup }, writeBackup = { backup = it; true },
                debugLogEnabled = { false },
            )
            assertEquals("malformed=$malformed must not match active switch", 0, guard.suspendIfEnabled(1, true) {})
            assertEquals("", backup)
            // Restore with malformed response must retain backup rather than clearing it.
            backup = "oplus_app_secure|key_settings_strengthen_service_oaf|1"
            assertEquals("malformed=$malformed must not confirm restore", 0, guard.restoreIfNeeded(2, "disconnect", {}))
            assertEquals("oplus_app_secure|key_settings_strengthen_service_oaf|1", backup)
        }
    }

    @Test fun restoreNormalizesFalseAliasAndSurfacesErrorSnippetOnIncompleteRestore() = runBlocking {
        val q = Quick(initialOplusAppOaf = "1", initialLegacyKey = null)
        assertEquals(1, q.pause())
        assertEquals("0", q.oplusAppFile.readText())
        // Simulate ColorOS returning boolean alias `false` instead of `0`: must restore to `1`, not wipe backup as `third`.
        q.oplusAppFile.writeText("false")
        assertEquals(1, q.restore())
        assertEquals("1", q.oplusAppFile.readText())
        assertEquals("", q.backup)

        // When restore returns exit 0 with stderr and no receipt, retain backup and log err=...
        val logs = mutableListOf<String>()
        var backup = "oplus_app_secure|key_settings_strengthen_service_oaf|1"
        val failingGuard = OppoQuickConnectGuard(
            exec = { _, _ -> ExecResult(0, "", "Error while accessing provider: permission denied") },
            shizukuReady = { true }, readBackup = { backup }, writeBackup = { backup = it; true },
            debugLogEnabled = { false },
        )
        assertEquals(0, failingGuard.restoreIfNeeded(2, "disconnect", logs::add))
        assertEquals("oplus_app_secure|key_settings_strengthen_service_oaf|1", backup)
        assertTrue("expected err= snippet in restore log, got $logs",
            logs.any { "已确认恢复 0/1" in it && "err=Error while accessing provider" in it })
    }

    private class Night(scope: CoroutineScope, debounceMs: Long = 0L) {
        var mode = "auto"
        var backup = ""
        var persist = true
        var ready = true
        var denyWrites = false
        var failVerify = false
        private var afterPut = false
        val writes = mutableListOf<String>()
        val bridge = CarPlusNightModeBridge(
            scope, {}, exec = { command, ms ->
                assertEquals(2_000L, ms)
                assertTrue(command.startsWith("timeout 2 cmd uimode night"))
                if (command == "timeout 2 cmd uimode night") {
                    val fail = afterPut && failVerify
                    afterPut = false
                    ExecResult(if (fail) 1 else 0, "Night mode: $mode", "")
                } else {
                    assertTrue(backup.isNotEmpty())
                    val target = command.substringAfterLast(' ')
                    writes.add(target)
                    if (!denyWrites) mode = target
                    afterPut = true
                    ExecResult(0, "", "")
                }
            },
            shizukuReady = { ready }, readBackup = { backup },
            writeBackup = { if (persist) backup = it; persist },
            debounceMs = debounceMs,
        )
        fun apply(night: Boolean, attempt: Long = 1) = bridge.apply(attempt, night) { true }
        fun restore(attempt: Long = 1) = bridge.restoreIfNeeded(attempt, "toggle off")
    }

    @Test fun rapidOppositeNightModeFlipsWithinDebounceWindowAreMerged() = runTest {
        val n = Night(backgroundScope, debounceMs = 800L)
        // First sync for the attempt runs immediately without waiting 800ms.
        n.apply(false, attempt = 1)
        testScheduler.runCurrent()
        assertEquals(listOf("no"), n.writes)
        // Tunnel flicker: dark -> 682ms -> light cancels dark before writing, then light is a no-op.
        n.apply(true, attempt = 1)
        testScheduler.advanceTimeBy(682)
        n.apply(false, attempt = 1)
        testScheduler.advanceTimeBy(900)
        assertEquals(listOf("no"), n.writes)
        // Sustained dark flip (>800ms) applies cleanly.
        n.apply(true, attempt = 1)
        testScheduler.advanceTimeBy(850)
        assertEquals(listOf("no", "yes"), n.writes)
        // Restore cancels any pending debounced flip and restores immediately.
        n.apply(false, attempt = 1)
        n.restore(attempt = 1)
        testScheduler.runCurrent()
        assertEquals("auto", n.mode)
        assertEquals(listOf("no", "yes", "auto"), n.writes)
    }

    @Test fun nightTransitionsStayOrderedAndDeduplicateWrites() = runTest {
        val n = Night(backgroundScope)
        n.apply(true)
        n.apply(true)
        n.apply(false)
        n.apply(true)
        testScheduler.runCurrent()
        assertEquals(listOf("yes", "no", "yes"), n.writes)
        assertEquals("auto|yes", n.backup)
        n.restore()
        testScheduler.runCurrent()
        assertEquals("auto", n.mode)
        assertEquals("", n.backup)
    }

    @Test fun nightSkipsCustomDisabledAndFailedCommit() = runTest {
        val n = Night(backgroundScope)
        n.mode = "custom (bedtime)"
        n.apply(true)
        testScheduler.runCurrent()
        n.mode = "no"
        n.apply(true)
        n.bridge.apply(2, true) { false }
        testScheduler.runCurrent()
        assertTrue(n.writes.isEmpty())
        n.persist = false
        n.apply(true, 2)
        testScheduler.runCurrent()
        assertTrue(n.writes.isEmpty())
        assertEquals("", n.backup)
    }

    @Test fun manualOverrideStopsSubsequentUpdatesAndRestore() = runTest {
        for (manual in listOf("custom (schedule)", "no", "auto")) {
            val n = Night(backgroundScope)
            n.apply(true)
            testScheduler.runCurrent()
            n.mode = manual
            n.apply(false)
            n.apply(true)
            n.restore()
            testScheduler.runCurrent()
            assertEquals(manual, n.mode)
            assertEquals(listOf("yes"), n.writes)
            assertEquals("", n.backup)
        }
    }

    @Test fun nextSessionRecoversAfterPriorSessionManualOverride() = runTest {
        val n = Night(backgroundScope)
        n.apply(true, attempt = 1)
        testScheduler.runCurrent()
        assertEquals("yes", n.mode)
        // User takes over dark mode mid-session
        n.mode = "no"
        n.apply(false, attempt = 1)
        n.restore(attempt = 1)
        testScheduler.runCurrent()
        assertEquals("", n.backup)
        // Next session must NOT stay locked out by stale backup
        n.apply(true, attempt = 2)
        testScheduler.runCurrent()
        assertEquals("yes", n.mode)
        assertEquals("no|yes", n.backup)
        n.restore(attempt = 2)
        testScheduler.runCurrent()
        assertEquals("no", n.mode)
        assertEquals("", n.backup)
    }

    @Test fun disconnectChecksManualOverrideEvenWithoutAnotherHeadlightEvent() = runTest {
        val n = Night(backgroundScope)
        n.apply(true)
        testScheduler.runCurrent()
        n.mode = "no"
        n.restore()
        testScheduler.runCurrent()
        assertEquals("no", n.mode)
        assertEquals(listOf("yes"), n.writes)
    }

    @Test fun nightRestoreRetainsBackupThroughOfflineDeniedAndUnverifiedResults() = runTest {
        val n = Night(backgroundScope)
        n.apply(true)
        testScheduler.runCurrent()
        n.ready = false
        n.restore()
        testScheduler.runCurrent()
        assertEquals("auto|yes", n.backup)
        n.ready = true
        n.denyWrites = true
        n.restore()
        testScheduler.runCurrent()
        assertEquals("auto|yes", n.backup)
        n.denyWrites = false
        n.failVerify = true
        n.restore()
        testScheduler.runCurrent()
        assertEquals("auto|yes", n.backup)
        assertEquals("auto", n.mode)
        n.restore()
        testScheduler.runCurrent()
        assertEquals("", n.backup)
    }

    @Test fun lateOldNightEventsAndStaleIdleRetryCannotOverwriteSuccessor() = runTest {
        val n = Night(backgroundScope)
        n.apply(true, 1)
        n.apply(false, 2)
        n.restore(1)
        n.apply(true, 1)
        n.bridge.restoreIfNeeded(2, "idle") { false }
        testScheduler.runCurrent()
        assertEquals(listOf("yes", "no"), n.writes)
        assertEquals("auto|no", n.backup)
        n.restore(2)
        testScheduler.runCurrent()
        assertEquals("auto", n.mode)
    }

    @Test fun recoversLegacyNightBackupAndRejectsInvalidBackup() = runTest {
        val n = Night(backgroundScope)
        n.backup = "invalid"
        n.mode = "yes"
        n.restore()
        testScheduler.runCurrent()
        assertTrue(n.writes.isEmpty())
        n.backup = "auto"
        n.restore()
        testScheduler.runCurrent()
        assertEquals("auto", n.mode)
        assertEquals("", n.backup)
    }

    @Test fun controlConnectionAloneCannotAuthorizeScreenOff() {
        val ready = PipelineDiagnostics(generation = 1, active = true, recordAccepted = true,
            controlReady = true, screenOwned = true, videoChannelReady = true,
            videoStream = "READY", writtenFrames = 1)
        assertTrue(ready.hasCarPlusVideo())
        for (invalid in listOf(ready.copy(screenOwned = null), ready.copy(screenOwned = false),
            ready.copy(active = false), ready.copy(writtenFrames = 0), ready.copy(videoChannelReady = false),
            ready.copy(recordAccepted = false), ready.copy(videoStream = "PAUSED"),
            ready.copy(videoProjectionFailed = true), ready.copy(activationFailure = "failed"))) {
            assertFalse(invalid.hasCarPlusVideo())
        }
    }

    private class Screen(scope: CoroutineScope) {
        val calls = mutableListOf<Boolean>()
        var ready = true
        var pending = false
        var requestedShell = 0
        var allow = true
        var persist = true
        var beforeOff: () -> Unit = {}
        var result: (Boolean) -> Boolean = { true }
        val guard = CarPlusScreenPowerGuard(scope, {}, setPower = {
            assertTrue(pending)
            calls.add(it)
            result(it)
        }, shellReady = { ready }, readPending = { pending }, writePending = {
            if (persist) pending = it
            if (it) beforeOff()
            persist
        }, graceDelayMs = 100, onShellNeeded = { requestedShell++ })
        fun off(video: Long = 1) = guard.scheduleOff(video) { allow }
    }

    @Test fun repeatedFramesDoNotResetDelayAndResourceLossRestoresOnce() = runTest {
        val s = Screen(backgroundScope)
        s.off()
        testScheduler.advanceTimeBy(80)
        s.off()
        assertTrue(s.calls.isEmpty())
        testScheduler.advanceTimeBy(21)
        assertEquals(listOf(false), s.calls)
        s.guard.retryPending("refresh while projecting")
        testScheduler.runCurrent()
        assertEquals(listOf(false), s.calls)
        s.guard.videoLost()
        s.guard.restore("disconnect")
        testScheduler.runCurrent()
        assertEquals(listOf(false, true), s.calls)
        assertFalse(s.pending)
    }

    @Test fun cancellationAndFinalGenerationCheckPreventLateOff() = runTest {
        val s = Screen(backgroundScope)
        s.off()
        testScheduler.advanceTimeBy(50)
        s.guard.restore("disconnect")
        testScheduler.advanceTimeBy(100)
        s.beforeOff = { s.guard.restore("off during persistence") }
        s.off(2)
        testScheduler.advanceTimeBy(101)
        s.beforeOff = { s.allow = false }
        s.off(3)
        testScheduler.advanceTimeBy(101)
        s.allow = true
        s.persist = false
        s.off(4)
        testScheduler.advanceTimeBy(101)
        assertTrue(s.calls.isEmpty())
        assertFalse(s.pending)
    }

    @Test fun restoreDuringBlockingOffIsNonBlockingAndSerializesOnAfterOff() = runBlocking {
        val caller = Thread.currentThread()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val restored = CountDownLatch(1)
        val calls = mutableListOf<Boolean>()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val guard = CarPlusScreenPowerGuard(worker, {}, setPower = { on ->
            assertNotSame(caller, Thread.currentThread())
            calls.add(on)
            if (!on) {
                entered.countDown()
                assertTrue(release.await(3, TimeUnit.SECONDS))
            } else restored.countDown()
            true
        }, shellReady = { true }, readPending = { false }, writePending = { true }, graceDelayMs = 0)
        try {
            guard.scheduleOff(1) { true }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            guard.restore("disconnect while in Binder")
            assertEquals(listOf(false), calls)
            release.countDown()
            assertTrue(restored.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(false, true), calls)
        } finally {
            release.countDown()
            worker.cancel()
        }
    }

    @Test fun offErrorAfterInvocationRetainsPendingUntilRebind() = runTest {
        val s = Screen(backgroundScope)
        s.result = { on -> if (!on) { s.ready = false; error("binder died") }; true }
        s.off()
        testScheduler.advanceTimeBy(101)
        assertTrue(s.pending)
        s.guard.restore("disconnect")
        testScheduler.runCurrent()
        assertTrue(s.pending)
        s.ready = true
        s.guard.retryPending("bound")
        testScheduler.runCurrent()
        assertEquals(listOf(false, true), s.calls)
        assertFalse(s.pending)
    }

    @Test fun failedOnAndProcessRestartKeepPendingUntilSuccessfulRetry() = runTest {
        val s = Screen(backgroundScope)
        s.off()
        testScheduler.advanceTimeBy(101)
        s.result = { s.ready = false; false }
        s.guard.restore("disconnect")
        testScheduler.runCurrent()
        assertEquals(listOf(false, true), s.calls)
        assertTrue(s.pending)
        val restarted = Screen(backgroundScope)
        restarted.pending = s.pending
        restarted.guard.retryPending("startup")
        testScheduler.runCurrent()
        assertEquals(listOf(true), restarted.calls)
        assertFalse(restarted.pending)
    }

    @Test fun zeroFrameTimerReportsOnceAndIgnoresRetiredEngine() = runTest {
        val logs = mutableListOf<String>()
        scheduleCarPlusVideoDiagnostic({ VideoStats() }, logs::add)
        scheduleCarPlusVideoDiagnostic({ null }, logs::add)
        testScheduler.advanceTimeBy(9_999)
        assertTrue(logs.isEmpty())
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("CARPLUS-VIDEO: 连接 10s frames=0 fps=0 kbps=0"), logs)
    }

    @Test fun id85WarningRequiresAllAddressSourcesUnavailable() {
        assertTrue(showId85MacWarning(true, null, null, false))
        assertFalse(showId85MacWarning(true, null, "known", false))
        assertFalse(showId85MacWarning(true, "saved", null, false))
        assertFalse(showId85MacWarning(true, null, null, true))
        assertFalse(showId85MacWarning(false, null, null, false))
    }

    @Test fun cancelWhilePausedClearsConnectingWithoutSuccessor() = runTest {
        val connecting = AtomicLong(5)
        val cancelled = mutableListOf<Long>()
        val job = launchConnectionAttempt(5, { cancelled.add(it) }, { connecting.compareAndSet(it, 0) }) {
            awaitCancellation()
        }
        testScheduler.runCurrent()
        job.cancelAndJoin()
        assertEquals(listOf(5L), cancelled)
        assertEquals(0L, connecting.get())
    }

    @Test fun failedOffWithLiveBinderIsCompensatedImmediately() = runTest {
        val s = Screen(backgroundScope)
        s.result = { on -> on }
        s.off()
        testScheduler.advanceTimeBy(101)
        assertEquals(listOf(false, true), s.calls)
        assertFalse(s.pending)
    }

    @Test fun offlineAtRestoreDoesNotDiscardPendingOn() = runTest {
        val s = Screen(backgroundScope)
        s.off()
        testScheduler.advanceTimeBy(101)
        s.ready = false
        s.guard.restore("binder died")
        testScheduler.runCurrent()
        assertTrue(s.pending)
        assertEquals(1, s.requestedShell)
        s.ready = true
        s.guard.retryPending("rebound")
        testScheduler.runCurrent()
        assertEquals(listOf(false, true), s.calls)
        assertFalse(s.pending)
    }

    @Test fun nightModeSecondSwitchDropStillRestoresOriginalMode() = runTest {
        var mode = "auto"
        var backup = ""
        var failReadback = false
        val bridge = CarPlusNightModeBridge(
            exec = { cmd, _ ->
                when {
                    cmd.contains("uimode night yes") -> { mode = "yes"; ExecResult(0, "", "") }
                    cmd.contains("uimode night no") -> { failReadback = true; ExecResult(1, "", "binder lost") }
                    cmd.contains("uimode night auto") -> { mode = "auto"; ExecResult(0, "", "") }
                    cmd.contains("uimode night") -> {
                        if (failReadback) ExecResult(1, "", "binder lost")
                        else ExecResult(0, "Night mode: $mode\n", "")
                    }
                    else -> ExecResult(0, "", "")
                }
            },
            shizukuReady = { true },
            readBackup = { backup },
            writeBackup = { backup = it; true },
            scope = backgroundScope,
            log = {},
            debounceMs = 0L,
        )
        bridge.apply(1, night = true) { true }
        testScheduler.runCurrent()
        assertEquals("yes", mode)
        assertEquals("auto|yes", backup)

        // Second switch fails mid-write with unreadable state; backup retains both confirmed and pending.
        bridge.apply(1, night = false) { true }
        testScheduler.runCurrent()
        assertEquals("yes", mode)
        assertEquals("auto|yes|no", backup)

        // Shell recovers: restore must recognize `yes` as app-owned and restore back to `auto`.
        failReadback = false
        bridge.restoreIfNeeded(1, "disconnect")
        testScheduler.runCurrent()
        assertEquals("auto", mode)
        assertEquals("", backup)
    }

    @Test fun screenOffDeferredWhenShellOfflineRetriesOnceShellRebinds() = runTest {
        val s = Screen(backgroundScope)
        s.ready = false
        s.off()
        testScheduler.advanceTimeBy(101)
        assertTrue(s.calls.isEmpty())
        assertEquals(1, s.requestedShell)

        s.ready = true
        s.guard.retryPending("rebound")
        testScheduler.advanceTimeBy(101)
        assertEquals(listOf(false), s.calls)
        assertTrue(s.pending)
    }

    @Test fun voiceFallbackPreservesSuccessStderrAndNonOppoUsesOnlyKeyEvent() = runBlocking {
        assertEquals(listOf("input keyevent 219"), CarVoiceAssistant.buildWakeCommands(false))
        val tried = mutableListOf<String>()
        val logs = mutableListOf<String>()
        assertTrue(CarVoiceAssistant.wakeWith(true, { true }, { true }, { cmd, _ ->
            tried.add(cmd)
            when (tried.size) {
                1 -> ExecResult(0, "Error: Activity not started", "")
                2 -> ExecResult(1, "", "blocked")
                else -> ExecResult(0, "", "warning")
            }
        }, logs::add))
        assertEquals(
            listOf(
                "am start -a android.intent.action.VOICE_COMMAND",
                "am start -a android.intent.action.ASSIST",
                "input keyevent 219",
            ),
            tried,
        )
        assertTrue("exit=0 err=warning" in logs.last())
    }

    @Test fun voiceCancellationDoesNotTryAnotherAssistant() = runBlocking {
        var calls = 0
        try {
            CarVoiceAssistant.wakeWith(true, { true }, { true }, { _, _ ->
                calls++
                throw CancellationException()
            }, {})
            fail("cancellation swallowed")
        } catch (_: CancellationException) { }
        assertEquals(1, calls)
    }

    @Test fun emptyDomesticProbeResultStillLogsDiagnosticRawDetails() = runTest {
        val logs = mutableListOf<String>()
        val guard = OppoQuickConnectGuard(
            exec = { cmd, _ ->
                if (cmd.contains("GET_secure")) ExecResult(0, "", "")
                else ExecResult(0, "", "")
            },
            shizukuReady = { true },
            readBackup = { "" },
            writeBackup = { true },
            debugLogEnabled = { true },
            worker = backgroundScope,
            userServiceGet = { _, _ -> "unbound" },
            userServicePut = { _, _, _ -> "unbound" },
        )
        assertEquals(0, guard.suspendIfEnabled(1, true, logs::add))
        assertTrue(
            "expected explicit miss diagnostic when appScript returns empty stdout, logs=$logs",
            logs.single().let { it.contains("domestic=empty(code=0,") && it.contains("outLen=0,raw=<empty>)") },
        )
    }

    @Test fun userServiceFastPathPausesAndRestoresWithoutShellProcess() = runTest {
        var value = "1"
        var backup = ""
        var shellCalls = 0
        val logs = mutableListOf<String>()
        val guard = OppoQuickConnectGuard(
            exec = { _, _ -> shellCalls++; error("shell must not run when UserService succeeds") },
            shizukuReady = { true },
            readBackup = { backup },
            writeBackup = { backup = it; true },
            debugLogEnabled = { true },
            worker = backgroundScope,
            userServiceGet = { auth, key ->
                assertEquals(OppoQuickConnectGuard.AUTH_OPLUS_APP, auth)
                assertEquals(OppoQuickConnectGuard.KEY_DOMESTIC_OAF, key)
                "ok uid=2000 pkg=com.android.shell opPkg=com.android.shell elapsedMs=6 value=$value"
            },
            userServicePut = { auth, key, v ->
                assertEquals(OppoQuickConnectGuard.AUTH_OPLUS_APP, auth)
                assertEquals(OppoQuickConnectGuard.KEY_DOMESTIC_OAF, key)
                value = v
                "ok uid=2000 pkg=com.android.shell opPkg=com.android.shell elapsedMs=9 value=$value"
            },
        )
        assertEquals(1, guard.suspendIfEnabled(1, true, logs::add))
        assertEquals("0", value)
        assertEquals("oplus_app_secure|key_settings_strengthen_service_oaf|1", backup)
        assertEquals(0, shellCalls)
        assertEquals(1, guard.restoreIfNeeded(1, "会话结束", logs::add))
        assertEquals("1", value)
        assertEquals("", backup)
        assertEquals(0, shellCalls)
    }

    @Test fun userServiceAlreadyOffRecordsBackupAndTurnsOnAtDisconnectWithoutShell() = runTest {
        var value = "0"
        var backup = ""
        var putCalls = 0
        val guard = OppoQuickConnectGuard(
            exec = { _, _ -> error("shell must not run when UserService succeeds") },
            shizukuReady = { true },
            readBackup = { backup },
            writeBackup = { backup = it; true },
            debugLogEnabled = { false },
            worker = backgroundScope,
            userServiceGet = { _, _ -> "ok uid=2000 pkg=com.android.shell opPkg=com.android.shell elapsedMs=4 value=$value" },
            userServicePut = { _, _, v ->
                putCalls++
                value = v
                "ok uid=2000 pkg=com.android.shell opPkg=com.android.shell elapsedMs=7 value=$value"
            },
        )
        assertEquals(0, guard.suspendIfEnabled(1, true) {})
        assertEquals(0, putCalls)
        assertEquals("oplus_app_secure|key_settings_strengthen_service_oaf|1", backup)
        assertEquals(1, guard.restoreIfNeeded(1, "会话结束", {}))
        assertEquals(1, putCalls)
        assertEquals("1", value)
        assertEquals("", backup)
    }

    @Test fun userServiceErrorOrMismatchFallsBackCleanlyToShellContentCall() = runBlocking {
        val q = Quick(initialOplusAppOaf = "1", initialLegacyKey = null)
        val fallbackGuard = OppoQuickConnectGuard(
            exec = { command, _ ->
                val builder = ProcessBuilder("sh", "-c", command).directory(q.dir)
                builder.environment()["PATH"] = "${q.dir}:" + System.getenv("PATH")
                val child = builder.start()
                ExecResult(child.waitFor(), child.inputStream.bufferedReader().readText(),
                    child.errorStream.bufferedReader().readText())
            },
            shizukuReady = { true },
            readBackup = { q.backup },
            writeBackup = { q.backup = it; true },
            debugLogEnabled = { true },
            userServiceGet = { _, _ -> "err SecurityException:denied" },
            userServicePut = { _, _, _ -> "mismatch got=1" },
        )
        assertEquals(1, fallbackGuard.suspendIfEnabled(1, true, q.logs::add))
        assertEquals("0", q.oplusAppFile.readText())
        assertEquals(1, fallbackGuard.restoreIfNeeded(1, "会话结束", q.logs::add))
        assertEquals("1", q.oplusAppFile.readText())
        assertEquals("", q.backup)
    }
}
