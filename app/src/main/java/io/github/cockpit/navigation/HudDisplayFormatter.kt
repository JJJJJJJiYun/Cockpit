package io.github.cockpit.navigation

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 导航进行中时 HUD 副行槽（iAP2 0x5201 字段 0x03 `currentRoad`）展示策略。 */
enum class HudSubLineMode(val prefValue: String) {
    /** 保持原始当前路名（经去噪精简）。 */
    ORIGINAL("original"),

    /** 展示紧凑剩余时间与预计到达时间（如 `余 12min · 18:24 达`）。 */
    ETA("eta"),

    /** 导航期间若正在播放歌词则展示歌词，无歌词时回退 ETA / 原路名。 */
    LYRIC("lyric");

    companion object {
        fun fromPref(raw: String?): HudSubLineMode =
            entries.firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) } ?: ETA
    }
}

/** 网易云等音乐实时歌词投送至风挡 HUD 的策略。 */
enum class HudLyricMode(val prefValue: String) {
    /** 关闭 HUD 歌词。 */
    OFF("off"),

    /** 仅未导航时在 HUD 常驻显示歌词；一旦开始导航立刻让位给导航。 */
    WHEN_IDLE("when_idle"),

    /** 未导航时主行显示歌词；导航进行中时借副行槽（`currentRoad`）与导航并存。 */
    ALWAYS_WITH_NAV("always_with_nav");

    companion object {
        fun fromPref(raw: String?): HudLyricMode =
            entries.firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) } ?: WHEN_IDLE
    }
}

/** HUD 纯软件显示定制配置快照（全部为不可变纯值，支持单测直接构造）。 */
data class HudDisplayPrefs(
    val compactNavText: Boolean = true,
    val focusBestLane: Boolean = true,
    val cleanMediaText: Boolean = true,
    val formatCallerDisplay: Boolean = true,
    val navSubLineMode: HudSubLineMode = HudSubLineMode.ETA,
    val lyricMode: HudLyricMode = HudLyricMode.WHEN_IDLE,
) {
    companion object {
        val DEFAULT = HudDisplayPrefs()
        val DISABLED = HudDisplayPrefs(
            compactNavText = false,
            focusBestLane = false,
            cleanMediaText = false,
            formatCallerDisplay = false,
            navSubLineMode = HudSubLineMode.ORIGINAL,
            lyricMode = HudLyricMode.OFF,
        )
    }
}

/**
 * BMW M2 MGU-77 iDrive 8.5 HUD 纯软件侧文案/车道/媒体/来电/歌词格式化器：
 * - 不修改任何车机代码，仅在发往 iAP2 线缆前优化结构化字段；
 * - 全部为无副作用纯函数，可直接通过本地 JVM 与 iAP2 协议模拟单测全覆盖验证。
 */
internal object HudDisplayFormatter {
    private val ETA_CLOCK_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    private val REDUNDANT_ROAD_PAREN = Regex(
        """[\s]*[（(]\s*(?:[GSXYC]\d+[A-Z]?|[东西南北]向[东西南北]|主路|辅路|入口|出口|高架|地面|桥上|桥下|内环|外环|双向)\s*[)）]""",
    )
    private val VERBOSE_NAV_PREFIXES = listOf(
        "向右前方行驶 进入" to "右前方 · ",
        "向左前方行驶 进入" to "左前方 · ",
        "向右后方行驶 进入" to "右后方 · ",
        "向左后方行驶 进入" to "左后方 · ",
        "靠右前方行驶 " to "右前方 · ",
        "靠左前方行驶 " to "左前方 · ",
        "向右前方行驶 " to "右前方 · ",
        "向左前方行驶 " to "左前方 · ",
        "前方右转进入" to "右转 · ",
        "前方左转进入" to "左转 · ",
        "右转进入" to "右转 · ",
        "左转进入" to "左转 · ",
        "直行进入" to "直行 · ",
        "掉头进入" to "掉头 · ",
    )

