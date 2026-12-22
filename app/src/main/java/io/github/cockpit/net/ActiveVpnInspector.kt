package io.github.cockpit.net

import java.util.Locale

/**
 * 当前系统中检测到的单条活跃 VPN 通道记录（由 `dumpsys connectivity` 与 `dumpsys vpn_management` 联合解析）。
 */
internal data class ActiveVpnEntry(
    val userId: Int,
    val ownerUid: Int? = null,
    val candidatePackages: List<String> = emptyList(),
    val isLegacyOrPlatform: Boolean = false,
    val alwaysOn: Boolean = false,
    val lockdown: Boolean = false,
) {
    val primaryPackage: String? get() = candidatePackages.firstOrNull()
}

/**
 * `dumpsys vpn_management` 中的单用户快照记录。
 */
internal data class VpnMgmtRecord(
    val userId: Int,
    val packageName: String? = null,
    val ownerUid: Int? = null,
    val isLegacyOrPlatform: Boolean = false,
    val alwaysOn: Boolean = false,
    val lockdown: Boolean = false,
    val hasActiveEvidence: Boolean = false,
)

/**
 * 一键关闭 VPN 的分流计划：严格区分待关闭目标、受保护的 FlClash、系统/原生 VPN 与无法识别项。
 */
internal data class VpnStopPlan(
    val targetsToStop: List<ActiveVpnEntry>,
    val protectedEntries: List<ActiveVpnEntry>,
    val unsupportedEntries: List<ActiveVpnEntry>,
    val unidentifiableEntries: List<ActiveVpnEntry>,
)

/**
 * 纯逻辑活跃 VPN 解析与安全分流器（无 Android 运行时依赖，便于本地 JVM 单测）：
 * - 以 `dumpsys connectivity` 的 `Current Networks:` 段作为活跃 VPN 主数据源，绝不扫描 `Event log:` 等历史日志；
 * - 仅当 `ConnectivityManager` 确认存在活跃 VPN 且 `connectivity` 未匹配到块时，才回退 `dumpsys vpn_management` 中带活跃证据的记录，杜绝误杀曾准备但当前已断开的空闲 App；
 * - 明确保留 FlClash（`com.follow.clash` 及其变体/显示名），并严禁强停 Cockpit 自身、系统核心包、系统 UID 或非法包名。
 */
internal object ActiveVpnInspector {

    const val FLCLASH_OFFICIAL_PACKAGE = "com.follow.clash"
    private const val APP_UID_MODULO = 100_000
    private const val FIRST_APPLICATION_UID = 10_000
    private const val LEGACY_VPN_TOKEN = "[Legacy VPN]"

    private val VALID_PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    private val FLCLASH_PACKAGE_SEGMENT_REGEX = Regex("(^|\\.)flclash($|\\.)")

    private val BLOCKED_SYSTEM_PACKAGES = setOf(
        "android",
        "system",
        "com.android.shell",
        "com.android.systemui",
        "com.android.vpndialogs",
        "com.android.networkstack",
        "com.google.android.networkstack",
        "com.android.phone",
        "com.android.settings",
        "io.github.cockpit",
    )

    private val CONN_STOP_SECTION_REGEX = Regex(
        "^\\s*(Network Requests:|NetworkFactories|Event log:|Validation logs:|Connectivity Diagnostics|MultinetworkPolicyTracker|DefaultNetwork\\b)",
    )
    private val AGENT_START_REGEX = Regex("\\bNetworkAgentInfo\\s*[{\\[]")
    private val VPN_TRANSPORT_REGEX = Regex("Transports:\\s*[^\\n\\]]*\\bVPN\\b|\\bVpnTransportInfo\\b|ni\\{[^}]*VPN\\[\\]")
    private val DISCONNECTED_STATE_REGEX = Regex("\\bDISCONNECTED\\b")
    private val OWNER_UID_REGEX = Regex("(?:OwnerUid|mOwnerUID|ownerUid)\\s*[:=]\\s*(\\d+)")
    private val ADMIN_UID_REGEX = Regex("AdministratorUids:\\s*\\[\\s*(\\d+)")
    private val VPN_TYPE_REGEX = Regex("VpnTransportInfo\\{[^}]*\\btype\\s*=\\s*(\\d+)")
    private val INLINE_VPN_PKG_REGEX = Regex("VPN:\\[([^\\]]+)]|\\bpackageName\\s*=\\s*([^\\s,}\\]]+)")

