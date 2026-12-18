package io.github.hypercar.session

import android.os.Build
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.VideoStats
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.shizuku.shellQuote
import io.github.hypercar.spike.SpikeShell
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal object OplusDeviceBrand {
    fun isOplus(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): Boolean {
        val m = manufacturer.lowercase(Locale.ROOT)
        val b = brand.lowercase(Locale.ROOT)
        return m in setOf("oppo", "oneplus", "realme") || b in setOf("oppo", "oneplus", "realme")
    }
}

/**
 * OPPO / ColorOS「设备快连」自动暂停与恢复（Shizuku）。
 *
 * 原则：
 * 1. 只修改严格白名单内的布尔快连开关，绝不触碰蓝牙总开关、Wi-Fi、定位、Car+ 等核心键；
 * 2. 修改前先将原值持久化落盘，应用异常退出后下次启动仍可兜底恢复；
 * 3. 若 ROM 禁止 shell 写入或未找到已知键，只记录不含隐私的键名诊断，绝不阻断连接。
 */
internal class OppoQuickConnectGuard(
    private val exec: suspend (String, Long) -> ExecResult = { cmd, timeout -> ShizukuTools.exec(cmd, timeout) },
    private val shizukuReady: () -> Boolean = { ShizukuTools.isReady },
    private val readBackup: () -> String = { SettingsStore.oppoQuickConnectBackup },
    private val writeBackup: (String) -> Boolean = SettingsStore::commitOppoQuickConnectBackup,
    private val debugLogEnabled: () -> Boolean = { SettingsStore.debugLogEnabled },
    private val worker: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val suspendTimeoutMs: Long = SUSPEND_TOTAL_TIMEOUT_MS,
    private val userServiceGet: suspend (String, String) -> String = { authority, key ->
        SpikeShell.probeOplusAppSetting(authority, key)
    },
    private val userServicePut: suspend (String, String, String) -> String = { authority, key, value ->
        SpikeShell.setOplusAppSetting(authority, key, value)
    },
) {
    internal data class SettingEntry(val namespace: String, val key: String, val originalValue: String) {
        fun serialize(): String = "$namespace|$key|$originalValue"
    }

    private data class ProbePlan(
        val activeTargets: List<SettingEntry>,
        val alreadyOffTargets: List<SettingEntry>,
    ) {
        val allRestoreTargets: List<SettingEntry> get() = activeTargets + alreadyOffTargets
    }

    private val lock = Mutex()
    private var owner = 0L

    // doExec reads stdout before waitForTimeout. Bound the shell itself and the connection's
    // wait independently. An overdue Binder transaction retains the mutex until it returns.
    suspend fun suspendIfEnabled(attempt: Long, enabled: Boolean, log: (String) -> Unit): Int {
        if (!enabled) return 0
        val startedNs = System.nanoTime()
        val pending = worker.async {
            lock.withLock {
                if (attempt < owner) return@withLock 0
                owner = attempt
                if (!shizukuReady()) {
                    log("CARPLUS-QC: attempt=$attempt 跳过暂停（Shizuku 未就绪）")
                    return@withLock 0
                }
                val existing = readBackup()
                if (parseBackup(existing).isNotEmpty()) {
                    log("CARPLUS-QC: attempt=$attempt 沿用待恢复备份，未再次写入")
                    return@withLock 0
                }
                val debug = debugLogEnabled()
                val plan = probeTargets(debug, log)
                val allBackup = plan.allRestoreTargets
                if (allBackup.isEmpty()) return@withLock 0
                currentCoroutineContext().ensureActive()
                if (!writeBackup(serializeBackup(allBackup))) {
                    writeBackup(existing) // commit may have updated the in-memory preference
                    log("CARPLUS-QC: attempt=$attempt 备份提交失败，跳过暂停")
                    return@withLock 0
                }
                if (plan.activeTargets.isEmpty()) {
                    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                    val summary = plan.alreadyOffTargets.joinToString { "${it.namespace}/${it.key}->${it.originalValue}" }
                    log("CARPLUS-QC: attempt=$attempt 设备快连当前已关闭，已登记断连自动开启 [$summary] elapsedMs=$elapsedMs")
                    return@withLock 0
                }
                val targets = plan.activeTargets
                // Retain uncertain and already-off keys so disconnect always turns quick-connect back on;
                // only drop keys with an unrecognized third value belonging to the user.
                val outcome = change(targets, restore = false)
                val ownedBackup = allBackup - outcome.userThirdValue
                if (ownedBackup.size != allBackup.size) {
                    writeBackup(serializeBackup(ownedBackup))
                }
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                val summary = targets.joinToString {
                    "${it.namespace}/${it.key}:${it.originalValue}->${offValueFor(it.namespace, it.key, it.originalValue)}"
                }
                val errSuffix = if ((!outcome.ok || outcome.changed.size < targets.size) && outcome.errorSnippet.isNotEmpty())
                    " err=${outcome.errorSnippet}" else ""
                val usvcFallbackSuffix = if (outcome.usvcFallbackNote.isNotEmpty())
                    " usvc_fallback=[${outcome.usvcFallbackNote}]" else ""
                log("CARPLUS-QC: attempt=$attempt 已确认暂停 ${outcome.changed.size}/${targets.size} 项 [$summary] " +
                    "code=${outcome.exitCode} elapsedMs=$elapsedMs channel=${outcome.channel}" +
                    usvcFallbackSuffix +
                    (if (outcome.alreadyTarget.isNotEmpty()) "（已关闭=${outcome.alreadyTarget.size}，断连将自动开启）" else "") +
                    (if (plan.alreadyOffTargets.isNotEmpty()) "（另登记已关闭项断连开启=${plan.alreadyOffTargets.size}）" else "") +
                    (if (outcome.userThirdValue.isNotEmpty()) "（用户改写=${outcome.userThirdValue.size}）" else "") +
                    errSuffix)
                outcome.changed.size
            }
        }
        return try {
            withTimeoutOrNull(suspendTimeoutMs) { pending.await() } ?: run {
                log("CARPLUS-QC: attempt=$attempt 暂停超时（>${suspendTimeoutMs}ms），不阻塞建连")
                0
            }
        } finally {
            pending.cancel()
        }
    }

    /**
     * 优先通过常驻 UID 2000 Shizuku UserService（`<20ms`）探测国行 ColorOS 12–17 `AppSettingsProvider`
     * （`key_settings_strengthen_service_oaf`）；UserService 未绑定或失败时回退 Shell `content call`。
     * 若返回 `0` 说明本机快连当前已关闭，仍短路跳过无意义的 `settings list`，但登记开启目标值以便断连自动打开。
     * 未命中时依次回退海外版 `secure/oaf_scan_disabled`（反向极性 `0`=开）及旧白名单。
     */
    private suspend fun probeTargets(debug: Boolean, log: (String) -> Unit): ProbePlan {
        val usvcStartNs = System.nanoTime()
        val usvcNotes = mutableListOf<String>()
        for ((ns, authority) in listOf(NS_OPLUS_APP_SECURE to AUTH_OPLUS_APP, NS_HEYTAP_APP_SECURE to AUTH_HEYTAP_APP)) {
            val resp = userServiceGet(authority, KEY_DOMESTIC_OAF)
            if (resp == "unbound") {
                usvcNotes.add("unbound")
                break
            }
            val normalized = parseUserServiceValue(resp)
            if (normalized != null && isSafeKey(ns, KEY_DOMESTIC_OAF)) {
                val usvcMs = (System.nanoTime() - usvcStartNs) / 1_000_000L
                if (debug) log("CARPLUS-QC: 国行开关(usvc)=$ns/$KEY_DOMESTIC_OAF=$normalized elapsedMs=$usvcMs ($resp)")
                return if (isActiveSwitchValue(ns, KEY_DOMESTIC_OAF, normalized)) {
                    ProbePlan(activeTargets = listOf(SettingEntry(ns, KEY_DOMESTIC_OAF, normalized)), alreadyOffTargets = emptyList())
                } else {
                    val restoreValue = onValueFor(ns, KEY_DOMESTIC_OAF, normalized)
                    if (restoreValue != null) {
                        ProbePlan(
                            activeTargets = emptyList(),
                            alreadyOffTargets = listOf(SettingEntry(ns, KEY_DOMESTIC_OAF, restoreValue)),
                        )
                    } else {
                        ProbePlan(emptyList(), emptyList())
                    }
                }
            }
            usvcNotes.add("$ns:${resp.take(90)}")
        }
        val usvcNote = usvcNotes.joinToString("; ").take(140)

        val appScript = """
            export PATH="${'$'}PATH:/system/bin:/system_ext/bin"
            probe_app() {
                ns="${'$'}1"
                uri="${'$'}2"
                raw=$(content call --uri "${'$'}uri" --method GET_secure --arg $KEY_DOMESTIC_OAF)
                rc=${'$'}?
                ${parseBundleValueShell("raw", "val")}
                if [ "${'$'}rc" -eq 0 ] && { [ "${'$'}val" = "0" ] || [ "${'$'}val" = "1" ]; }; then
                    echo "${'$'}ns/$KEY_DOMESTIC_OAF=${'$'}val"
                    exit 0
                fi
                snippet=$(printf '%s' "${'$'}raw" | tr '\r\n' ' ' | cut -c1-120)
                if [ "${'$'}rc" -ne 0 ]; then
                    echo "err:${'$'}ns:rc=${'$'}rc:${'$'}snippet"
                else
                    echo "miss:${'$'}ns:${'$'}snippet"
                fi
            }
            if command -v content >/dev/null 2>&1; then
                probe_app "$NS_OPLUS_APP_SECURE" "$URI_OPLUS_APP_SECURE"
                probe_app "$NS_HEYTAP_APP_SECURE" "$URI_HEYTAP_APP_SECURE"
            else
                echo "err:no_content_bin:PATH=${'$'}PATH"
            fi
        """.trimIndent()
        val probeStartNs = System.nanoTime()
        val appResult = batch(appScript, shellSec = CONTENT_CALL_FAST_TIMEOUT_SEC, execMs = CONTENT_CALL_FAST_EXEC_MS)
        val probeMs = (System.nanoTime() - probeStartNs) / 1_000_000L
        var domesticMissDetail = ""
        val appStderr = appResult.err.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" | ").take(160)
        val usvcFallbackSuffix = if (usvcNote.isNotEmpty()) " usvc_fallback=[$usvcNote]" else ""
        if (!appResult.ok) {
            val err = appStderr.ifEmpty { appResult.out.lineSequence().firstOrNull()?.trim().orEmpty().take(160) }
            log("CARPLUS-QC: 国行开关探测失败 code=${appResult.code} elapsedMs=$probeMs channel=shell$usvcFallbackSuffix" +
                if (err.isNotEmpty()) " err=$err" else "")
        } else {
            val lines = appResult.out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val domesticLine = lines.firstOrNull {
                it.startsWith("$NS_OPLUS_APP_SECURE/") || it.startsWith("$NS_HEYTAP_APP_SECURE/")
            }
            if (domesticLine != null) {
                val ns = domesticLine.substringBefore('/')
                val kv = domesticLine.substringAfter('/')
                val key = kv.substringBefore('=')
                val value = kv.substringAfter('=', "")
                if (debug || usvcNote.isNotEmpty()) {
                    log("CARPLUS-QC: 国行开关=$ns/$key=$value elapsedMs=$probeMs channel=shell$usvcFallbackSuffix")
                }
                if (isSafeKey(ns, key)) {
                    return if (isActiveSwitchValue(ns, key, value)) {
                        ProbePlan(activeTargets = listOf(SettingEntry(ns, key, value)), alreadyOffTargets = emptyList())
                    } else {
                        val restoreValue = onValueFor(ns, key, value)
                        if (restoreValue != null) {
                            ProbePlan(
                                activeTargets = emptyList(),
                                alreadyOffTargets = listOf(SettingEntry(ns, key, restoreValue)),
                            )
                        } else {
                            ProbePlan(emptyList(), emptyList())
                        }
                    }
                }
            } else {
                val errLines = lines.filter { it.startsWith("err:") }
                if (errLines.isNotEmpty() || appStderr.isNotEmpty()) {
                    val detailParts = buildList {
                        if (errLines.isNotEmpty()) add("detail=${errLines.joinToString("; ").take(180)}")
                        if (appStderr.isNotEmpty()) add("err=$appStderr")
                    }.joinToString(" ")
                    log("CARPLUS-QC: 国行开关探测异常 elapsedMs=$probeMs channel=shell$usvcFallbackSuffix $detailParts")
                } else if (usvcNote.isNotEmpty() && usvcNote != "unbound") {
                    log("CARPLUS-QC: 国行开关未命中，转海外/旧白名单探测 elapsedMs=$probeMs channel=shell$usvcFallbackSuffix")
                }
                domesticMissDetail = lines.filter { it.startsWith("miss:") }.joinToString("; ").take(160)
                    .ifEmpty {
                        val rawOut = appResult.out.replace('\n', '|').trim().take(120)
                        "empty(code=${appResult.code},ms=$probeMs,outLen=${appResult.out.length},raw=${rawOut.ifEmpty { "<empty>" }})"
                    }
            }
        }

        // Export / legacy fallback: 3 namespace dumps + explicit oaf_scan_disabled check.
        val script = ALLOWED_SETTINGS_NAMESPACES.joinToString("\n") { ns ->
            """settings list $ns | grep -iE 'connect|discover|oaf_scan_disabled' | sed 's|^|$ns/|'"""
        }
        val result = batch(script, shellSec = SETTINGS_SHELL_TIMEOUT_SEC, execMs = SETTINGS_EXEC_TIMEOUT_MS)
        if (!result.ok) return ProbePlan(emptyList(), emptyList())
        val listedByNs = ALLOWED_SETTINGS_NAMESPACES.associateWith { ns ->
            result.out.lineSequence()
                .filter { it.startsWith("$ns/") }
                .joinToString("\n") { it.removePrefix("$ns/") }
        }
        if (debug) {
            val candidates = ALLOWED_SETTINGS_NAMESPACES.flatMap { ns ->
                scanDynamicCandidates(ns, listedByNs[ns].orEmpty())
            }
            val domesticSuffix = if (domesticMissDetail.isNotEmpty()) " domestic=$domesticMissDetail" else ""
            val usvcSuffix = if (usvcNote.isNotEmpty()) " usvc_fallback=[$usvcNote]" else ""
            log("CARPLUS-QC: 候选=" + candidates.take(12).joinToString {
                "${it.namespace}/${it.key}=${it.originalValue}"
            } + domesticSuffix + usvcSuffix)
        }
        val activeTargets = extractKnownActiveTargets(listedByNs)
        val activeKeys = activeTargets.mapTo(mutableSetOf()) { it.namespace to it.key }
        val alreadyOffTargets = extractKnownOffTargets(listedByNs).filterNot { (it.namespace to it.key) in activeKeys }
        return ProbePlan(activeTargets = activeTargets, alreadyOffTargets = alreadyOffTargets)
    }

    suspend fun restoreIfNeeded(
        attempt: Long,
        reason: String,
        log: (String) -> Unit,
        valid: () -> Boolean = { true },
    ): Int = lock.withLock {
        if (!valid() || attempt < owner) return@withLock 0
        owner = attempt
        val entries = parseBackup(readBackup())
        if (entries.isEmpty()) return@withLock 0
        if (!shizukuReady()) {
            log("CARPLUS-QC: attempt=$attempt 暂缓恢复 ${entries.size} 项（$reason，Shizuku 未就绪，保留备份）")
            return@withLock 0
        }
        val startedNs = System.nanoTime()
        val outcome = try {
            change(entries, restore = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log("CARPLUS-QC: attempt=$attempt 恢复异常 ${error.javaClass.simpleName}（$reason），保留备份")
            return@withLock 0
        }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        val restored = outcome.changed + outcome.alreadyTarget
        val cleared = restored + outcome.userThirdValue
        if (cleared.isNotEmpty()) writeBackup(serializeBackup(entries - cleared))
        val summary = entries.joinToString { "${it.namespace}/${it.key}->${it.originalValue}" }
        val errSuffix = if ((!outcome.ok || restored.size < entries.size) && outcome.errorSnippet.isNotEmpty())
            " err=${outcome.errorSnippet}" else ""
        val usvcFallbackSuffix = if (outcome.usvcFallbackNote.isNotEmpty())
            " usvc_fallback=[${outcome.usvcFallbackNote}]" else ""
        log("CARPLUS-QC: attempt=$attempt 已确认恢复 ${restored.size}/${entries.size} 项 [$summary]（$reason）" +
            "code=${outcome.exitCode} elapsedMs=$elapsedMs channel=${outcome.channel}" +
            usvcFallbackSuffix +
            (if (outcome.userThirdValue.isNotEmpty()) "，释放用户改写=${outcome.userThirdValue.size}" else "") +
            errSuffix)
        restored.size
    }

    private suspend fun batch(script: String, shellSec: Int, execMs: Long): ExecResult {
        currentCoroutineContext().ensureActive()
        return exec("timeout $shellSec sh -c ${shellQuote(script)}", execMs)
    }

    private data class ChangeOutcome(
        val changed: Set<SettingEntry>,
        val alreadyTarget: Set<SettingEntry>,
        val userThirdValue: Set<SettingEntry>,
        val ok: Boolean = true,
        val exitCode: Int = 0,
        val errorSnippet: String = "",
        val channel: String = "shell",
        val usvcFallbackNote: String = "",
    )

    // Only literals from KNOWN_CANDIDATES and validated boolean values enter this script.
    // Separate receipts:
    // - changed:$i : matched expected `from`, wrote `to`, and read back `to` (or confirmed PUT_secure exit 0 on fast suspend)
    // - already:$i : already equalled `to` before our write (user/system already toggled it)
    // - third:$i   : read a third value belonging to the user; leave untouched and release ownership
    private suspend fun change(entries: List<SettingEntry>, restore: Boolean): ChangeOutcome {
        var usvcFallbackNote = ""
        if (entries.isNotEmpty() && entries.all { appProviderAuthority(it.namespace) != null }) {
            val (usvcOutcome, note) = tryUserServiceChange(entries, restore)
            if (usvcOutcome != null) return usvcOutcome
            usvcFallbackNote = note
        }
        val usesContentCall = entries.any { appProviderUri(it.namespace) != null }
        val bodyScript = entries.mapIndexed { index, entry ->
            require(isSafeKey(entry.namespace, entry.key))
            val off = requireNotNull(offValueFor(entry.namespace, entry.key, entry.originalValue))
            val from = if (restore) off else entry.originalValue
            val to = if (restore) entry.originalValue else off
            val providerUri = appProviderUri(entry.namespace)
            if (providerUri != null && !restore) {
                val toNorm = if (isTruthySwitch(to)) "1" else "0"
                // Verified suspend path: AOSP `content` catches provider exceptions and can still exit 0,
                // so always read back with GET_secure after PUT_secure to confirm the switch actually flipped.
                """
                    if content call --uri $providerUri --method PUT_secure --arg ${entry.key} --extra value:s:$to >/dev/null; then
                        if raw2=$(content call --uri $providerUri --method GET_secure --arg ${entry.key}); then
                            ${parseBundleValueShell("raw2", "value2")}
                            if [ "${'$'}value2" = "$toNorm" ]; then echo changed:$index; fi
                        fi
                    fi
                """.trimIndent()
            } else if (providerUri != null) {
                val fromNorm = if (isTruthySwitch(from)) "1" else "0"
                val toNorm = if (isTruthySwitch(to)) "1" else "0"
                // Full verified restore path: normalize boolean aliases (true/false -> 1/0) so `false`
                // is never misclassified as user-owned `third`; parse errors or `null` retain backup.
                """
                    if raw=$(content call --uri $providerUri --method GET_secure --arg ${entry.key}); then
                        ${parseBundleValueShell("raw", "value")}
                        if [ "${'$'}value" = "$fromNorm" ]; then
                            if content call --uri $providerUri --method PUT_secure --arg ${entry.key} --extra value:s:$to >/dev/null; then
                                if raw2=$(content call --uri $providerUri --method GET_secure --arg ${entry.key}); then
                                    ${parseBundleValueShell("raw2", "value2")}
                                    if [ "${'$'}value2" = "$toNorm" ]; then echo changed:$index; fi
                                fi
                            fi
                        elif [ "${'$'}value" = "$toNorm" ]; then echo already:$index
                        fi
                    fi
                """.trimIndent()
            } else {
                val address = "${entry.namespace} ${entry.key}"
                """
                    if value=$(settings get $address); then
                        if [ "${'$'}value" = "$from" ]; then
                            settings put $address $to >/dev/null
                            if value=$(settings get $address) && [ "${'$'}value" = "$to" ]; then echo changed:$index; fi
                        elif [ "${'$'}value" = "$to" ]; then echo already:$index
                        else echo third:$index
                        fi
                    fi
                """.trimIndent()
            }
        }.joinToString("\n")
        val script = if (usesContentCall) {
            "export PATH=\"${'$'}PATH:/system/bin:/system_ext/bin\"\n$bodyScript"
        } else {
            bodyScript
        }
        val (shellSec, execMs) = when {
            usesContentCall -> CONTENT_CALL_RESTORE_TIMEOUT_SEC to CONTENT_CALL_RESTORE_EXEC_MS
            else -> SETTINGS_SHELL_TIMEOUT_SEC to SETTINGS_EXEC_TIMEOUT_MS
        }
        val result = batch(script, shellSec = shellSec, execMs = execMs)
        val errSnippet = result.err.lineSequence().firstOrNull()?.trim().orEmpty().take(120)
        if (!result.ok) return ChangeOutcome(
            emptySet(), emptySet(), emptySet(),
            ok = false, exitCode = result.code, errorSnippet = errSnippet,
            channel = "shell", usvcFallbackNote = usvcFallbackNote,
        )
        val receipts = result.out.lineSequence().toSet()
        return ChangeOutcome(
            changed = entries.filterIndexed { index, _ -> "changed:$index" in receipts || "ok:$index" in receipts }.toSet(),
            alreadyTarget = entries.filterIndexed { index, _ -> "already:$index" in receipts }.toSet(),
            userThirdValue = entries.filterIndexed { index, _ -> "third:$index" in receipts }.toSet(),
            ok = true,
            exitCode = result.code,
            errorSnippet = errSnippet,
            channel = "shell",
            usvcFallbackNote = usvcFallbackNote,
        )
    }

    /** Fast `<30ms` UserService path for ColorOS domestic AppSettingsProvider; returns null + fallback reason to fall back to shell. */
    private suspend fun tryUserServiceChange(entries: List<SettingEntry>, restore: Boolean): Pair<ChangeOutcome?, String> {
        val changed = mutableSetOf<SettingEntry>()
        val already = mutableSetOf<SettingEntry>()
        for (entry in entries) {
            require(isSafeKey(entry.namespace, entry.key))
            val authority = appProviderAuthority(entry.namespace) ?: return null to "unsupported_ns:${entry.namespace}"
            val off = requireNotNull(offValueFor(entry.namespace, entry.key, entry.originalValue))
            val from = if (restore) off else entry.originalValue
            val to = if (restore) entry.originalValue else off
            val fromNorm = if (isTruthySwitch(from)) "1" else "0"
            val toNorm = if (isTruthySwitch(to)) "1" else "0"
            if (restore) {
                val currentResp = userServiceGet(authority, entry.key)
                val currentNorm = parseUserServiceValue(currentResp)
                    ?: return null to "get:${currentResp.take(90)}"
                when (currentNorm) {
                    toNorm -> already.add(entry)
                    fromNorm -> {
                        val putResp = userServicePut(authority, entry.key, toNorm)
                        if (parseUserServiceValue(putResp) != toNorm) {
                            return null to "put:${putResp.take(90)}"
                        }
                        changed.add(entry)
                    }
                    else -> return null to "unexpected_val:$currentNorm"
                }
            } else {
                val putResp = userServicePut(authority, entry.key, toNorm)
                if (parseUserServiceValue(putResp) != toNorm) {
                    return null to "put:${putResp.take(90)}"
                }
                changed.add(entry)
            }
        }
        return ChangeOutcome(
            changed = changed,
            alreadyTarget = already,
            userThirdValue = emptySet(),
            ok = true,
            exitCode = 0,
            channel = "usvc",
        ) to ""
    }

    companion object {
        internal const val NS_OPLUS_APP_SECURE = "oplus_app_secure"
        internal const val NS_HEYTAP_APP_SECURE = "heytap_app_secure"
        internal const val AUTH_OPLUS_APP = "com.oplus.appplatform.settings"
        internal const val AUTH_HEYTAP_APP = "com.heytap.appplatform.settings"
        internal const val URI_OPLUS_APP_SECURE = "content://$AUTH_OPLUS_APP/secure"
        internal const val URI_HEYTAP_APP_SECURE = "content://$AUTH_HEYTAP_APP/secure"
        internal const val KEY_DOMESTIC_OAF = "key_settings_strengthen_service_oaf"
        internal const val KEY_EXPORT_OAF_DISABLED = "oaf_scan_disabled"

        internal const val SETTINGS_SHELL_TIMEOUT_SEC = 2
        internal const val SETTINGS_EXEC_TIMEOUT_MS = 2_000L
        internal const val CONTENT_CALL_FAST_TIMEOUT_SEC = 5
        internal const val CONTENT_CALL_FAST_EXEC_MS = 5_500L
        internal const val CONTENT_CALL_RESTORE_TIMEOUT_SEC = 8
        internal const val CONTENT_CALL_RESTORE_EXEC_MS = 8_500L
        internal const val SUSPEND_TOTAL_TIMEOUT_MS = 16_000L

        /**
         * POSIX BRE `sed` extractor that only reads standalone `value=` inside a complete, flat,
         * closed `Result: Bundle[{...}]` line (stripping outer delimiters, rejecting ANY residual
         * `{`/`}`/`[`/`]` to block nested maps/bundles/concatenations, rejecting duplicate `value=`,
         * and matching comma-delimited `,value=...,`) and normalizes `true`/`false` to `1`/`0`.
         */
        private fun parseBundleValueShell(rawVar: String, outVar: String): String =
            """$outVar=$(printf '%s\n' "${'$'}$rawVar" | tr -d '\r' | sed -n '/^Result: Bundle\[{.*}]${'$'}/{ s/^Result: Bundle\[{//; s/}]${'$'}//; /[{}]/d; /[][]/d; s/^/,/; s/${'$'}/,/; s/, /,/g; /,value=.*,value=/d; s/.*,\(value=\)\([^,]*\),.*/\2/p; }' | head -n 1); case "${'$'}$outVar" in true|TRUE) $outVar=1 ;; false|FALSE) $outVar=0 ;; esac"""

        private val ALLOWED_SETTINGS_NAMESPACES = listOf("secure", "global", "system")
        private val SAFE_KEY_REGEX = Regex("^[a-zA-Z0-9._-]+$")
        private val MATCH_KEYWORD_REGEX = Regex("(quick[_-]?connect|fast[_-]?connect|nearby[_-]?device[_-]?discover|device[_-]?quick[_-]?discover|synergy[_-]?discover|oaf_scan_disabled)", RegexOption.IGNORE_CASE)
        private val FORBIDDEN_KEYWORD_REGEX = Regex("(bluetooth_on|bluetooth_name|wifi|airplane|usb|adb|location|nfc|ocar|carlife|hotspot|tether|mobile_data|keyguard|lock|screen)", RegexOption.IGNORE_CASE)

        internal val KNOWN_CANDIDATES: List<Pair<String, String>> = listOf(
            // ColorOS 12–17 CN real switch (AppSettingsProvider, 1=ON, 0=OFF)
            NS_OPLUS_APP_SECURE to KEY_DOMESTIC_OAF,
            NS_HEYTAP_APP_SECURE to KEY_DOMESTIC_OAF,
            // ColorOS Export real switch (Settings.Secure, inverted: 0=ON, 1=OFF)
            "secure" to KEY_EXPORT_OAF_DISABLED,
            // Legacy ColorOS / OnePlus / realme fallback whitelist
            "secure" to "oplus_quick_connect_switch",
            "global" to "oplus_quick_connect_switch",
            "system" to "oplus_quick_connect_switch",
            "secure" to "quick_connect_switch",
            "global" to "quick_connect_switch",
            "system" to "quick_connect_switch",
            "secure" to "heytap_quick_connect_switch",
            "global" to "heytap_quick_connect_switch",
            "secure" to "oplus_device_quick_connect",
            "global" to "oplus_device_quick_connect",
            "secure" to "oplus_bt_quick_connect",
            "global" to "oplus_bt_quick_connect",
            "secure" to "nearby_device_discover_switch",
            "global" to "nearby_device_discover_switch",
            "secure" to "coloros_quick_connect_enable",
            "global" to "coloros_quick_connect_enable",
        )

        internal fun appProviderAuthority(namespace: String): String? = when (namespace) {
            NS_OPLUS_APP_SECURE -> AUTH_OPLUS_APP
            NS_HEYTAP_APP_SECURE -> AUTH_HEYTAP_APP
            else -> null
        }

        internal fun appProviderUri(namespace: String): String? = when (namespace) {
            NS_OPLUS_APP_SECURE -> URI_OPLUS_APP_SECURE
            NS_HEYTAP_APP_SECURE -> URI_HEYTAP_APP_SECURE
            else -> null
        }

        internal fun parseUserServiceValue(response: String): String? {
            if (!response.startsWith("ok ")) return null
            val marker = " value="
            val idx = response.lastIndexOf(marker)
            if (idx < 0) return null
            val raw = response.substring(idx + marker.length).substringBefore(' ').trim()
            return when {
                raw == "1" || raw.equals("true", ignoreCase = true) -> "1"
                raw == "0" || raw.equals("false", ignoreCase = true) -> "0"
                else -> null
            }
        }

        internal fun isInvertedSwitch(namespace: String, key: String): Boolean =
            namespace == "secure" && key == KEY_EXPORT_OAF_DISABLED

        internal fun isSafeKey(namespace: String, key: String): Boolean =
            (namespace to key) in KNOWN_CANDIDATES

        private fun diagnosticKey(key: String): Boolean =
                key.length in 3..96 &&
                SAFE_KEY_REGEX.matches(key) &&
                !FORBIDDEN_KEYWORD_REGEX.containsMatchIn(key)

        internal fun isTruthySwitch(value: String): Boolean = value == "1" || value.equals("true", ignoreCase = true)

        internal fun isFalsySwitch(value: String): Boolean = value == "0" || value.equals("false", ignoreCase = true)

        internal fun isActiveSwitchValue(namespace: String, key: String, value: String): Boolean =
            if (isInvertedSwitch(namespace, key)) isFalsySwitch(value) else isTruthySwitch(value)

        internal fun isAllowedSwitchValue(value: String): Boolean =
            isFalsySwitch(value) || isTruthySwitch(value)

        internal fun onValueFor(namespace: String, key: String, sampleValue: String): String? {
            if (!isAllowedSwitchValue(sampleValue)) return null
            val numeric = sampleValue == "0" || sampleValue == "1"
            return if (isInvertedSwitch(namespace, key)) {
                if (numeric) "0" else "false"
            } else {
                if (numeric) "1" else "true"
            }
        }

        internal fun offValueFor(namespace: String, key: String, originalValue: String): String? =
            if (isInvertedSwitch(namespace, key)) {
                when {
                    originalValue == "0" -> "1"
                    originalValue.equals("false", ignoreCase = true) -> "true"
                    else -> null
                }
            } else {
                offValueFor(originalValue)
            }

        internal fun offValueFor(originalValue: String): String? = when {
            originalValue == "1" -> "0"
            originalValue.equals("true", ignoreCase = true) -> "false"
            else -> null
        }

        internal fun scanDynamicCandidates(namespace: String, settingsListOutput: String): List<SettingEntry> {
            if (namespace !in ALLOWED_SETTINGS_NAMESPACES) return emptyList()
            val out = mutableListOf<SettingEntry>()
            for (rawLine in settingsListOutput.lineSequence()) {
                val sep = rawLine.indexOf('=')
                if (sep <= 0) continue
                val key = rawLine.substring(0, sep).trim()
                val value = rawLine.substring(sep + 1).trim()
                if (!diagnosticKey(key)) continue
                if (!isSafeKey(namespace, key) && !MATCH_KEYWORD_REGEX.containsMatchIn(key)) continue
                if (!isAllowedSwitchValue(value)) continue
                out.add(SettingEntry(namespace, key, value))
            }
            return out
        }

        internal fun extractKnownActiveTargets(listedByNamespace: Map<String, String>): List<SettingEntry> {
            val found = mutableListOf<SettingEntry>()
            for ((ns, output) in listedByNamespace) {
                if (ns !in ALLOWED_SETTINGS_NAMESPACES) continue
                for (rawLine in output.lineSequence()) {
                    val sep = rawLine.indexOf('=')
                    if (sep <= 0) continue
                    val key = rawLine.substring(0, sep).trim()
                    val value = rawLine.substring(sep + 1).trim()
                    if (isSafeKey(ns, key) && isActiveSwitchValue(ns, key, value)) {
                        found.add(SettingEntry(ns, key, value))
                    }
                }
            }
            return found.distinctBy { it.namespace to it.key }
        }

        internal fun extractKnownOffTargets(listedByNamespace: Map<String, String>): List<SettingEntry> {
            val found = mutableListOf<SettingEntry>()
            for ((ns, output) in listedByNamespace) {
                if (ns !in ALLOWED_SETTINGS_NAMESPACES) continue
                for (rawLine in output.lineSequence()) {
                    val sep = rawLine.indexOf('=')
                    if (sep <= 0) continue
                    val key = rawLine.substring(0, sep).trim()
                    val value = rawLine.substring(sep + 1).trim()
                    // Only register already-off restore for verified real switches (Export oaf_scan_disabled);
                    // domestic AppSettingsProvider keys are already handled in probeTargets.
                    if (ns == "secure" && key == KEY_EXPORT_OAF_DISABLED && isSafeKey(ns, key) && !isActiveSwitchValue(ns, key, value)) {
                        val restoreValue = onValueFor(ns, key, value) ?: continue
                        found.add(SettingEntry(ns, key, restoreValue))
                    }
                }
            }
            return found.distinctBy { it.namespace to it.key }
        }

        internal fun serializeBackup(entries: List<SettingEntry>): String =
            entries.joinToString("\n") { it.serialize() }

        internal fun parseBackup(raw: String): List<SettingEntry> =
            raw.lineSequence().mapNotNull { line ->
                val parts = line.trim().split('|')
                if (parts.size != 3) return@mapNotNull null
                val (ns, key, value) = parts
                if (!isSafeKey(ns, key) || !isActiveSwitchValue(ns, key, value)) return@mapNotNull null
                SettingEntry(ns, key, value)
            }.distinctBy { it.namespace to it.key }.toList()
    }
}