    private val LIVE_TAG_PAREN = Regex("""\s*[(\[（【][^)\]）】]*\b(?:live|演唱会|现场)\b[^)\]）】]*[)\]）】]""", RegexOption.IGNORE_CASE)
    private val NOISE_MEDIA_PAREN = Regex(
        """\s*[(\[（【][^)\]）】]*(?:remaster(?:ed)?|hq|sq|hi-?res|lossless|explicit|radio\s*edit|feat\.?|ft\.?|版|主题曲|插曲|片尾曲|片头曲|推广曲|原声|伴奏|纯音乐|dj|remix|ver\.?|version|典藏|专辑原版)[^)\]）】]*[)\]）】]""",
        RegexOption.IGNORE_CASE,
    )
    private val CJK_CHAR_REGEX = Regex("""[\u4E00-\u9FFF]""")
    private val TRAILING_LATIN_PAREN = Regex("""\s*[（(][A-Za-z0-9 .,'&_-]{2,40}[)）]\s*$""")
    private val CN_MOBILE_11 = Regex("""^(?:\+?86[\s-]*)?(1[3-9]\d)(\d{4})(\d{4})$""")

    // 严格对应 NavigationTurn 真实转向枚举（排除 4=掉头、7=环岛出口、11=开始、12=目的地）
    private val RIGHT_MANEUVERS = setOf(2, 14, 48, 50)
    private val LEFT_MANEUVERS = setOf(1, 13, 47, 49)
    private val RIGHT_LANE_ACTIONS = setOf(3, 4, 6, 7, 10, 12)
    private val LEFT_LANE_ACTIONS = setOf(1, 2, 5, 6, 7, 9, 11, 16)
    private val STRAIGHT_LANE_ACTIONS = setOf(0, 2, 4, 7, 9, 10, 16)

    private val KNOWN_AMAP_LINK_TYPE4_KEYS = setOf(
        "curManeuverID", "segmentRemainDist", "routeRemainDist", "routeRemainTime",
        "nextRouteName", "curRouteName", "pathID", "curSegIdx", "type", "iconType",
    )
    private val SAFE_LINK_KEY_REGEX = Regex("""^[A-Za-z0-9_.-]{1,48}$""")
    private val INTERESTING_LINK_KEY_REGEX = Regex(
        """camera|speed|limit|elec|radar|eye|zone|interval|warning|caution|traffic|congestion""",
        RegexOption.IGNORE_CASE,
    )

    internal const val ARRIVAL_SETTLE_MS = 5_000L

