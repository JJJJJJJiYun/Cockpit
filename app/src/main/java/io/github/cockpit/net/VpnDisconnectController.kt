package io.github.cockpit.net

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process
import android.provider.Settings
import android.service.quicksettings.TileService
import io.github.cockpit.session.AsyncLogcat as Log
import io.github.cockpit.shizuku.ShizukuTools
import io.github.cockpit.shizuku.shellQuote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal sealed class VpnInspectionSnapshot {
    data class Ready(
        val plan: VpnStopPlan,
        val targetLabels: List<String>,
        val protectedLabels: List<String>,
        val cmActiveVpn: Boolean,
        val flClashInstalled: Boolean,
    ) : VpnInspectionSnapshot()

    data class EngineNotReady(
        val cmActiveVpn: Boolean,
        val flClashInstalled: Boolean,
    ) : VpnInspectionSnapshot()
}

internal sealed class VpnDisconnectResult {
    data class Disconnected(
        val stoppedPackages: List<String>,
        val stoppedLabels: List<String>,
        val keptProtectedLabels: List<String>,
        val suppressDuplicateTileToast: Boolean = false,
    ) : VpnDisconnectResult()

    data class ProtectedOnly(val protectedLabels: List<String>) : VpnDisconnectResult()
    data object NoActiveVpn : VpnDisconnectResult()
    data class StillActiveAfterStop(
        val remainingPackages: List<String>,
        val remainingLabels: List<String>,
        val alwaysOnSuspected: Boolean,
    ) : VpnDisconnectResult()

    data class EngineNotReady(val cmActiveVpn: Boolean) : VpnDisconnectResult()
    data class UnsupportedVpn(val detail: String) : VpnDisconnectResult()
    data object UnknownOwner : VpnDisconnectResult()
    data object Busy : VpnDisconnectResult()
}

internal sealed class VpnTileToggleResult {
    data class Closed(val result: VpnDisconnectResult) : VpnTileToggleResult()
    data class StartedFlClash(
        val packageName: String,
        val label: String,
        val activeConfirmed: Boolean,
    ) : VpnTileToggleResult()

    data class StartFlClashViaActivity(
        val packageName: String,
        val label: String,
    ) : VpnTileToggleResult()

    data object FlClashNotInstalled : VpnTileToggleResult()
    data object Busy : VpnTileToggleResult()
}

/**
 * 识别、一键启动 FlClash 与一键关闭活跃 VPN 控制器（支持双模式）：
 * - 控制中心「VPN 开关」磁贴：[toggleFromTile] 实时检测——无任何 VPN 时一键启动 FlClash（优先 `<pkg>.action.START`），
 *   有任何 VPN 时不区分 App 全部关闭（FlClash 优先 `<pkg>.action.STOP` 优雅停，未退再 `am force-stop`）；
 * - 启动连接自动清理：[disconnectActiveVpns] 传 `preserveFlClash = true`，保留 FlClash、自动静默关闭其余第三方 VPN；
 * - 全部 Shell 查询与操作严格在 [Dispatchers.IO] 执行并带单飞防重入，绝不误杀 Cockpit 自身或系统组件。
 */
internal object VpnDisconnectController {
    private const val TAG = "VpnDisconnect"
    private const val MARKER_MGMT = "===VPN_MGMT==="
    private const val MARKER_CONN = "===CONN_NETS==="
    private const val APP_UID_MODULO = 100_000
    private const val VERIFY_POLL_ATTEMPTS = 4
    private const val VERIFY_POLL_DELAY_MS = 350L
    private const val GRACEFUL_STOP_POLL_ATTEMPTS = 3
    private const val GRACEFUL_STOP_POLL_DELAY_MS = 300L

    internal const val FLCLASH_QUICK_ACTION_FLAGS: Int =
        Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

    internal fun buildFlClashQuickActionAmCmd(userId: Int, packageName: String, actionSuffix: String): String {
        val safeUser = userId.coerceAtLeast(0)
        val action = "$packageName.action.$actionSuffix"
        val flagsHex = "0x%08x".format(java.util.Locale.ROOT, FLCLASH_QUICK_ACTION_FLAGS)
        return "timeout 3 am start --user $safeUser -f $flagsHex -a ${shellQuote(action)} -p ${shellQuote(packageName)}"
    }