    private val MGMT_STOP_SECTION_REGEX = Regex("^\\s*(Locks and States:|History:|Event log:)")
    private val MGMT_USER_COLON_REGEX = Regex("^\\s*(\\d+):(?:\\s+(.*)|\\s*)$")
    private val MGMT_USER_HEADER_REGEX = Regex("^\\s*(?:User\\s+|Vpn\\[)(\\d+)[:\\]]\\s*(.*)$")
    private val MGMT_ACTIVE_PKG_REGEX = Regex("Active package name:\\s*([^\\r\\n]+)")
    private val MGMT_MPKG_REGEX = Regex("\\bmPackage\\s*[:=]\\s*([^\\s,}\\]]+|\\[Legacy VPN])")
    private val MGMT_CONFIG_USER_REGEX = Regex("^\\s*user\\s*:\\s*([^\\r\\n]+)")
    private val MGMT_TYPE_REGEX = Regex("(?:Active vpn type|mVpnType)\\s*[:=]\\s*(\\d+)")
    private val MGMT_INTERFACE_REGEX = Regex("\\bmInterface\\s*[:=]\\s*([^\\s,}\\]]+)")
    private val ALWAYS_ON_TRUE_REGEX = Regex("\\b(?:mAlwaysOn|alwaysOn)\\s*[:=]\\s*true\\b")
    private val LOCKDOWN_TRUE_REGEX = Regex("\\b(?:mLockdown|lockdown)\\s*[:=]\\s*true\\b")
    private val PM_PACKAGE_UID_REGEX = Regex("^package:(\\S+)\\s+uid:(\\d+)\\s*$")

    /**
     * 解析 `dumpsys connectivity` 前段（`Current Networks:`）中当前活跃的 VPN `NetworkAgentInfo`。
     */
    fun parseConnectivityNetworks(dumpsysConnectivityHead: String): List<ActiveVpnEntry> {
        if (dumpsysConnectivityHead.isBlank()) return emptyList()
        val lines = dumpsysConnectivityHead.lineSequence().toList()
        val hasCurrentHeader = lines.any { it.trimStart().startsWith("Current Networks:") }

        var inSection = !hasCurrentHeader
        val blocks = mutableListOf<StringBuilder>()
        var currentBlock: StringBuilder? = null

        for (line in lines) {
            if (!inSection) {
                if (line.trimStart().startsWith("Current Networks:")) {
                    inSection = true
                }
                continue
            }
            if (CONN_STOP_SECTION_REGEX.containsMatchIn(line)) {
                break
            }
            if (AGENT_START_REGEX.containsMatchIn(line)) {
                currentBlock = StringBuilder(line).append('\n')
                blocks.add(currentBlock)
            } else {
                currentBlock?.append(line)?.append('\n')
            }
        }

        val entries = mutableListOf<ActiveVpnEntry>()
        for (blockBuilder in blocks) {
            val block = blockBuilder.toString()
            if (!VPN_TRANSPORT_REGEX.containsMatchIn(block)) continue
            if (DISCONNECTED_STATE_REGEX.containsMatchIn(block)) continue

            val ownerUid = OWNER_UID_REGEX.find(block)?.groupValues?.get(1)?.toIntOrNull()
                ?: ADMIN_UID_REGEX.find(block)?.groupValues?.get(1)?.toIntOrNull()
            val vpnType = VPN_TYPE_REGEX.find(block)?.groupValues?.get(1)?.toIntOrNull()
            val inlineRaw = INLINE_VPN_PKG_REGEX.find(block)?.let { m ->
                m.groupValues[1].ifBlank { m.groupValues[2] }
            }?.trim()

            val isLegacyToken = inlineRaw.equals(LEGACY_VPN_TOKEN, ignoreCase = true)
            val inlinePkg = sanitizePackageToken(inlineRaw)
            val isLegacyOrPlatform = isLegacyToken || (vpnType != null && vpnType != 1)
            val userId = ownerUid?.let { it / APP_UID_MODULO } ?: 0

            entries.add(
                ActiveVpnEntry(
                    userId = userId,
                    ownerUid = ownerUid,
                    candidatePackages = listOfNotNull(inlinePkg),
                    isLegacyOrPlatform = isLegacyOrPlatform,
                ),
            )
        }
        return entries
    }