/** Submit from the callback thread in arrival order. Only the IO consumer touches system mode. */
internal class CarPlusNightModeBridge(
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
    private val exec: suspend (String, Long) -> ExecResult = { cmd, timeout -> ShizukuTools.exec(cmd, timeout) },
    private val shizukuReady: () -> Boolean = { ShizukuTools.isReady },
    private val readBackup: () -> String = { SettingsStore.carPlusNightModeBackup },
    private val writeBackup: (String) -> Boolean = SettingsStore::commitCarPlusNightModeBackup,
    private val debounceMs: Long = 800L,
) {
    private val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val debounceLock = Any()
    private var pendingDebounce: Job? = null
    private var appliedAttempt = 0L
    private var owner = 0L
    private var overridden = false
    private var lastObserved: String? = null

    init {
        scope.launch {
            for (event in events) {
                try {
                    event()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    log("CARPLUS-NIGHT: 同步异常 ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private suspend fun currentMode(): String? {
        val res = exec("timeout 2 cmd uimode night", 2_000)
        if (!res.ok) return null
        return MODE_REGEX.find(res.out)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
    }

    private fun accept(attempt: Long): Boolean {
        if (attempt < owner) return false
        if (attempt != owner) {
            overridden = false
            lastObserved = null
        }
        owner = attempt
        return true
    }

    private fun parseBackup(raw: String): Triple<String, String?, String?> {
        if (raw.isBlank()) return Triple("", null, null)
        val parts = raw.split('|')
        return Triple(
            parts.getOrNull(0).orEmpty(),
            parts.getOrNull(1)?.takeIf { it.isNotEmpty() },
            parts.getOrNull(2)?.takeIf { it.isNotEmpty() },
        )
    }

    fun apply(attempt: Long, night: Boolean, enabled: () -> Boolean) {
        val shouldDebounce = synchronized(debounceLock) {
            if (attempt < appliedAttempt) return
            pendingDebounce?.cancel()
            pendingDebounce = null
            if (debounceMs > 0L && attempt == appliedAttempt) {
                pendingDebounce = scope.launch {
                    delay(debounceMs)
                    enqueueApply(attempt, night, enabled)
                }
                true
            } else {
                if (attempt > appliedAttempt) appliedAttempt = attempt
                false
            }
        }
        if (!shouldDebounce) enqueueApply(attempt, night, enabled)
    }

    private fun enqueueApply(attempt: Long, night: Boolean, enabled: () -> Boolean) {
        events.trySend {
            if (!enabled() || !accept(attempt) || overridden || !shizukuReady()) return@trySend
            val current = currentMode() ?: return@trySend
            val backup = readBackup()
            val (savedOriginal, confirmed, pending) = parseBackup(backup)
            val original = savedOriginal.ifEmpty { current }
            val allowedCurrent = when {
                backup.isEmpty() -> setOf(lastObserved ?: current)
                confirmed != null || pending != null -> setOfNotNull(confirmed, pending)
                else -> setOf(original)
            }
            if (current !in RESTORABLE_MODES || current !in allowedCurrent) {
                overridden = true
                if (backup.isNotEmpty()) writeBackup("")
                log("CARPLUS-NIGHT: 用户已调整系统模式，停止本轮同步")
                return@trySend
            }
            lastObserved = current
            val target = if (night) "yes" else "no"
            if (current == target || original !in RESTORABLE_MODES || !enabled()) return@trySend
            // Persist original|confirmed|pending so a mid-write Shizuku drop never misclassifies
            // the previous confirmed mode as a user override during subsequent restore.
            val pendingBackup = "$original|$current|$target"
            if (!writeBackup(pendingBackup)) {
                writeBackup(backup)
                log("CARPLUS-NIGHT: 备份提交失败，跳过同步")
                return@trySend
            }
            if (!enabled()) {
                writeBackup(backup)
                return@trySend
            }
            val result = exec("timeout 2 cmd uimode night $target", 2_000)
            val verified = currentMode()
            lastObserved = verified ?: target
            when (verified) {
                target -> writeBackup("$original|$target")
                current -> writeBackup(backup) // request was ignored, keep prior ownership
                // verified == null: leave original|confirmed|pending intact for safe recovery
            }
            log("CARPLUS-NIGHT: 同步目标=$target exit=${result.code} verified=${verified == target}")
        }
    }

    fun restoreIfNeeded(attempt: Long, reason: String, valid: () -> Boolean = { true }) {
        synchronized(debounceLock) {
            if (attempt >= appliedAttempt) {
                pendingDebounce?.cancel()
                pendingDebounce = null
            }
        }
        events.trySend {
            if (!valid() || !accept(attempt)) return@trySend
            val backup = readBackup()
            val (original, confirmed, pending) = parseBackup(backup)
            if (original !in RESTORABLE_MODES || !shizukuReady()) return@trySend
            val current = currentMode() ?: return@trySend
            if (current != original) {
                if (!valid()) return@trySend
                // Legacy backups contained only the original. We only ever wrote yes or no.
                val ownedModes = setOfNotNull(confirmed, pending)
                val ownsCurrent = ownedModes.isEmpty() || current in ownedModes
                if (current !in setOf("yes", "no") || !ownsCurrent || overridden) {
                    writeBackup("")
                    return@trySend
                }
                exec("timeout 2 cmd uimode night $original", 2_000)
                if (currentMode() != original) return@trySend
            }
            lastObserved = original
            if (writeBackup("")) log("CARPLUS-NIGHT: 已确认恢复=$original（$reason）")
        }
    }

    companion object {
        private val RESTORABLE_MODES = setOf("yes", "no", "auto")
        private val MODE_REGEX = Regex("""Night mode:\s*(yes|no|auto|custom)\b""", RegexOption.IGNORE_CASE)
    }
}

/** A missing first frame is diagnostic only. Source reopens belong to CarWithEntryGate. */
internal fun CoroutineScope.scheduleCarPlusVideoDiagnostic(
    currentVideo: () -> VideoStats?,
    log: (String) -> Unit,
): Job = launch {
    delay(10_000L)
    val video = currentVideo() ?: return@launch
    log("CARPLUS-VIDEO: 连接 10s frames=${video.frames} fps=${video.fps} kbps=${video.kbps}")
}

internal fun PipelineDiagnostics.hasCarPlusVideo(): Boolean =
    active && recordAccepted && screenOwned == true && videoChannelReady &&
        videoStream == "READY" && writtenFrames > 0 && !videoProjectionFailed && activationFailure == null

/** Delay is cancellable. Binder calls are serialized by the consumer, never under the scheduling lock. */
internal class CarPlusScreenPowerGuard(
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
    private val setPower: (Boolean) -> Boolean = { on -> SpikeShell.setPhysicalScreenPower(on) },
    private val shellReady: () -> Boolean = { SpikeShell.userServiceBinder != null },
    private val readPending: () -> Boolean = { SettingsStore.carPlusScreenRestorePending },
    private val writePending: (Boolean) -> Boolean = SettingsStore::commitCarPlusScreenRestorePending,
    private val graceDelayMs: Long = 5_000L,
    private val onShellNeeded: () -> Unit = {},
) {
    private val work = Channel<() -> Unit>(Channel.UNLIMITED)
    private val generation = AtomicLong()
    private var scheduled: Job? = null
    private var video: Long? = null
    private var waitingForShellOff: Pair<Long, () -> Boolean>? = null
    // Worker-only. An uncertain OFF must be treated like an actual OFF until ON succeeds.
    private var dimmedByGuard = false
    private var activeOff = false

    init {
        scope.launch {
            for (operation in work) {
                try {
                    operation()
                } catch (error: Exception) {
                    log("CARPLUS-SCREEN: 电源操作异常 ${error.javaClass.simpleName}")
                }
            }
        }
    }

    @Synchronized fun scheduleOff(videoGeneration: Long, stillCurrent: () -> Boolean) {
        if (video == videoGeneration && waitingForShellOff?.first != videoGeneration) return
        if (video != null && video != videoGeneration) restore("视频代次变化")
        waitingForShellOff = null
        video = videoGeneration
        val ticket = generation.incrementAndGet()
        scheduled?.cancel()
        scheduled = scope.launch {
            delay(graceDelayMs)
            work.trySend {
                fun valid() = stillCurrent() && generation.get() == ticket
                if (!valid()) return@trySend
                if (!shellReady()) {
                    synchronized(this@CarPlusScreenPowerGuard) {
                        if (generation.get() == ticket) waitingForShellOff = videoGeneration to stillCurrent
                    }
                    onShellNeeded()
                    log("CARPLUS-SCREEN: Shell 暂不可用，等待重绑后重试息屏")
                    return@trySend
                }
                if (dimmedByGuard || readPending()) {
                    turnOn("上轮息屏尚未恢复")
                    if (dimmedByGuard) return@trySend
                }
                if (!writePending(true)) {
                    writePending(false)
                    return@trySend
                }
                if (!valid()) {
                    writePending(false)
                    return@trySend
                }
                dimmedByGuard = true
                val ok = runCatching { setPower(false) }.getOrDefault(false)
                activeOff = ok && valid()
                log("CARPLUS-SCREEN: 自动息屏 ok=$ok")
                if (!activeOff) turnOn("息屏失败或请求已失效")
            }
        }
    }

    @Synchronized fun videoLost() {
        if (video != null || waitingForShellOff != null) restore("主屏资源或视频通道丢失")
    }

    @Synchronized fun restore(reason: String) {
        generation.incrementAndGet()
        video = null
        waitingForShellOff = null
        scheduled?.cancel()
        scheduled = null
        work.trySend {
            activeOff = false
            turnOn(reason)
        }
    }

    fun retryPending(reason: String) {
        work.trySend {
            if (!activeOff) turnOn(reason)
            val deferred = synchronized(this@CarPlusScreenPowerGuard) {
                if (shellReady() && !dimmedByGuard && !readPending()) waitingForShellOff else null
            }
            if (deferred != null && deferred.second()) {
                scheduleOff(deferred.first, deferred.second)
            }
        }
    }

    private fun turnOn(reason: String) {
        if (!dimmedByGuard && !readPending()) return
        dimmedByGuard = true
        val ok = shellReady() && runCatching { setPower(true) }.getOrDefault(false)
        if (ok && writePending(false)) dimmedByGuard = false
        if (!ok && !shellReady()) onShellNeeded()
        log("CARPLUS-SCREEN: 恢复物理屏电源 ok=$ok（$reason）")
    }
}