    internal const val INSPECT_CMD =
        "timeout 3 sh -c 'echo \"$MARKER_MGMT\"; dumpsys vpn_management 2>/dev/null | head -n 200; " +
            "echo \"$MARKER_CONN\"; dumpsys connectivity 2>/dev/null | " +
            "sed -n \"/^Current Networks:/,\\\$p\" | " +
            "sed \"/^Network Requests:/q;/^Event log:/q;/^Validation logs:/q;/^Connectivity Diagnostics/q;/NetworkRequest \\[/d\" | " +
            "head -n 300'"

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val running = AtomicBoolean(false)
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun hasAnyActiveVpn(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
        if (CarWifiFailure.isActiveDefaultVpn(cm)) return true
        return runCatching {
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }

    fun openVpnSettings(context: Context): Boolean {
        val newTask = context !is Activity
        fun launch(action: String) {
            val intent = Intent(action).apply {
                if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
        return runCatching { launch(Settings.ACTION_VPN_SETTINGS) }
            .recoverCatching { launch(Settings.ACTION_SETTINGS) }
            .isSuccess
    }

    fun requestTileRefresh(context: Context) {
        val app = context.applicationContext
        runCatching {
            TileService.requestListeningState(app, ComponentName(app, VpnDisconnectTileService::class.java))
        }
    }

    /** 查找手机上已安装的 FlClash 包名（优先 `com.follow.clash`，兼容变体包名与显示名）。 */
    fun findInstalledFlClashPackage(context: Context): String? {
        val app = context.applicationContext
        val pm = app.packageManager
        val official = ActiveVpnInspector.FLCLASH_OFFICIAL_PACKAGE
        val officialInstalled = runCatching { pm.getApplicationInfo(official, 0) }.isSuccess
        if (officialInstalled) return official

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates = runCatching {
            pm.queryIntentActivities(launcherIntent, 0).mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                val label = runCatching { ri.loadLabel(pm)?.toString() }.getOrNull()
                pkg to label
            }
        }.getOrDefault(emptyList())
        return ActiveVpnInspector.selectFlClashPackage(candidates, app.packageName)
    }

    /** 构造拉起 FlClash 代理的 Intent（优先透明快捷入口 `<pkg>.action.START`，兜底主界面）。 */
    fun buildFlClashStartIntent(context: Context, packageName: String): Intent? {
        val app = context.applicationContext
        if (!ActiveVpnInspector.isSafeForceStopPackage(packageName, null, app.packageName)) return null
        val pm = app.packageManager
        val startActionIntent = Intent("$packageName.action.START")
            .setPackage(packageName)
            .addFlags(FLCLASH_QUICK_ACTION_FLAGS)
        val hasActionActivity = runCatching {
            pm.resolveActivity(startActionIntent, PackageManager.MATCH_DEFAULT_ONLY) != null
        }.getOrDefault(false)
        if (hasActionActivity) return startActionIntent
        return runCatching {
            pm.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }.getOrNull()
    }

    /** 只读检测当前活跃 VPN 归属与分流计划（用于控制中心磁贴状态刷新）。 */
    suspend fun inspectSnapshot(context: Context, preserveFlClash: Boolean): VpnInspectionSnapshot = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cmActive = hasAnyActiveVpn(app)
        val flClashInstalled = findInstalledFlClashPackage(app) != null
        if (!ShizukuTools.isReady) {
            return@withContext VpnInspectionSnapshot.EngineNotReady(cmActive, flClashInstalled)
        }
        val inspected = queryPlan(app, cmActive, preserveFlClash)
        if (inspected.shellUnavailable) {
            return@withContext VpnInspectionSnapshot.EngineNotReady(cmActive, flClashInstalled)
        }
        val plan = inspected.plan
        VpnInspectionSnapshot.Ready(
            plan = plan,
            targetLabels = plan.targetsToStop.map { displayName(app, it.primaryPackage) },
            protectedLabels = plan.protectedEntries.map { displayName(app, it.primaryPackage) },
            cmActiveVpn = cmActive,
            flClashInstalled = flClashInstalled,
        )
    }

    /**
     * 控制中心「VPN 开关」磁贴主动作：
     * - 实时检测到任意活跃 VPN → 关闭全部活跃第三方 VPN（不区分 App，FlClash 优先优雅停）；
     * - 实时检测到无任何活跃 VPN → 一键启动 FlClash 代理（引擎在线经 UID 2000 静默 `am start`，离线则交由磁贴拉起）。
     */
    suspend fun toggleFromTile(context: Context): VpnTileToggleResult {
        if (!running.compareAndSet(false, true)) return VpnTileToggleResult.Busy
        _busy.value = true
        val app = context.applicationContext
        try {
            return withContext(Dispatchers.IO) {
                val cmActive = hasAnyActiveVpn(app)
                if (!ShizukuTools.isReady) {
                    if (cmActive) {
                        Log.w(TAG, "VPN-TILE engine not ready with active VPN")
                        return@withContext VpnTileToggleResult.Closed(VpnDisconnectResult.EngineNotReady(cmActiveVpn = true))
                    }
                    val flPkg = findInstalledFlClashPackage(app) ?: return@withContext VpnTileToggleResult.FlClashNotInstalled
                    return@withContext VpnTileToggleResult.StartFlClashViaActivity(flPkg, displayName(app, flPkg))
                }

                val inspected = queryPlan(app, cmActive, preserveFlClash = false)
                if (inspected.shellUnavailable) {
                    if (cmActive) {
                        return@withContext VpnTileToggleResult.Closed(VpnDisconnectResult.EngineNotReady(cmActiveVpn = true))
                    }
                    val flPkg = findInstalledFlClashPackage(app) ?: return@withContext VpnTileToggleResult.FlClashNotInstalled
                    return@withContext VpnTileToggleResult.StartFlClashViaActivity(flPkg, displayName(app, flPkg))
                }

                val plan = inspected.plan
                val hasAnyVpn = plan.targetsToStop.isNotEmpty() ||
                    plan.unsupportedEntries.isNotEmpty() ||
                    plan.unidentifiableEntries.isNotEmpty() ||
                    cmActive
                if (hasAnyVpn) {
                    return@withContext VpnTileToggleResult.Closed(
                        closePlanLocked(app, inspected, cmActive, preserveFlClash = false),
                    )
                }

                // 无任何活跃 VPN：一键启动 FlClash
                val flPkg = findInstalledFlClashPackage(app) ?: return@withContext VpnTileToggleResult.FlClashNotInstalled
                val flLabel = displayName(app, flPkg)
                if (!ActiveVpnInspector.isSafeForceStopPackage(flPkg, null, app.packageName)) {
                    return@withContext VpnTileToggleResult.FlClashNotInstalled
                }
                val userId = (Process.myUid() / APP_UID_MODULO).coerceAtLeast(0)
                val cmd = buildFlClashQuickActionAmCmd(userId, flPkg, "START")
                val execRes = ShizukuTools.exec(cmd, timeoutMs = 4_000L)
                val startOk = ActiveVpnInspector.isAmStartSuccess(execRes.code, execRes.out, execRes.err)
                val errTail = if (!startOk) " out=${execRes.out.trim().take(120)} err=${execRes.err.trim().take(120)}" else ""
                Log.i(TAG, "VPN-TILE start FlClash user=$userId pkg=$flPkg ok=$startOk code=${execRes.code}$errTail")
                if (!startOk) {
                    return@withContext VpnTileToggleResult.StartFlClashViaActivity(flPkg, flLabel)
                }

                repeat(VERIFY_POLL_ATTEMPTS) {
                    delay(VERIFY_POLL_DELAY_MS)
                    val cmNow = hasAnyActiveVpn(app)
                    if (cmNow) {
                        return@withContext VpnTileToggleResult.StartedFlClash(flPkg, flLabel, activeConfirmed = true)
                    }
                    val after = queryPlan(app, cmActive = false, preserveFlClash = false)
                    if (!after.shellUnavailable && after.plan.targetsToStop.isNotEmpty()) {
                        return@withContext VpnTileToggleResult.StartedFlClash(flPkg, flLabel, activeConfirmed = true)
                    }
                }
                VpnTileToggleResult.StartedFlClash(flPkg, flLabel, activeConfirmed = false)
            }
        } finally {
            _busy.value = false
            running.set(false)
            requestTileRefresh(app)
        }
    }

    /**
     * 识别并一键关闭活跃的第三方 VPN：
     * - [preserveFlClash]=false：不区分 App，关闭包含 FlClash 在内的全部第三方 VPN；
     * - [preserveFlClash]=true：保留 FlClash，仅关闭其余第三方 VPN（用于启动连接自动清理与首页兜底）。
     */
    suspend fun disconnectActiveVpns(context: Context, preserveFlClash: Boolean): VpnDisconnectResult {
        if (!running.compareAndSet(false, true)) return VpnDisconnectResult.Busy
        _busy.value = true
        val app = context.applicationContext
        try {
            return withContext(Dispatchers.IO) {
                val cmActive = hasAnyActiveVpn(app)
                if (!ShizukuTools.isReady) {
                    Log.w(TAG, "VPN-DISCONNECT skipped: engine not ready cmActive=$cmActive preserveFlClash=$preserveFlClash")
                    return@withContext VpnDisconnectResult.EngineNotReady(cmActive)
                }

                val inspected = queryPlan(app, cmActive, preserveFlClash)
                if (inspected.shellUnavailable) {
                    Log.w(TAG, "VPN-DISCONNECT inspect shell failed code=${inspected.execCode} cmActive=$cmActive")
                    return@withContext VpnDisconnectResult.EngineNotReady(cmActive)
                }
                closePlanLocked(app, inspected, cmActive, preserveFlClash)
            }
        } finally {
            _busy.value = false
            running.set(false)
            requestTileRefresh(app)
        }
    }

    private suspend fun closePlanLocked(
        app: Context,
        inspected: QueryResult,
        cmActive: Boolean,
        preserveFlClash: Boolean,
    ): VpnDisconnectResult {
        val plan = inspected.plan
        val keptLabels = plan.protectedEntries.map { displayName(app, it.primaryPackage) }

        if (plan.targetsToStop.isEmpty()) {
            return when {
                plan.protectedEntries.isNotEmpty() -> {
                    Log.i(TAG, "VPN-DISCONNECT kept protected=${plan.protectedEntries.mapNotNull { it.primaryPackage }}")
                    VpnDisconnectResult.ProtectedOnly(keptLabels)
                }
                plan.unsupportedEntries.isNotEmpty() -> {
                    Log.w(TAG, "VPN-DISCONNECT unsupported=${plan.unsupportedEntries}")
                    VpnDisconnectResult.UnsupportedVpn(
                        plan.unsupportedEntries.firstOrNull()?.primaryPackage ?: "system_vpn",
                    )
                }
                plan.unidentifiableEntries.isNotEmpty() || cmActive -> {
                    Log.w(
                        TAG,
                        "VPN-INSPECT unidentifiable cmActive=$cmActive mgmtSample=${compactDiag(inspected.mgmtRaw)} connSample=${compactDiag(inspected.connRaw)}",
                    )
                    VpnDisconnectResult.UnknownOwner
                }
                else -> VpnDisconnectResult.NoActiveVpn
            }
        }

        val stoppedPkgs = mutableListOf<String>()
        val stoppedLabels = mutableListOf<String>()
        val needsForceStopVerify = mutableSetOf<String>()
        var allStoppedAreFlClash = true

        for (entry in plan.targetsToStop) {
            val userId = entry.userId.coerceAtLeast(0)
            for (pkg in entry.candidatePackages) {
                val label = resolveAppLabel(app, pkg)
                val isFlClash = ActiveVpnInspector.isProtectedFlClash(pkg, label)
                if (preserveFlClash && isFlClash) {
                    Log.i(TAG, "VPN-DISCONNECT skip protected pkg=$pkg")
                    continue
                }
                if (!ActiveVpnInspector.isSafeForceStopPackage(pkg, entry.ownerUid, app.packageName)) {
                    Log.w(TAG, "VPN-DISCONNECT reject unsafe pkg=$pkg uid=${entry.ownerUid}")
                    continue
                }

                // 磁贴关闭 FlClash 时优先发 <pkg>.action.STOP 优雅停止，保留授权与核心状态；未退再兜底 force-stop。
                var gracefullyStopped = false
                if (isFlClash) {
                    val stopCmd = buildFlClashQuickActionAmCmd(userId, pkg, "STOP")
                    val stopRes = ShizukuTools.exec(stopCmd, timeoutMs = 4_000L)
                    val stopOk = ActiveVpnInspector.isAmStartSuccess(stopRes.code, stopRes.out, stopRes.err)
                    val stopTail = if (!stopOk) " out=${stopRes.out.trim().take(120)} err=${stopRes.err.trim().take(120)}" else ""
                    Log.i(TAG, "VPN-DISCONNECT graceful-stop user=$userId pkg=$pkg ok=$stopOk code=${stopRes.code}$stopTail")
                    if (stopOk) {
                        for (poll in 0 until GRACEFUL_STOP_POLL_ATTEMPTS) {
                            delay(GRACEFUL_STOP_POLL_DELAY_MS)
                            val cmNow = hasAnyActiveVpn(app)
                            val check = queryPlan(app, cmNow, preserveFlClash = false)
                            val stillUp = if (check.shellUnavailable) {
                                cmNow
                            } else {
                                check.plan.targetsToStop.any { it.userId == userId && pkg in it.candidatePackages }
                            }
                            if (!stillUp) {
                                gracefullyStopped = true
                                break
                            }
                        }
                    }
                } else {
                    allStoppedAreFlClash = false
                }

                if (!gracefullyStopped) {
                    val cmd = "timeout 3 am force-stop --user $userId ${shellQuote(pkg)}"
                    val execRes = ShizukuTools.exec(cmd, timeoutMs = 4_000L)
                    val errTail = if (execRes.code != 0) " err=${execRes.err.trim().take(120)}" else ""
                    Log.i(TAG, "VPN-DISCONNECT force-stop user=$userId pkg=$pkg preserveFlClash=$preserveFlClash code=${execRes.code}$errTail")
                    needsForceStopVerify.add(pkg)
                }

                if (pkg !in stoppedPkgs) {
                    stoppedPkgs.add(pkg)
                    stoppedLabels.add(label ?: pkg)
                }
            }
        }

        if (stoppedPkgs.isEmpty()) {
            return if (keptLabels.isNotEmpty()) {
                VpnDisconnectResult.ProtectedOnly(keptLabels)
            } else {
                VpnDisconnectResult.UnsupportedVpn("rejected")
            }
        }

        if (needsForceStopVerify.isEmpty()) {
            return VpnDisconnectResult.Disconnected(
                stoppedPackages = stoppedPkgs,
                stoppedLabels = stoppedLabels,
                keptProtectedLabels = keptLabels,
                suppressDuplicateTileToast = ActiveVpnInspector.shouldSuppressDuplicateFlClashStopToast(
                    stoppedCount = stoppedPkgs.size,
                    forceStoppedCount = 0,
                    allStoppedAreFlClash = allStoppedAreFlClash,
                ),
            )
        }

        var remainingTargets: List<ActiveVpnEntry> = emptyList()
        repeat(VERIFY_POLL_ATTEMPTS) {
            delay(VERIFY_POLL_DELAY_MS)
            val cmAfter = hasAnyActiveVpn(app)
            val afterQuery = queryPlan(app, cmAfter, preserveFlClash)
            if (afterQuery.shellUnavailable) {
                if (!cmAfter) {
                    return VpnDisconnectResult.Disconnected(
                        stoppedPackages = stoppedPkgs,
                        stoppedLabels = stoppedLabels,
                        keptProtectedLabels = keptLabels,
                    )
                }
                remainingTargets = plan.targetsToStop.filter { entry ->
                    entry.candidatePackages.any { it in needsForceStopVerify }
                }
            } else {
                remainingTargets = afterQuery.plan.targetsToStop.filter { entry ->
                    entry.candidatePackages.any { it in needsForceStopVerify }
                }
                if (remainingTargets.isEmpty()) {
                    return VpnDisconnectResult.Disconnected(
                        stoppedPackages = stoppedPkgs,
                        stoppedLabels = stoppedLabels,
                        keptProtectedLabels = keptLabels,
                    )
                }
            }
        }

        val remainingPkgs = remainingTargets.flatMap { it.candidatePackages }.filter { it in needsForceStopVerify }.distinct()
        val alwaysOn = remainingTargets.any { it.alwaysOn || it.lockdown }
        Log.w(TAG, "VPN-DISCONNECT still active after force-stop pkgs=$remainingPkgs alwaysOn=$alwaysOn")
        return VpnDisconnectResult.StillActiveAfterStop(
            remainingPackages = remainingPkgs,
            remainingLabels = remainingPkgs.map { displayName(app, it) },
            alwaysOnSuspected = alwaysOn,
        )
    }

    private data class QueryResult(
        val plan: VpnStopPlan,
        val mgmtRaw: String,
        val connRaw: String,
        val execCode: Int,
        val shellUnavailable: Boolean,
    )

    private suspend fun queryPlan(app: Context, cmActive: Boolean, preserveFlClash: Boolean): QueryResult {
        val raw = ShizukuTools.exec(INSPECT_CMD, timeoutMs = 4_500L)
        if (raw.code < 0 && raw.out.isBlank()) {
            return QueryResult(
                plan = VpnStopPlan(emptyList(), emptyList(), emptyList(), emptyList()),
                mgmtRaw = "",
                connRaw = "",
                execCode = raw.code,
                shellUnavailable = true,
            )
        }
        val (mgmtRaw, connRaw) = splitInspectOutput(raw.out)
        val connEntries = ActiveVpnInspector.parseConnectivityNetworks(connRaw)
        val mgmtRecords = ActiveVpnInspector.parseVpnManagement(mgmtRaw)

        // 先尝试本地 PackageManager 反查，失败或受包可见性限制时按用户缓存 pm list packages -U
        val pmCacheByUser = HashMap<Int, String>()
        val resolvedUidCache = HashMap<Int, List<String>>()

        val uidsToResolve = buildSet {
            connEntries.mapNotNullTo(this) { it.ownerUid }
            mgmtRecords.mapNotNullTo(this) { it.ownerUid }
        }
        for (uid in uidsToResolve) {
            val localPkgs = runCatching { app.packageManager.getPackagesForUid(uid)?.toList().orEmpty() }
                .getOrDefault(emptyList())
            if (localPkgs.isNotEmpty()) {
                resolvedUidCache[uid] = localPkgs
            } else if (uid >= 0) {
                val userId = uid / APP_UID_MODULO
                val pmOut = pmCacheByUser.getOrPut(userId) {
                    ShizukuTools.exec(
                        "timeout 2 pm list packages -U --user $userId 2>/dev/null",
                        timeoutMs = 3_000L,
                    ).out
                }
                resolvedUidCache[uid] = ActiveVpnInspector.parsePmPackagesOutput(pmOut, uid)
            }
        }

        val combined = ActiveVpnInspector.combineActiveVpns(
            connEntries = connEntries,
            mgmtRecords = mgmtRecords,
            cmReportsActiveVpn = cmActive,
            resolveUidPackages = { uid -> resolvedUidCache[uid].orEmpty() },
        )
        val plan = ActiveVpnInspector.planDisconnect(
            entries = combined,
            selfPackage = app.packageName,
            preserveFlClash = preserveFlClash,
            labelResolver = { pkg -> resolveAppLabel(app, pkg) },
        )
        return QueryResult(plan, mgmtRaw, connRaw, raw.code, shellUnavailable = false)
    }

    private fun splitInspectOutput(out: String): Pair<String, String> {
        val mgmtIdx = out.indexOf(MARKER_MGMT)
        val connIdx = out.indexOf(MARKER_CONN)
        if (mgmtIdx < 0 && connIdx < 0) return "" to out
        val mgmt = if (mgmtIdx >= 0) {
            val start = mgmtIdx + MARKER_MGMT.length
            val end = if (connIdx > start) connIdx else out.length
            out.substring(start, end)
        } else {
            ""
        }
        val conn = if (connIdx >= 0) {
            out.substring(connIdx + MARKER_CONN.length)
        } else {
            ""
        }
        return mgmt to conn
    }

    private fun resolveAppLabel(app: Context, packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        return runCatching {
            val info = app.packageManager.getApplicationInfo(packageName, 0)
            app.packageManager.getApplicationLabel(info)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun displayName(app: Context, packageName: String?): String {
        if (packageName.isNullOrBlank()) return "VPN"
        return resolveAppLabel(app, packageName) ?: packageName
    }

    private fun compactDiag(raw: String): String =
        raw.lineSequence()
            .filter { line ->
                line.contains("NetworkAgentInfo") ||
                    line.contains("Transports:") ||
                    line.contains("VpnTransportInfo") ||
                    line.contains("OwnerUid") ||
                    line.contains("mOwnerUID") ||
                    line.contains("mPackage") ||
                    line.contains("Active package") ||
                    line.contains("Active vpn type")
            }
            .take(6)
            .joinToString(" | ") { it.trim().take(120) }
}