    /**
     * 解析 `dumpsys vpn_management` 的多用户 / 单用户记录。
     */
    fun parseVpnManagement(dumpsysVpnManagement: String): List<VpnMgmtRecord> {
        if (dumpsysVpnManagement.isBlank()) return emptyList()
        val lines = dumpsysVpnManagement.lineSequence().toList()
        val sections = mutableListOf<Pair<Int, MutableList<String>>>()
        var currentSection: Pair<Int, MutableList<String>>? = null

        for (line in lines) {
            if (MGMT_STOP_SECTION_REGEX.containsMatchIn(line)) {
                break
            }
            val colonMatch = MGMT_USER_COLON_REGEX.find(line)
            val headerMatch = if (colonMatch == null) MGMT_USER_HEADER_REGEX.find(line) else null
            if (colonMatch != null) {
                val userId = colonMatch.groupValues[1].toIntOrNull() ?: continue
                val remainder = colonMatch.groupValues[2].trim()
                val buf = mutableListOf<String>()
                if (remainder.isNotEmpty()) buf.add("HEADER_PKG=$remainder")
                currentSection = userId to buf
                sections.add(currentSection)
            } else if (headerMatch != null) {
                val userId = headerMatch.groupValues[1].toIntOrNull() ?: continue
                val remainder = headerMatch.groupValues[2].trim()
                val buf = mutableListOf<String>()
                if (remainder.isNotEmpty()) buf.add("HEADER_PKG=$remainder")
                currentSection = userId to buf
                sections.add(currentSection)
            } else {
                if (currentSection == null) {
                    if (line.contains("mPackage") || line.contains("Active package name:") || line.contains("mOwnerUID")) {
                        currentSection = 0 to mutableListOf()
                        sections.add(currentSection)
                    }
                }
                currentSection?.second?.add(line)
            }
        }

        val records = mutableListOf<VpnMgmtRecord>()
        for ((userId, secLines) in sections) {
            val text = secLines.joinToString("\n")
            val activePkgRaw = MGMT_ACTIVE_PKG_REGEX.find(text)?.groupValues?.get(1)?.trim()
            val mPkgRaw = MGMT_MPKG_REGEX.find(text)?.groupValues?.get(1)?.trim()
            val configUserRaw = secLines.firstNotNullOfOrNull { MGMT_CONFIG_USER_REGEX.find(it)?.groupValues?.get(1)?.trim() }
            val headerRaw = secLines.firstOrNull { it.startsWith("HEADER_PKG=") }?.removePrefix("HEADER_PKG=")?.trim()

            val chosenRaw = listOf(activePkgRaw, mPkgRaw, configUserRaw, headerRaw)
                .firstOrNull { !it.isNullOrBlank() && !isEmptyToken(it) }
            val isLegacyToken = chosenRaw.equals(LEGACY_VPN_TOKEN, ignoreCase = true)
            val pkg = sanitizePackageToken(chosenRaw)
            val ownerUid = OWNER_UID_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
            val vpnType = MGMT_TYPE_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
            val isLegacyOrPlatform = isLegacyToken || (vpnType != null && vpnType != 1)
            val alwaysOn = ALWAYS_ON_TRUE_REGEX.containsMatchIn(text)
            val lockdown = LOCKDOWN_TRUE_REGEX.containsMatchIn(text)

            val iface = MGMT_INTERFACE_REGEX.find(text)?.groupValues?.get(1)?.trim()
            val hasIface = !iface.isNullOrBlank() && !isEmptyToken(iface)
            val hasConnected = text.contains("CONNECTED/CONNECTED")
            val hasActivePkgLine = !activePkgRaw.isNullOrBlank() && !isEmptyToken(activePkgRaw)
            val isDisconnected = DISCONNECTED_STATE_REGEX.containsMatchIn(text) && !hasConnected
            val hasActiveEvidence = !isDisconnected && (hasIface || hasConnected || hasActivePkgLine)

            if (pkg != null || ownerUid != null || isLegacyOrPlatform || hasActiveEvidence) {
                records.add(
                    VpnMgmtRecord(
                        userId = ownerUid?.let { it / APP_UID_MODULO } ?: userId,
                        packageName = pkg,
                        ownerUid = ownerUid,
                        isLegacyOrPlatform = isLegacyOrPlatform,
                        alwaysOn = alwaysOn,
                        lockdown = lockdown,
                        hasActiveEvidence = hasActiveEvidence,
                    ),
                )
            }
        }
        return records
    }