    /** 按 UTF-8 字节上限安全截断，避免中文/Emoji 字符超出 iAP2 字段字节限制。 */
    internal fun truncateUtf8Bytes(raw: String, maxBytes: Int): String {
        if (maxBytes <= 0 || raw.isEmpty()) return ""
        if (raw.encodeToByteArray().size <= maxBytes) return raw
        val out = StringBuilder(raw.length)
        var used = 0
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            val charCount = Character.charCount(cp)
            val bytes = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (used + bytes > maxBytes) break
            out.appendCodePoint(cp)
            used += bytes
            i += charCount
        }
        return out.toString()
    }

    /** 01：清理道路名中冗余的编号/方向/主辅路括号后缀，保证结果不为空。 */
    fun compactRoadName(raw: String): String {
        val trimmed = raw.replace('\u0000', ' ').trim()
        if (trimmed.isEmpty()) return ""
        val stripped = REDUNDANT_ROAD_PAREN.replace(trimmed, "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        return if (stripped.isNotEmpty()) stripped else trimmed
    }

    /** 01：压缩导航主提示冗余动词并清洗道路名。 */
    fun compactNavInstruction(instruction: String, nextRoad: String): String {
        val base = instruction.replace('\u0000', ' ').trim()
        if (base.isEmpty()) return ""
        var text = base
        for ((verbose, short) in VERBOSE_NAV_PREFIXES) {
            if (text.startsWith(verbose)) {
                text = short + text.removePrefix(verbose).trimStart()
                break
            }
        }
        val cleanedRoad = compactRoadName(nextRoad)
        if (nextRoad.isNotBlank() && cleanedRoad.isNotBlank() && nextRoad != cleanedRoad) {
            text = text.replace(nextRoad, cleanedRoad)
        }
        text = compactRoadName(text)
            .replace(" · · ", " · ")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        return text.ifEmpty { base }
    }

    /** 01：缩短高德红绿灯倒计时格式（保留「直行」等方向语义，仅将 `秒` 缩为 `s`，防转弯路口歧义）。 */
    fun compactSignalText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return trimmed
            .replace("秒", "s")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
    }

    /** 01：将剩余秒数与预计到达时间戳格式化为紧凑 HUD 副行（如 `余 12min · 18:24 达`）。 */
    fun formatEtaSubLine(
        remainingSeconds: Long?,
        etaEpochSeconds: Long?,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String? {
        val remPart = remainingSeconds?.takeIf { it >= 0 }?.let { sec ->
            val totalMin = ((sec + 30L) / 60L).coerceAtLeast(1L)
            if (totalMin >= 60L) {
                val h = totalMin / 60L
                val m = totalMin % 60L
                if (m == 0L) "余 ${h}h" else "余 ${h}h${m}m"
            } else {
                "余 ${totalMin}min"
            }
        }
        val etaPart = etaEpochSeconds?.takeIf { it > 0 }?.let { epoch ->
            val clock = Instant.ofEpochSecond(epoch).atZone(zoneId).format(ETA_CLOCK_FORMATTER)
            "$clock 达"
        }
        return listOfNotNull(remPart, etaPart).joinToString(" · ").takeIf { it.isNotEmpty() }
    }

    /**
     * 02：多车道聚焦唯一最优道——当有 2 条及以上推荐车道时，按当前转向挑出唯一最优道标记 `preferred=true`
     * （iAP2 `0x5204` 中输出 `status=2` 最高优先级高亮，其余合法推荐道维持 `status=1`）。
     */
    fun focusBestLanes(lanes: List<NavigationLane>, maneuver: Int?): List<NavigationLane> {
        val recommendedIndices = lanes.indices.filter { lanes[it].recommended }
        if (recommendedIndices.size <= 1) return lanes

        val chosenIndex = when {
            maneuver != null && maneuver in RIGHT_MANEUVERS -> {
                recommendedIndices.lastOrNull { idx ->
                    val lane = lanes[idx]
                    (lane.foregroundDirection ?: lane.direction) in RIGHT_LANE_ACTIONS
                } ?: recommendedIndices.last()
            }
            maneuver != null && maneuver in LEFT_MANEUVERS -> {
                recommendedIndices.firstOrNull { idx ->
                    val lane = lanes[idx]
                    (lane.foregroundDirection ?: lane.direction) in LEFT_LANE_ACTIONS
                } ?: recommendedIndices.first()
            }
            else -> {
                val straightCandidates = recommendedIndices.filter { idx ->
                    val lane = lanes[idx]
                    (lane.foregroundDirection ?: lane.direction) in STRAIGHT_LANE_ACTIONS
                }.ifEmpty { recommendedIndices }
                straightCandidates[straightCandidates.size / 2]
            }
        }
        return lanes.mapIndexed { index, lane ->
            lane.copy(preferred = index == chosenIndex)
        }
    }

    /** 对活跃导航指引统一应用 01（主/副行文案）+ 02（最优车道聚焦）+ 导航中并存歌词。 */
    fun decorateNavigationCue(
        cue: NavigationCue,
        prefs: HudDisplayPrefs,
        activeLyric: String? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): NavigationCue {
        if (prefs == HudDisplayPrefs.DISABLED || cue.state != 1 || cue.isLyricDisplay) return cue

        val cleanedNextRoad = if (prefs.compactNavText) compactRoadName(cue.nextRoad) else cue.nextRoad
        val cleanedInstruction = if (prefs.compactNavText) {
            compactNavInstruction(cue.instruction, cue.nextRoad)
        } else {
            cue.instruction
        }
        val cleanedSignal = if (prefs.compactNavText && cue.hudSignal != null) {
            cue.hudSignal.copy(text = compactSignalText(cue.hudSignal.text))
        } else {
            cue.hudSignal
        }

        val cleanedLyric = sanitizeHudLyric(activeLyric)
        // 严格遵守 lyricMode 语义：仅 ALWAYS_WITH_NAV 允许导航期并存歌词，WHEN_IDLE 绝不在导航期间插歌词。
        val wantCoexistLyric = prefs.lyricMode == HudLyricMode.ALWAYS_WITH_NAV

        val cleanedOrigCurrent = if (prefs.compactNavText) compactRoadName(cue.currentRoad) else cue.currentRoad
        val etaLine = formatEtaSubLine(cue.remainingTimeSeconds, cue.estimatedArrivalEpochSeconds, zoneId)
        val subLine = when {
            wantCoexistLyric && cleanedLyric != null -> "♪ $cleanedLyric"
            prefs.navSubLineMode == HudSubLineMode.ETA && etaLine != null -> etaLine
            prefs.navSubLineMode == HudSubLineMode.LYRIC && etaLine != null -> etaLine
            else -> cleanedOrigCurrent
        }.let { truncateUtf8Bytes(it, 512) }

        val lanes = if (prefs.focusBestLane) focusBestLanes(cue.lanes, cue.maneuver) else cue.lanes
        val preview = if (prefs.compactNavText && cue.upcomingManeuver != null) {
            cue.upcomingManeuver.copy(instruction = compactNavInstruction(cue.upcomingManeuver.instruction, ""))
        } else {
            cue.upcomingManeuver
        }

        // 保留原始 currentRoad 作为路口/车道身份，仅把变化中的展示副行放进 hudSubLine，避免重发 0x5204/0x5202。
        return cue.copy(
            instruction = truncateUtf8Bytes(cleanedInstruction, 512),
            nextRoad = truncateUtf8Bytes(cleanedNextRoad, 512),
            hudSubLine = subLine.takeIf { it != cue.currentRoad },
            lanes = lanes,
            hudSignal = cleanedSignal,
            upcomingManeuver = preview,
        )
    }

    /**
     * 05：构造未导航时的 HUD 实时歌词指引（实验能力，`isLyricDisplay=true`）：
     * - 选项 A：补齐分钟对齐 ETA 与 `0m` 最小合法占位元数据，既满足宝马 MGU22 固件 0x45b1a0 的 4 字段门槛，
     *   又在真实导航结束后主动覆写车机缓存的旧里程/ETA（防止复活旧行程）；
     * - `routeGeneration = null`，绝不抢占路线所有权或写入重放历史；
     * - `sourceName` 严格按 64 字节 UTF-8 上限截断。
     */
    fun buildIdleLyricCue(
        lyricText: String?,
        sourceAppName: String = "网易云音乐",
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    ): NavigationCue? {
        val clean = sanitizeHudLyric(lyricText) ?: return null
        val sanitizedSource = sourceAppName.replace('\u0000', ' ').trim().ifEmpty { "网易云音乐" }
        val source = truncateUtf8Bytes(sanitizedSource, 64).ifEmpty { "音乐" }
        val alignedEta = ((nowEpochSeconds / 60L) * 60L).coerceAtLeast(60L)
        val line = truncateUtf8Bytes("♪ $clean", 512)
        return NavigationCue(
            instruction = line,
            maneuver = 0,
            distanceMeters = 0L,
            state = 1,
            nextRoad = "",
            sourceName = source,
            currentRoad = "",
            remainingDistanceMeters = 0L,
            remainingTimeSeconds = 0L,
            estimatedArrivalEpochSeconds = alignedEta,
            isLyricDisplay = true,
            hudSubLine = line,
        )
    }

    /**
     * 仲裁导航指引与未导航歌词的最终展示：
     * 1) 活跃导航（state == 1）绝对优先；
     * 2) 处于 45s 路线归属保护期内（hasOwnedRoute == true）严禁歌词抢占；
     * 3) 到达终态（state == 2）先完整展示 ARRIVAL_SETTLE_MS（5s）再允许恢复歌词；
     * 4) 仅在完全空闲且开启歌词时返回未导航歌词。
     */
    fun resolveHudCue(
        cue: NavigationCue?,
        prefs: HudDisplayPrefs,
        lyricSnapshot: Pair<String, String>?,
        hasOwnedRoute: Boolean,
        arrivalSettled: Boolean,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
        zoneId: ZoneId = ZoneId.systemDefault(),
        localize: (NavigationCue) -> NavigationCue = { it },
    ): NavigationCue? {
        if (prefs == HudDisplayPrefs.DISABLED) return cue?.let(localize)
        if (cue != null && cue.state == 1) {
            return decorateNavigationCue(localize(cue), prefs, activeLyric = lyricSnapshot?.first, zoneId = zoneId)
        }
        val allowIdleLyric = prefs.lyricMode != HudLyricMode.OFF &&
            !hasOwnedRoute &&
            (cue == null || cue.state == 0 || (cue.state == 2 && arrivalSettled))
        if (allowIdleLyric && lyricSnapshot != null) {
            val (line, appName) = lyricSnapshot
            buildIdleLyricCue(line, appName, nowEpochSeconds)?.let { return it }
        }
        val terminal = cue ?: return null
        return localize(terminal)
    }

    /** 清洗单句歌词文本（去除换行/空字节/多余空白并截断至安全字节长度）。 */
    fun sanitizeHudLyric(raw: String?): String? {
        val text = raw?.replace('\u0000', ' ')
            ?.replace('\r', ' ')
            ?.replace('\n', ' ')
            ?.replace(Regex("""\s{2,}"""), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return text.take(96)
    }

    /** 03：清洗媒体歌名，剥离 `[HQ]`/`(Remastered)`/`(feat. ...)` 等冗余尾注，精简保留 `· Live`。 */
    fun cleanMediaTitle(raw: String): String {
        val trimmed = raw.replace('\u0000', ' ').trim()
        if (trimmed.isEmpty()) return ""
        val isLive = LIVE_TAG_PAREN.containsMatchIn(trimmed)
        var cleaned = LIVE_TAG_PAREN.replace(trimmed, "")
        cleaned = NOISE_MEDIA_PAREN.replace(cleaned, "")
        cleaned = cleaned.replace(Regex("""\s{2,}"""), " ").trim()
        if (cleaned.isEmpty()) return trimmed
        return if (isLive && !cleaned.contains("live", ignoreCase = true)) {
            "$cleaned · Live"
        } else {
            cleaned
        }
    }

    /** 03：清洗歌手名，中文歌手名后剥离冗余英文括注（如 `周杰伦 (Jay Chou)` → `周杰伦`）。 */
    fun cleanMediaArtist(raw: String): String {
        val trimmed = raw.replace('\u0000', ' ').trim()
        if (trimmed.isEmpty()) return ""
        if (!CJK_CHAR_REGEX.containsMatchIn(trimmed)) return trimmed
        val cleaned = TRAILING_LATIN_PAREN.replace(trimmed, "").trim()
        return cleaned.ifEmpty { trimmed }
    }

    /**
     * 04：格式化来电展示名用于 HUD（绝不修改 `Iap2CallReport.id` 与可拨号字段 0）：
     * - 字段 0（`RemoteID`）严格保留原始可拨号数字，确保车机 `0x415a` 回拨 100% 兼容；
     * - 仅在无联系人名或联系人名等于原号码时，将字段 1（`DisplayName`）格式化为 `3-4-4` 手机号展示。
     */
    fun formatCallDisplay(number: String?, name: String?): Pair<String?, String?> {
        val formattedDisplay = number?.let(::formatCnMobileNumber)
        val displayName = when {
            name.isNullOrBlank() -> formattedDisplay?.takeIf { it != number } ?: name
            number != null && name.trim() == number.trim() -> formattedDisplay ?: name
            else -> name
        }
        return number to displayName
    }

    fun formatCnMobileNumber(raw: String): String {
        val compact = raw.trim()
        val match = CN_MOBILE_11.matchEntire(compact) ?: return raw
        return "${match.groupValues[1]} ${match.groupValues[2]} ${match.groupValues[3]}"
    }

    /**
     * 06：高德 Link 脱敏键名探测器——仅返回满足安全 ASCII 标识规范的未知消息类型或测速/电子眼候选键名（绝不记录任何值/路名/坐标）。
     */
    fun extractLinkKeyProbe(type: Int, data: JSONObject?): String? {
        if (data == null) return null
        val keys = buildList {
            val iter = data.keys()
            while (iter.hasNext()) {
                val key = iter.next()
                if (SAFE_LINK_KEY_REGEX.matches(key)) add(key)
            }
        }.sorted()
        if (keys.isEmpty()) return null

        val knownTypes = setOf(1, 2, 4, 5, 12, 13, 14, 100, 200)
        if (type !in knownTypes) {
            return "type=$type keys=${keys.take(24).joinToString(",")}"
        }
        val extra = if (type == 4) {
            keys.filter { it !in KNOWN_AMAP_LINK_TYPE4_KEYS && INTERESTING_LINK_KEY_REGEX.containsMatchIn(it) }
        } else {
            keys.filter { INTERESTING_LINK_KEY_REGEX.containsMatchIn(it) }
        }
        if (extra.isEmpty()) return null
        return "type=$type extraKeys=${extra.take(24).joinToString(",")}"
    }
}
