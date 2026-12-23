package io.github.cockpit.navigation

import io.github.cockpit.R
import io.github.cockpit.carui.MediaPlaybackDetails
import io.github.cockpit.carui.NowPlaying
import io.github.cockpit.iap2.Iap2CallCommand
import io.github.cockpit.iap2.Iap2CallReport
import io.github.cockpit.iap2.Iap2CallState
import io.github.cockpit.iap2.Iap2Csm
import io.github.cockpit.iap2.Iap2MessageIds
import io.github.cockpit.iap2.Iap2Messages
import io.github.cockpit.iap2.Iap2NowPlayingSession
import io.github.cockpit.iap2.Iap2NowPlayingSource
import io.github.cockpit.iap2.Iap2NowPlayingTrack
import io.github.cockpit.iap2.RouteGuidanceSession
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class HudDisplayFormatterTest {

    private fun decodeStringParam(params: List<Iap2Csm.Param>, id: Int): String? {
        val raw = params.firstOrNull { it.id == id }?.value ?: return null
        if (raw.isEmpty()) return ""
        val end = if (raw.last() == 0.toByte()) raw.size - 1 else raw.size
        return raw.decodeToString(0, end)
    }

    private fun decodeU32Param(params: List<Iap2Csm.Param>, id: Int): Long? {
        val raw = params.firstOrNull { it.id == id }?.value ?: return null
        if (raw.size != 4) return null
        return raw.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
    }

    private fun decodeU64Param(params: List<Iap2Csm.Param>, id: Int): Long? {
        val raw = params.firstOrNull { it.id == id }?.value ?: return null
        if (raw.size != 8) return null
        return raw.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
    }

    private fun newBmwMgu77GuidanceSession(): Pair<RouteGuidanceSession, RouteGuidanceSession.ReceiverTripCache> {
        val tripCache = RouteGuidanceSession.ReceiverTripCache()
        val session = RouteGuidanceSession(
            receiverTripCache = tripCache,
            log = {},
        )
        // 使用真实 0x1d01 Identification 报文解析 BMW MGU-77 能力声明（字段 2=currentRoad, 4=nextRoad, 5=instruction, 6=maneuverCapacity, 8=laneGuidanceCapacity）
        val identBody = Iap2Csm.param(
            Iap2Messages.IDENT_RECEIVE_IDS,
            byteArrayOf(0x52, 0x01, 0x52, 0x02, 0x52, 0x04),
        ) + Iap2Csm.group(
            30,
            Iap2Csm.u16(0, 1),
            Iap2Csm.string(1, "BMW-HUD"),
            Iap2Csm.u16(2, 128), // currentRoad max UTF-8 bytes
            Iap2Csm.u16(4, 128), // nextRoad max UTF-8 bytes
            Iap2Csm.u16(5, 256), // instruction max UTF-8 bytes
            Iap2Csm.u16(6, 2),   // maneuverCapacity
            Iap2Csm.u16(8, 16),  // laneGuidanceCapacity
        )
        val peer = Iap2Messages.parseIdentification(identBody)
        assertEquals(
            Iap2Messages.GuidanceTextLimits(
                currentRoad = 128,
                nextRoad = 128,
                instruction = 256,
                maneuverCapacity = 2,
                laneGuidanceCapacity = 16,
            ),
            peer.guidanceTextLimits[1],
        )
        session.declareReceiveSupport(peer)

        // BMW MGU-77 subscribes component=1 with source & support flags (0x5200).
        val subscribeBody = Iap2Csm.u16(0, 1) + Iap2Csm.param(1, byteArrayOf()) + Iap2Csm.param(2, byteArrayOf())
        assertTrue(session.handle(Iap2Csm.Frame(0x5200, subscribeBody)))
        return session to tripCache
    }

    @Test
    fun compactNavAndSignal_preservesStraightDirectionAndShortensRoadSuffixes() {
        assertEquals("京藏高速辅路", HudDisplayFormatter.compactRoadName("京藏高速(G6)辅路"))
        assertEquals("北四环中路", HudDisplayFormatter.compactRoadName("北四环中路（西向东）"))
        assertEquals("右前方 · 京藏高速辅路", HudDisplayFormatter.compactNavInstruction("向右前方行驶 进入京藏高速(G6)辅路", "京藏高速(G6)辅路"))
        // 严禁删掉「直行」导致转弯路口前的直行红绿灯产生方向歧义
        assertEquals("直行红灯 18s", HudDisplayFormatter.compactSignalText("直行红灯 18秒"))
        assertEquals("直行绿灯 12s", HudDisplayFormatter.compactSignalText("直行绿灯 12秒"))
        assertEquals("绿灯 12s", HudDisplayFormatter.compactSignalText("绿灯 12秒"))
    }

    @Test
    fun focusBestLanes_usesExactNavigationTurnEnumsAndIgnoresNonDirectionalCodes() {
        val rightLanes = listOf(
            NavigationLane(direction = 1, recommended = false),
            NavigationLane(direction = 0, recommended = true),
            NavigationLane(direction = 0, recommended = true),
            NavigationLane(direction = 4, recommended = true, foregroundDirection = 3),
            NavigationLane(direction = 3, recommended = false),
        )
        for (rightManeuver in listOf(2, 14, 48, 50)) {
            val focused = HudDisplayFormatter.focusBestLanes(rightLanes, maneuver = rightManeuver)
            assertEquals("maneuver=$rightManeuver", listOf(false, false, false, true, false), focused.map { it.preferred })
        }

        val leftLanes = listOf(
            NavigationLane(direction = 2, recommended = true, foregroundDirection = 1),
            NavigationLane(direction = 0, recommended = true),
            NavigationLane(direction = 3, recommended = false),
        )
        for (leftManeuver in listOf(1, 13, 47, 49)) {
            val focused = HudDisplayFormatter.focusBestLanes(leftLanes, maneuver = leftManeuver)
            assertEquals("maneuver=$leftManeuver", listOf(true, false, false), focused.map { it.preferred })
        }

        // 4=掉头、7=环岛出口、11=起点、12=目的地、3=直行 均不可按左右转偏置，应回退居中直行道
        val mixedLanes = listOf(
            NavigationLane(direction = 2, recommended = true, foregroundDirection = 1),
            NavigationLane(direction = 0, recommended = true),
            NavigationLane(direction = 4, recommended = true, foregroundDirection = 3),
        )
        for (nonDirectional in listOf(3, 4, 7, 11, 12)) {
            val focused = HudDisplayFormatter.focusBestLanes(mixedLanes, maneuver = nonDirectional)
            assertEquals("maneuver=$nonDirectional", listOf(false, true, false), focused.map { it.preferred })
        }
    }

    @Test
    fun bmwMgu77Real0x1d01Simulation_optionAIdleLyricCacheOverwriteAndSubLineDecoupling() {
        val (session, tripCache) = newBmwMgu77GuidanceSession()
        val prefsCoexist = HudDisplayPrefs(
            compactNavText = true,
            focusBestLane = true,
            navSubLineMode = HudSubLineMode.ETA,
            lyricMode = HudLyricMode.ALWAYS_WITH_NAV,
        )

        // 1) 冷启动未导航听网易云（选项 A）：满足宝马 MGU22 0x45b1a0 四个字段门槛（0x05/0x07/0x08/0x09 + 0x06/0x0a）
        val lyric1 = HudDisplayFormatter.buildIdleLyricCue("故事的小黄花", "网易云音乐", nowEpochSeconds = 1_700_000_123L)!!
        val frames1 = session.updates(now = 1_000L, enabled = true, cue = lyric1)
        val f5202Lyric1 = frames1.firstOrNull { it.messageId == 0x5202 }
        val f5201Lyric1 = frames1.firstOrNull { it.messageId == 0x5201 }
        assertNotNull(f5202Lyric1)
        assertNotNull(f5201Lyric1)
        val p5202 = Iap2Csm.parseParams(f5202Lyric1!!.body)
        val p5201 = Iap2Csm.parseParams(f5201Lyric1!!.body)
        assertEquals("♪ 故事的小黄花", decodeStringParam(p5202, 2))
        assertEquals(1, p5201.first { it.id == 1 }.value.single().toInt())
        assertEquals("♪ 故事的小黄花", decodeStringParam(p5201, 0x03))
        assertEquals(1_700_000_100L, decodeU64Param(p5201, 0x05)) // 分钟对齐 ETA
        assertEquals(0L, decodeU64Param(p5201, 0x06))
        assertEquals(0L, decodeU32Param(p5201, 0x07))
        assertEquals("0", decodeStringParam(p5201, 0x08))
        assertEquals(2, p5201.first { it.id == 0x09 }.value.single().toInt()) // 2 = meters
        assertEquals(0L, decodeU32Param(p5201, 0x0a))

        // 2) 高德开始真实导航（仅间隔 200ms）：0ms 立即抢占，输出最优车道 status=2 与并存歌词副行
        val rawNav = NavigationCue(
            instruction = "向右前方行驶 进入京藏高速(G6)辅路",
            maneuver = 2,
            distanceMeters = 320L,
            state = 1,
            nextRoad = "京藏高速(G6)辅路",
            currentRoad = "北四环中路（西向东）",
            remainingDistanceMeters = 6_400L,
            remainingTimeSeconds = 720L,
            estimatedArrivalEpochSeconds = 1_700_000_720L,
            routeGeneration = 101L,
            lanes = listOf(
                NavigationLane(direction = 1, recommended = false),
                NavigationLane(direction = 0, recommended = true),
                NavigationLane(direction = 0, recommended = true),
                NavigationLane(direction = 4, recommended = true, foregroundDirection = 3),
                NavigationLane(direction = 3, recommended = false),
            ),
            hudSignal = HudSignal("直行红灯 18秒", observedAt = 1_200L, color = R.string.hud_signal_red),
        )
        val decoratedNav1 = HudDisplayFormatter.decorateNavigationCue(
            cue = rawNav,
            prefs = prefsCoexist,
            activeLyric = "从出生那年就飘着",
            zoneId = ZoneOffset.UTC,
        )
        assertEquals("北四环中路（西向东）", decoratedNav1.currentRoad)
        assertEquals("♪ 从出生那年就飘着", decoratedNav1.hudSubLine)

        val framesNav1 = session.updates(now = 1_200L, enabled = true, cue = decoratedNav1)
        val f5204 = framesNav1.firstOrNull { it.messageId == 0x5204 }
        val f5202Nav = framesNav1.firstOrNull { it.messageId == 0x5202 }
        val f5201Nav = framesNav1.firstOrNull { it.messageId == 0x5201 }
        assertNotNull(f5204)
        assertNotNull(f5202Nav)
        assertNotNull(f5201Nav)

        val laneStatuses = Iap2Csm.parseParams(f5204!!.body)
            .filter { it.id == 2 }
            .map { group -> Iap2Csm.parseParams(group.value).first { it.id == 1 }.value.single().toInt() }
        assertEquals(listOf(0, 1, 1, 2, 0), laneStatuses)
        assertEquals("右前方 · 京藏高速辅路", decodeStringParam(Iap2Csm.parseParams(f5202Nav!!.body), 2))
        assertEquals("♪ 从出生那年就飘着", decodeStringParam(Iap2Csm.parseParams(f5201Nav!!.body), 0x03))
        assertEquals(6_400L, tripCache.components[1]?.trip?.distance)
        assertEquals(320L, tripCache.components[1]?.trip?.segment)

        // 3) 同一路口仅歌词切句（hudSubLine 变化、currentRoad 不变）：只重发 0x5201，不重发 0x5204 / 0x5202！
        val decoratedNav2 = HudDisplayFormatter.decorateNavigationCue(
            cue = rawNav,
            prefs = prefsCoexist,
            activeLyric = "童年的荡秋千",
            zoneId = ZoneOffset.UTC,
        )
        val framesSubLineTick = session.updates(now = 2_300L, enabled = true, cue = decoratedNav2)
        assertEquals(listOf(0x5201), framesSubLineTick.map { it.messageId })
        assertEquals("♪ 童年的荡秋千", decodeStringParam(Iap2Csm.parseParams(framesSubLineTick.single().body), 0x03))

        // 4) 真实导航结束（state=0）后切回未导航歌词：显式覆写 0x05/0x06/0x07/0x0a 为 0m 占位，绝不复活 6400m/320m 旧行程
        val framesEnd = session.updates(now = 3_500L, enabled = true, cue = NavigationCue("", null, null, state = 0))
        assertEquals(0, Iap2Csm.parseParams(framesEnd.single().body).first { it.id == 1 }.value.single().toInt())

        val lyricAfterNav = HudDisplayFormatter.buildIdleLyricCue("随记忆一直晃到现在", "网易云音乐", nowEpochSeconds = 1_700_000_900L)!!
        val framesResume = session.updates(now = 4_600L, enabled = true, cue = lyricAfterNav)
        val resume5201 = Iap2Csm.parseParams(framesResume.first { it.messageId == 0x5201 }.body)
        assertEquals(1, resume5201.first { it.id == 1 }.value.single().toInt())
        assertEquals("♪ 随记忆一直晃到现在", decodeStringParam(resume5201, 0x03))
        assertEquals(0L, decodeU32Param(resume5201, 0x07)) // 明确覆写旧 6400m
        assertEquals(0L, decodeU32Param(resume5201, 0x0a)) // 明确覆写旧 320m
        assertEquals(0L, tripCache.components[1]?.trip?.distance)
        assertEquals(0L, tripCache.components[1]?.trip?.segment)

        // 5) 未导航歌词期间收到缺失行程元数据的半成品真实导航：waitingForTrip 必须仍生效，发 state=0 不误亮假导航
        val partialNav = NavigationCue(
            instruction = "前方左转",
            maneuver = 1,
            distanceMeters = 150L,
            state = 1,
            remainingDistanceMeters = null,
            estimatedArrivalEpochSeconds = null,
        )
        val framesPartial = session.updates(now = 5_700L, enabled = true, cue = partialNav)
        assertEquals(0, Iap2Csm.parseParams(framesPartial.first { it.messageId == 0x5201 }.body).first { it.id == 1 }.value.single().toInt())
    }

    @Test
    fun resolveHudCue_enforcesNavPriorityRouteGraceArrivalSettleAndNoOptionConflict() {
        val activeNav = NavigationCue(
            instruction = "前方左转进入长安街",
            maneuver = 1,
            distanceMeters = 200L,
            state = 1,
            nextRoad = "长安街",
            currentRoad = "复兴路",
            remainingDistanceMeters = 1_500L,
            remainingTimeSeconds = 300L,
            estimatedArrivalEpochSeconds = 1_700_000_300L,
            hudSignal = HudSignal("直行红灯 15秒", observedAt = 1_000L, color = R.string.hud_signal_red),
        )
        val lyric = "吹着前奏望着天空" to "网易云音乐"

        // WHEN_IDLE + navSubLineMode=LYRIC 冲突校验：导航期绝不能插歌词，应回退 ETA
        val idleOnlyWithLyricSlot = HudDisplayPrefs(
            navSubLineMode = HudSubLineMode.LYRIC,
            lyricMode = HudLyricMode.WHEN_IDLE,
        )
        val navResult = HudDisplayFormatter.resolveHudCue(
            cue = activeNav,
            prefs = idleOnlyWithLyricSlot,
            lyricSnapshot = lyric,
            hasOwnedRoute = true,
            arrivalSettled = false,
            zoneId = ZoneOffset.ofHours(8),
        )!!
        assertFalse(navResult.isLyricDisplay)
        assertTrue(navResult.hudSubLine!!.startsWith("余 5min · "))
        assertEquals("直行红灯 15s", navResult.hudSignal?.text)

        // 高德 45s 路线归属保护期内（cue=null 或 state=0 但 hasOwnedRoute=true）：严禁歌词抢占 HUD
        val graceNull = HudDisplayFormatter.resolveHudCue(
            cue = null,
            prefs = HudDisplayPrefs.DEFAULT,
            lyricSnapshot = lyric,
            hasOwnedRoute = true,
            arrivalSettled = false,
        )
        assertNull(graceNull)

        // 到达终态（state=2）：5s 展示窗口内保留到达终态，满 5s 后自动恢复未导航歌词
        val arrived = NavigationCue("已到达目的地", null, null, state = 2)
        val duringArrival = HudDisplayFormatter.resolveHudCue(
            cue = arrived,
            prefs = HudDisplayPrefs.DEFAULT,
            lyricSnapshot = lyric,
            hasOwnedRoute = false,
            arrivalSettled = false,
        )!!
        assertEquals(2, duringArrival.state)
        assertFalse(duringArrival.isLyricDisplay)

        val afterArrival = HudDisplayFormatter.resolveHudCue(
            cue = arrived,
            prefs = HudDisplayPrefs.DEFAULT,
            lyricSnapshot = lyric,
            hasOwnedRoute = false,
            arrivalSettled = true,
            nowEpochSeconds = 1_700_001_200L,
        )!!
        assertTrue(afterArrival.isLyricDisplay)
        assertEquals("♪ 吹着前奏望着天空", afterArrival.instruction)

        // 超长多字节中文 + Emoji 应用名必须按 64 字节 UTF-8 安全截断，不抛 IllegalArgumentException
        val longMultiByteApp = "网易云音乐超级无敌长名称测试🚗🎵".repeat(4)
        val safeCue = HudDisplayFormatter.buildIdleLyricCue("测试歌词", longMultiByteApp, nowEpochSeconds = 1_700_001_200L)!!
        assertTrue(safeCue.sourceName.encodeToByteArray().size <= 64)
        assertTrue(safeCue.sourceName.isNotEmpty())
    }

    @Test
    fun nowPlayingProductionQueue_preservesRawTrackIdentityForMetadataArtworkAndSeek() {
        val rawTitle = "晴天 (Live at 2004 无与伦比演唱会) [HQ]"
        val rawArtist = "周杰伦 (Jay Chou)"
        val state = NowPlaying(
            packageName = "com.netease.cloudmusic",
            appLabel = "网易云音乐",
            title = rawTitle,
            artist = rawArtist,
            album = "叶惠美",
            durationMs = 269_000L,
            positionMs = 15_000L,
            playbackStatus = 1,
            available = true,
            mediaDetails = MediaPlaybackDetails(itemId = 42L, canSeek = true, sessionRevision = 7L, trackRevision = 3L),
        )
        val liveTrack = Iap2NowPlayingSource.artworkKey(state)!!
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val snapshot = Iap2NowPlayingSource.buildNowPlaying(
            state = state,
            artwork = fakeJpeg,
            pending = false,
            positionAnchor = null,
            cleanMedia = true,
        )

        // 核心身份必须与 MusicBridge 原始状态严格一致，防止被发送队列丢弃
        assertEquals(liveTrack, snapshot.track())
        assertEquals("晴天 · Live", snapshot.displayTitle)
        assertEquals("周杰伦", snapshot.displayArtist)

        var setupAccepted = false
        var setupMetadataBody: ByteArray? = null
        var seekTargetMs: Long? = null
        var seekTrack: Iap2NowPlayingTrack? = null

        val session = Iap2NowPlayingSession(
            snapshot = { snapshot },
            artworkSnapshot = { snapshot },
            requestSeek = { pos, track, allow ->
                if (allow()) {
                    seekTargetMs = pos
                    seekTrack = track
                }
            },
        )
        session.authenticated()
        session.declareReceiveSupport(setOf(Iap2MessageIds.NOW_PLAYING_UPDATE))
        assertTrue(session.handle(Iap2Csm.Frame(Iap2MessageIds.START_NOW_PLAYING_UPDATES, byteArrayOf())))

        val output = object : Iap2NowPlayingSession.QueuedOutput {
            override fun isCurrentTrack(track: Iap2NowPlayingTrack): Boolean = track == liveTrack
            override fun queueMetadata(
                metadata: ByteArray,
                progressOnly: Boolean,
                canStart: () -> Boolean,
                onDiscarded: () -> Unit,
                onWritten: (Long) -> Unit,
            ): Boolean {
                if (!canStart()) {
                    onDiscarded()
                    return false
                }
                onWritten(1_000L)
                return true
            }

            override fun queueSetup(
                metadata: ByteArray,
                setup: ByteArray,
                canStart: () -> Boolean,
                onDiscarded: () -> Unit,
                onWritten: (Long) -> Unit,
                onReferenceWritten: (Long) -> Unit,
            ): Boolean {
                assertTrue("canStart must accept cleaned display snapshot matching raw liveTrack", canStart())
                setupAccepted = true
                setupMetadataBody = metadata
                onReferenceWritten(1_000L)
                onWritten(1_000L)
                return true
            }

            override fun queueFile(bytes: ByteArray, onWritten: ((Long) -> Unit)?): Boolean {
                onWritten?.invoke(1_000L)
                return true
            }

            override fun queueData(
                bytes: ByteArray,
                canStart: () -> Boolean,
                onDiscarded: () -> Unit,
                onWritten: ((Long) -> Unit)?,
            ): Boolean = true
        }

        session.poll(now = 1_000L, maxPayload = 1024, fileTransferVersion = 2, output = output)
        assertTrue(setupAccepted)
        val top = Iap2Csm.parseParams(setupMetadataBody!!)
        val item = Iap2Csm.parseParams(top.first { it.id == 0 }.value)
        assertEquals("晴天 · Live", decodeStringParam(item, 1))
        assertEquals("周杰伦", decodeStringParam(item, 12))

        // 验证车机 0x5003 拖动进度请求同样放行且回传原始曲目身份
        assertTrue(session.handle(Iap2Csm.Frame(0x5003, Iap2Csm.u32(0, 60_000L))))
        assertEquals(60_000L, seekTargetMs)
        assertEquals(liveTrack, seekTrack)
    }

    @Test
    fun formatCallDisplay_preservesRawDialableNumberAndFormatsDisplayNameOnly() {
        val unnamedReport = Iap2CallReport(
            state = Iap2CallState.RINGING,
            id = "call-uuid-99",
            number = "+8613800138000",
            name = "+8613800138000",
        )
        val formattedParams = Iap2Csm.parseParams(unnamedReport.wireBody(setOf(0, 1, 2, 4), formatCallerDisplay = true))
        val wireNumber = decodeStringParam(formattedParams, 0)!!
        assertEquals("+8613800138000", wireNumber)
        assertEquals("138 0013 8000", decodeStringParam(formattedParams, 1))
        assertEquals("call-uuid-99", decodeStringParam(formattedParams, 4))

        // 车机按字段 0 回拨（0x415a）必须通过 Iap2CallCommand 严格号码正则校验
        val dialBackBody = Iap2Csm.u8(0, 0) + Iap2Csm.string(1, wireNumber)
        val parsedDial = Iap2CallCommand.parse(0x415a, dialBackBody)
        assertEquals(Iap2CallCommand.Dial("+8613800138000"), parsedDial)

        // name 为空时同样在字段 1 提供 3-4-4 分组展示
        val nullNameParams = Iap2Csm.parseParams(
            unnamedReport.copy(name = null).wireBody(setOf(0, 1, 4), formatCallerDisplay = true),
        )
        assertEquals("+8613800138000", decodeStringParam(nullNameParams, 0))
        assertEquals("138 0013 8000", decodeStringParam(nullNameParams, 1))

        // 已有联系人姓名时保留原姓名，不修改字段 0
        val namedParams = Iap2Csm.parseParams(
            unnamedReport.copy(name = "张三").wireBody(setOf(0, 1, 4), formatCallerDisplay = true),
        )
        assertEquals("+8613800138000", decodeStringParam(namedParams, 0))
        assertEquals("张三", decodeStringParam(namedParams, 1))
    }

    @Test
    fun extractLinkKeyProbe_sanitizesKeysAndValidatesActiveToken() {
        val normalType4 = JSONObject().put("curManeuverID", 2).put("nextRouteName", "秘密路名")
        assertNull(HudDisplayFormatter.extractLinkKeyProbe(4, normalType4))

        val cameraType4 = JSONObject()
            .put("curManeuverID", 2)
            .put("cameraSpeedLimit", 80)
            .put("nextRouteName", "绝密路名")
            .put("非法\n中文键", "value")
            .put("a".repeat(60), "too_long")
        val probe4 = HudDisplayFormatter.extractLinkKeyProbe(4, cameraType4)
        assertEquals("type=4 extraKeys=cameraSpeedLimit", probe4)
        assertFalse(probe4!!.contains("绝密路名"))
        assertFalse(probe4.contains("80"))
        assertFalse(probe4.contains("非法"))

        val unknownType = JSONObject()
            .put("limitSpeed", 60)
            .put("cameraDist", 250)
            .put("bad key with space", 1)
            .put("敏感地名键", 2)
        assertEquals("type=8 keys=cameraDist,limitSpeed", HudDisplayFormatter.extractLinkKeyProbe(8, unknownType))

        val state = AmapLinkNavigationState()
        assertFalse(state.isActiveToken(0L))
        assertFalse(state.isActiveToken(1L))
        val t1 = state.begin()
        assertTrue(state.isActiveToken(t1))
        val t2 = state.begin()
        assertFalse(state.isActiveToken(t1))
        assertTrue(state.isActiveToken(t2))
    }

    @Test
    fun oppoCarPlusLinkFallbackArrival_survivesRepeatedReadsAndPreWriteLiveCheckFor5sWindow() {
        val carWith = CarWithNavigationState().also { it.begin() }
        val link = AmapLinkNavigationState(wallClockMillis = { 1_700_000_000_000L })
        val token = link.begin()
        val noNotification = ClusterRouteObservation(null, null, null)
        val arbiter = CarWithLinkFallbackArbiter()
        val (hud, _) = newBmwMgu77GuidanceSession()
        val prefs = HudDisplayPrefs(lyricMode = HudLyricMode.WHEN_IDLE)
        val lyric = "故事的小黄花" to "网易云音乐"
        var arrivalSeenAt = 0L

        fun sampleHud(now: Long): NavigationCue? {
            val raw = arbiter.resolveSnapshot(
                directCue = carWith.snapshot(now),
                allowLinkFallback = true,
                linkCueProvider = { link.carPlusHudSnapshot(now, noNotification) },
                linkOwnedGenerationProvider = { link.ownedRouteGeneration(now, noNotification) },
                nowMs = now,
            )
            val hasOwned = arbiter.resolveOwnedRouteGeneration(
                directGeneration = carWith.ownedRouteGeneration(now),
                allowLinkFallback = true,
                linkGenerationProvider = { link.ownedRouteGeneration(now, noNotification) },
            ) != null
            val settled = if (raw?.state == 2 && !hasOwned) {
                if (arrivalSeenAt == 0L) {
                    arrivalSeenAt = now
                    false
                } else {
                    now - arrivalSeenAt >= HudDisplayFormatter.ARRIVAL_SETTLE_MS
                }
            } else {
                arrivalSeenAt = 0L
                false
            }
            return HudDisplayFormatter.resolveHudCue(
                cue = raw,
                prefs = prefs,
                lyricSnapshot = lyric,
                hasOwnedRoute = hasOwned,
                arrivalSettled = settled,
                nowEpochSeconds = 1_700_000_000L + now / 1000L,
            )
        }

        // 1) type=4 开启真实导航
        val turn = JSONObject()
            .put("curManeuverID", 2)
            .put("segmentRemainDist", 180)
            .put("routeRemainDist", 1200)
            .put("routeRemainTime", 180)
            .put("curRouteName", "深南大道")
            .put("nextRouteName", "科技南路")
        assertTrue(link.accept(token, 4, turn, 1_000L, carPlus = true))
        val activeCue = sampleHud(1_000L)!!
        assertEquals(1, activeCue.state)
        assertFalse(activeCue.isLyricDisplay)
        assertTrue(hud.updates(1_000L, true, activeCue).any { it.messageId == 0x5201 })

        // 2) type=200(isArrived=true) 到达，路线所有权立即释放；先查 ownedRouteGeneration 也不得消费到达快照
        assertTrue(link.accept(token, 200, JSONObject().put("action", 0).put("isArrived", true), 5_000L, carPlus = true))
        assertNull(
            arbiter.resolveOwnedRouteGeneration(
                directGeneration = carWith.ownedRouteGeneration(5_000L),
                allowLinkFallback = true,
                linkGenerationProvider = { link.ownedRouteGeneration(5_000L, noNotification) },
            ),
        )

        // 3) 首次读取 + 并发乱序时间（仪表线程带旧时间戳 4999ms 后入锁）+ 4999ms 边界 + queuedUpdates(liveCue) 均必须保持 state=2 且 canStart=true
        val arrivedFirst = sampleHud(5_000L)!!
        assertEquals(2, arrivedFirst.state)
        assertFalse(arrivedFirst.isLyricDisplay)
        // 模拟仪表线程在锁外早 1ms 采集时间戳（4999ms），晚于 HUD 线程进入仲裁器，不得清空刚保留的到达快照
        val outOfOrderClusterRead = arbiter.resolveSnapshot(
            directCue = carWith.snapshot(4_999L),
            allowLinkFallback = true,
            linkCueProvider = { link.carPlusHudSnapshot(4_999L, noNotification) },
            linkOwnedGenerationProvider = { link.ownedRouteGeneration(4_999L, noNotification) },
            nowMs = 4_999L,
        )!!
        assertEquals(2, outOfOrderClusterRead.state)
        val queued = hud.queuedUpdates(
            now = 5_000L,
            enabled = true,
            cue = arrivedFirst,
            liveCue = { true to sampleHud(5_000L) },
        )
        val arrival5201 = queued.single { it.frame.messageId == 0x5201 }
        assertEquals(2, Iap2Csm.parseParams(arrival5201.frame.body).first { it.id == 1 }.value.single().toInt())
        assertTrue("pre-write canStart must stay true across repeated arbiter reads", arrival5201.canStart())
        assertTrue(arrival5201.liveSourceAllowsFirstWrite?.invoke() == true)
        arrival5201.commitStart?.invoke()
        arrival5201.onWritten?.invoke()

        val stillArrivedAt4999 = sampleHud(9_999L)!!
        assertEquals(2, stillArrivedAt4999.state)
        assertFalse(stillArrivedAt4999.isLyricDisplay)

        // 4) 到达满 5000ms 后自动恢复未导航歌词，且真实路线所有权保持 null
        val resumedLyric = sampleHud(10_000L)!!
        assertTrue(resumedLyric.isLyricDisplay)
        assertEquals("♪ 故事的小黄花", resumedLyric.instruction)
        assertNull(
            arbiter.resolveOwnedRouteGeneration(
                directGeneration = carWith.ownedRouteGeneration(10_000L),
                allowLinkFallback = true,
                linkGenerationProvider = { link.ownedRouteGeneration(10_000L, noNotification) },
            ),
        )

        // 5) 再次到达后，4999ms 窗口内若有新导航（type=4）进来必须立即抢占清除旧到达快照
        assertTrue(link.accept(token, 4, JSONObject(turn.toString()).put("segmentRemainDist", 220), 12_000L, carPlus = true))
        assertEquals(1, sampleHud(12_000L)!!.state)
        assertTrue(link.accept(token, 200, JSONObject().put("action", 0).put("isArrived", true), 15_000L, carPlus = true))
        assertEquals(2, sampleHud(15_000L)!!.state)
        assertTrue(link.accept(token, 4, JSONObject(turn.toString()).put("segmentRemainDist", 310), 17_500L, carPlus = true))
        val newNavPreempt = sampleHud(17_500L)!!
        assertEquals(1, newNavPreempt.state)
        assertFalse(newNavPreempt.isLyricDisplay)
    }

    @Test
    fun queuedStatusFrame_rejectsStaleHudSubLineBeforeFirstWrite() {
        val (hud, _) = newBmwMgu77GuidanceSession()
        val nav = NavigationCue(
            instruction = "前方右转",
            maneuver = 2,
            distanceMeters = 200L,
            state = 1,
            nextRoad = "长安街",
            currentRoad = "复兴路",
            remainingDistanceMeters = 2_000L,
            remainingTimeSeconds = 240L,
            estimatedArrivalEpochSeconds = 1_700_000_240L,
            hudSubLine = "♪ 旧歌词",
        )
        var liveSubLine: String? = "♪ 旧歌词"
        val queued = hud.queuedUpdates(
            now = 1_000L,
            enabled = true,
            cue = nav,
            liveCue = { true to nav.copy(hudSubLine = liveSubLine) },
        )
        val statusFrame = queued.single { it.frame.messageId == 0x5201 }
        assertTrue(statusFrame.canStart())

        // 发送前用户关闭并存歌词：该条旧副行 0x5201 帧不得继续写出
        liveSubLine = null
        assertFalse(statusFrame.canStart())
        assertFalse(statusFrame.liveSourceAllowsFirstWrite?.invoke() == true)
    }

    @Test
    fun disabledMasterSwitch_preservesOriginalNavigationIdleAndMediaCallBehavior() {
        val originalNav = NavigationCue(
            instruction = "向右前方行驶 进入京藏高速(G6)辅路",
            maneuver = 2,
            distanceMeters = 320L,
            state = 1,
            nextRoad = "京藏高速(G6)辅路",
            currentRoad = "北四环中路（西向东）",
            remainingDistanceMeters = 6_400L,
            remainingTimeSeconds = 720L,
            estimatedArrivalEpochSeconds = 1_700_000_720L,
            lanes = listOf(
                NavigationLane(direction = 0, recommended = true),
                NavigationLane(direction = 4, recommended = true, foregroundDirection = 3),
            ),
            hudSignal = HudSignal("直行红灯 18秒", observedAt = 1_000L, color = R.string.hud_signal_red),
        )
        val lyric = "故事的小黄花" to "网易云音乐"

        // 总开关关闭（HudDisplayPrefs.DISABLED）时：导航指引、车道、红绿灯、副行全部原样返回
        val passthroughNav = HudDisplayFormatter.resolveHudCue(
            cue = originalNav,
            prefs = HudDisplayPrefs.DISABLED,
            lyricSnapshot = lyric,
            hasOwnedRoute = true,
            arrivalSettled = false,
        )
        assertEquals(originalNav, passthroughNav)
        assertNull(passthroughNav?.hudSubLine)
        assertEquals(listOf(false, false), passthroughNav?.lanes?.map { it.preferred })

        // 空闲态关闭总开关时：严禁输出未导航歌词
        assertNull(
            HudDisplayFormatter.resolveHudCue(
                cue = null,
                prefs = HudDisplayPrefs.DISABLED,
                lyricSnapshot = lyric,
                hasOwnedRoute = false,
                arrivalSettled = true,
            ),
        )
    }
}