    /**
     * 解析 `pm list packages -U` 输出，返回指定 UID 对应的全部包名。
     */
    fun parsePmPackagesOutput(pmOut: String, targetUid: Int): List<String> {
        if (pmOut.isBlank() || targetUid < 0) return emptyList()
        val result = LinkedHashSet<String>()
        for (line in pmOut.lineSequence()) {
            val m = PM_PACKAGE_UID_REGEX.matchEntire(line.trim()) ?: continue
            val uid = m.groupValues[2].toIntOrNull() ?: continue
            if (uid == targetUid) {
                sanitizePackageToken(m.groupValues[1])?.let(result::add)
            }
        }
        return result.toList()
    }

    /**
     * 联合 `dumpsys connectivity` 与 `dumpsys vpn_management` 产出当前活跃 VPN 列表。
     */
    fun combineActiveVpns(
        connEntries: List<ActiveVpnEntry>,
        mgmtRecords: List<VpnMgmtRecord>,
        cmReportsActiveVpn: Boolean,
        resolveUidPackages: (Int) -> List<String>,
    ): List<ActiveVpnEntry> {
        if (connEntries.isNotEmpty()) {
            return connEntries.map { conn ->
                val mgmt = mgmtRecords.firstOrNull { rec ->
                    conn.ownerUid != null && rec.ownerUid == conn.ownerUid
                } ?: mgmtRecords.firstOrNull { rec ->
                    (conn.ownerUid == null && rec.userId == conn.userId && rec.hasActiveEvidence) ||
                        (conn.ownerUid != null && rec.ownerUid == null && rec.userId == conn.userId && rec.hasActiveEvidence)
                }
                val uid = conn.ownerUid ?: mgmt?.ownerUid
                val packages = LinkedHashSet<String>()
                conn.candidatePackages.forEach { sanitizePackageToken(it)?.let(packages::add) }
                mgmt?.packageName?.let { sanitizePackageToken(it)?.let(packages::add) }
                if (uid != null) {
                    resolveUidPackages(uid).forEach { sanitizePackageToken(it)?.let(packages::add) }
                }
                ActiveVpnEntry(
                    userId = uid?.let { it / APP_UID_MODULO } ?: conn.userId,
                    ownerUid = uid,
                    candidatePackages = packages.toList(),
                    isLegacyOrPlatform = conn.isLegacyOrPlatform || (mgmt?.isLegacyOrPlatform == true),
                    alwaysOn = conn.alwaysOn || (mgmt?.alwaysOn == true),
                    lockdown = conn.lockdown || (mgmt?.lockdown == true),
                )
            }
        }

        if (!cmReportsActiveVpn) {
            return emptyList()
        }

        val activeMgmt = mgmtRecords.filter { it.hasActiveEvidence }
        return activeMgmt.map { rec ->
            val packages = LinkedHashSet<String>()
            rec.packageName?.let { sanitizePackageToken(it)?.let(packages::add) }
            if (rec.ownerUid != null) {
                resolveUidPackages(rec.ownerUid).forEach { sanitizePackageToken(it)?.let(packages::add) }
            }
            ActiveVpnEntry(
                userId = rec.userId,
                ownerUid = rec.ownerUid,
                candidatePackages = packages.toList(),
                isLegacyOrPlatform = rec.isLegacyOrPlatform,
                alwaysOn = rec.alwaysOn,
                lockdown = rec.lockdown,
            )
        }
    }

    /**
     * 判断是否为受保护的 FlClash（按用户明确规则永远保留不关）。
     */
    fun isProtectedFlClash(packageName: String?, appLabel: String? = null): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (pkg == "com.follow.clash" || pkg.startsWith("com.follow.clash.")) return true
        if (pkg.isNotEmpty() && FLCLASH_PACKAGE_SEGMENT_REGEX.containsMatchIn(pkg)) return true
        val label = appLabel?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (label == "flclash" || label.startsWith("flclash")) return true
        return false
    }

    /**
     * 校验包名与 UID 是否允许执行 `am force-stop`（拦截系统包、自身包、系统 UID 与非法字符）。
     */
    fun isSafeForceStopPackage(
        packageName: String?,
        ownerUid: Int?,
        selfPackage: String = "io.github.cockpit",
    ): Boolean {
        val pkg = packageName?.trim() ?: return false
        if (!VALID_PACKAGE_REGEX.matches(pkg)) return false
        if (pkg.equals(selfPackage, ignoreCase = true)) return false
        if (pkg in BLOCKED_SYSTEM_PACKAGES) return false
        if (ownerUid != null && (ownerUid < 0 || ownerUid % APP_UID_MODULO < FIRST_APPLICATION_UID)) {
            return false
        }
        return true
    }

    /**
     * 将活跃 VPN 列表去重并分流为待关闭目标、受保护 FlClash、系统/不可强停 VPN 与无法识别项。
     * - [preserveFlClash]=true：自动连接清理模式，保留 FlClash，关闭其余所有合法第三方 VPN；
     * - [preserveFlClash]=false：控制中心磁贴模式，不区分 App，关闭包括 FlClash 在内的全部合法第三方 VPN。
     */
    fun planDisconnect(
        entries: List<ActiveVpnEntry>,
        selfPackage: String = "io.github.cockpit",
        preserveFlClash: Boolean = true,
        labelResolver: (String) -> String? = { null },
    ): VpnStopPlan {
        val dedup = LinkedHashMap<String, ActiveVpnEntry>()
        for (entry in entries) {
            val key = "${entry.userId}:${entry.primaryPackage ?: entry.ownerUid ?: "unknown_${entry.isLegacyOrPlatform}"}"
            val existing = dedup[key]
            if (existing == null) {
                dedup[key] = entry
            } else {
                val mergedPkgs = (existing.candidatePackages + entry.candidatePackages).distinct()
                dedup[key] = existing.copy(
                    ownerUid = existing.ownerUid ?: entry.ownerUid,
                    candidatePackages = mergedPkgs,
                    isLegacyOrPlatform = existing.isLegacyOrPlatform || entry.isLegacyOrPlatform,
                    alwaysOn = existing.alwaysOn || entry.alwaysOn,
                    lockdown = existing.lockdown || entry.lockdown,
                )
            }
        }

        val targets = mutableListOf<ActiveVpnEntry>()
        val protectedList = mutableListOf<ActiveVpnEntry>()
        val unsupported = mutableListOf<ActiveVpnEntry>()
        val unidentifiable = mutableListOf<ActiveVpnEntry>()

        for (entry in dedup.values) {
            val pkgs = entry.candidatePackages
            // 自动连接模式下保守保护：若共享 UID 或包列表中任一包命中 FlClash，整条保留不强停。
            if (preserveFlClash && pkgs.any { isProtectedFlClash(it, labelResolver(it)) }) {
                protectedList.add(entry)
                continue
            }
            if (entry.isLegacyOrPlatform || (entry.ownerUid != null && entry.ownerUid % APP_UID_MODULO < FIRST_APPLICATION_UID)) {
                unsupported.add(entry)
                continue
            }
            if (pkgs.isEmpty()) {
                unidentifiable.add(entry)
                continue
            }
            if (pkgs.any { !isSafeForceStopPackage(it, entry.ownerUid, selfPackage) }) {
                unsupported.add(entry)
                continue
            }
            targets.add(entry)
        }

        return VpnStopPlan(
            targetsToStop = targets,
            protectedEntries = protectedList,
            unsupportedEntries = unsupported,
            unidentifiableEntries = unidentifiable,
        )
    }

    /**
     * 从已安装应用列表 `(packageName, appLabel)` 中按优先级挑选 FlClash 包名：
     * 1. 官方精确包名 `com.follow.clash`；
     * 2. 官方前缀变体 `com.follow.clash.*`；
     * 3. 其余包名段或应用显示名命中 FlClash 的合法包名。
     */
    fun selectFlClashPackage(
        installedPackages: List<Pair<String, String?>>,
        selfPackage: String = "io.github.cockpit",
    ): String? {
        val valid = installedPackages.filter { (pkg, _) ->
            isSafeForceStopPackage(pkg, null, selfPackage)
        }
        valid.firstOrNull { (pkg, _) -> pkg.equals(FLCLASH_OFFICIAL_PACKAGE, ignoreCase = true) }
            ?.let { return it.first }
        valid.firstOrNull { (pkg, _) -> pkg.lowercase(Locale.ROOT).startsWith("$FLCLASH_OFFICIAL_PACKAGE.") }
            ?.let { return it.first }
        return valid.firstOrNull { (pkg, label) -> isProtectedFlClash(pkg, label) }?.first
    }

    /**
     * 校验 `am start` 命令是否真正解析并拉起目标 Activity（Android `am start` 无法解析 Intent 时也可能返回 code=0）。
     */
    fun isAmStartSuccess(exitCode: Int, stdout: String, stderr: String): Boolean {
        if (exitCode != 0) return false
        val combined = "$stdout\n$stderr"
        if (combined.contains("Error:", ignoreCase = true)) return false
        if (combined.contains("Exception", ignoreCase = true)) return false
        return true
    }

    /**
     * 判断磁贴关闭成功时是否应抑制 Cockpit 的重复 Toast：
     * 仅当本次停掉的全部目标均为 FlClash 且均通过 `<pkg>.action.STOP` 优雅停成功（未走 `force-stop` 强停）时，
     * FlClash 自身已弹出关闭提示，Cockpit 不再重弹。
     */
    fun shouldSuppressDuplicateFlClashStopToast(
        stoppedCount: Int,
        forceStoppedCount: Int,
        allStoppedAreFlClash: Boolean,
    ): Boolean = stoppedCount > 0 && forceStoppedCount == 0 && allStoppedAreFlClash

    private fun isEmptyToken(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.isEmpty() ||
            trimmed.equals("null", ignoreCase = true) ||
            trimmed.equals("none", ignoreCase = true) ||
            trimmed.equals("(none)", ignoreCase = true)
    }

    private fun sanitizePackageToken(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (isEmptyToken(trimmed) || trimmed.equals(LEGACY_VPN_TOKEN, ignoreCase = true)) return null
        return trimmed.takeIf { VALID_PACKAGE_REGEX.matches(it) }
    }
}
