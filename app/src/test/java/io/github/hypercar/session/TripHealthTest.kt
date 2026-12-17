package io.github.hypercar.session

import io.github.hypercar.core.ClusterStreamState
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.shizuku.ShellBrokerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TripHealthTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun normalTripTracksLatencyClusterClampingRealQcAndReport() {
        val archived = mutableListOf<TripHealthRecord>()
        val tracker = TripHealthTracker { archived.add(it) }
        val profile = HeadUnitProfiles.BMW_ID85.id

        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 1L, link = LinkState.Negotiating("等待车机连接")),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_000_000L,
            nowMonoMs = 10_000L,
        )
        tracker.onLogLine("CARPLUS-QC: attempt=1 已确认暂停 1/1 项 [oplus_app/key:1->0] code=0 elapsedMs=21", 11_000L)

        // 3.2s 后建链成功（5GHz 5785MHz，仪表进入推流态）
        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 1L,
                link = LinkState.Connected("BMW M2", 1_700_000_003_200L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(
                    generation = 1L,
                    active = true,
                    videoStream = "READY",
                    clusterStreamState = ClusterStreamState.STREAMING,
                    tcpRetransmissions = 2L,
                ),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_003_200L,
            nowMonoMs = 13_200L,
        )

        // 10s 后切到待命复用（正常计入 10s 推流）
        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 1L,
                link = LinkState.Connected("BMW M2", 1_700_000_003_200L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(
                    generation = 1L,
                    active = true,
                    videoStream = "READY",
                    clusterStreamState = ClusterStreamState.STANDBY,
                    tcpRetransmissions = 3L,
                ),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_013_200L,
            nowMonoMs = 23_200L,
        )
        tracker.onLogLine("AAC-REALTIME-FLUSH: RTSP#1 streamConnectionID=41 monoNs=123 seq=1 rtptime=100 status=Ok confirmed=true", 25_000L)
        // 常态 recoveries=557 与 zeroFillTicks=0 均不得误判为音频异常降级
        tracker.onLogLine("AUDIO-PACING: RTSP#1 streamConnectionID=41 monoNs=124 windowStartMonoNs=100 reason=periodic recoveries=557 skipped_source_frames=0 dropped_media_frames_delta=0 expired_media_ingress_frames_delta=0", 25_500L)
        tracker.onLogLine("CARLINK-AUDIO: RTSP#1 zeroFillTicks=0 zeroFillFrames=0", 25_600L)

        // 模拟 60s 休眠跳变：单次采样钳位上限 15s，不把休眠时间误算成 60s 待命
        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 1L,
                link = LinkState.Stopping,
                wifiFrequencyMhz = 5785,
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_073_200L,
            nowMonoMs = 83_200L,
        )
        // 精确对齐 OppoColorOsController 生产日志「已确认恢复 N/M 项」
        tracker.onLogLine("CARPLUS-QC: attempt=1 已确认恢复 1/1 项 [oplus_app/key->1]（用户断开）code=0 elapsedMs=19", 83_500L)
        tracker.onLogLine("下车蓝牙 ACL 断开", 83_600L)

        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 1L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_074_000L,
            nowMonoMs = 84_000L,
        )

        assertEquals(1, archived.size)
        val rec = archived.single()
        assertEquals(TripOutcome.NORMAL, rec.outcome)
        assertEquals(1L, rec.attemptId)
        assertEquals(3_200L, rec.connectLatencyMs)
        assertEquals(74L, rec.durationSec)
        assertEquals("5GHz", rec.wifiBand)
        assertFalse(rec.had24GhzDegrade)
        assertEquals(10L, rec.clusterStreamingSec)
        assertEquals(15L, rec.clusterStandbySec)
        assertEquals(1, rec.audioBoundaryFlushes)
        assertEquals(0, rec.audioRecoveryEvents)
        assertEquals("已避让并恢复", rec.quickConnectAction)
        assertEquals("下车蓝牙断开", rec.disconnectReason)
        assertTrue(rec.highlights.isEmpty())

        val report = TripHealthFormatter.formatDiagnosticReport(rec)
        assertTrue(report.lines().size <= 20)
        assertTrue(report.contains("BMW M2"))
        assertTrue(report.contains("状态正常"))
        assertTrue(report.contains("已避让并恢复"))
    }

    @Test
    fun videoStreamFailedEndingInIdleIsGradedFailedNotNormal() {
        val archived = mutableListOf<TripHealthRecord>()
        val tracker = TripHealthTracker { archived.add(it) }
        val profile = HeadUnitProfiles.BMW_ID85.id

        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 10L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 1L, active = true, videoStream = "READY"),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_000_000L,
            nowMonoMs = 10_000L,
        )
        // Rust 写入失败设置 videoStream="FAILED" 后发 ended 进入 Idle
        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 10L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 1L, active = true, videoStream = "FAILED"),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_020_000L,
            nowMonoMs = 30_000L,
        )
        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 10L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_021_000L,
            nowMonoMs = 31_000L,
        )

        assertEquals(1, archived.size)
        val rec = archived.single()
        assertEquals(TripOutcome.FAILED, rec.outcome)
        assertEquals("视频推流异常中断", rec.disconnectReason)
        assertTrue(rec.highlights.any { it.contains("视频推流") })
    }

    @Test
    fun videoWriteFailedLogWithoutFailedSnapshotStillGradesFailed() {
        val archived = mutableListOf<TripHealthRecord>()
        val tracker = TripHealthTracker { archived.add(it) }
        val profile = HeadUnitProfiles.BMW_ID85.id

        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 12L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 1L, active = true, videoStream = "READY", writtenFrames = 50L),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_000_000L,
            nowMonoMs = 10_000L,
        )
        // 模拟 1s 采样前即发生视频写失败并紧接着 ended -> Idle（未收到 videoStream=FAILED 快照）
        tracker.onLogLine("VIDEO: write failed: broken pipe; conn=1", 20_000L)
        // 即使紧接着收到同代次无新帧的陈旧快照，也不得抹除失败标记
        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 12L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 1L, active = true, videoStream = "READY", writtenFrames = 50L),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_010_100L,
            nowMonoMs = 20_100L,
        )
        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 12L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_010_500L,
            nowMonoMs = 20_500L,
        )

        assertEquals(1, archived.size)
        assertEquals(TripOutcome.FAILED, archived.single().outcome)
        assertEquals("视频推流异常中断", archived.single().disconnectReason)
    }

    @Test
    fun activationOrProjectionFailureBaselineBlocksStaleReadyAndClearsOnNewGenWithRebuildCarryOver() {
        // 用例 A：同代次无新帧 READY 快照不得清除激活失败/投屏失败标记
        val staleArchived = mutableListOf<TripHealthRecord>()
        val staleTracker = TripHealthTracker { staleArchived.add(it) }
        val profile = HeadUnitProfiles.BMW_ID85.id

        staleTracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 13L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(
                    generation = 1L,
                    active = true,
                    videoStream = "READY",
                    writtenFrames = 50L,
                    rebuilds = 1L,
                ),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_000_000L,
            nowMonoMs = 10_000L,
        )
        // 单独出现激活失败 + 投屏失败（未出现 videoStream=FAILED）
        staleTracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 13L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(
                    generation = 1L,
                    active = false,
                    activationFailure = "首轮激活超时",
                    videoProjectionFailed = true,
                    writtenFrames = 50L,
                    rebuilds = 1L,
                ),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_005_000L,
            nowMonoMs = 15_000L,
        )
        // 同代次无新帧的 READY 陈旧快照不得误清失败标记
        staleTracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 13L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(
                    generation = 1L,
                    active = true,
                    videoStream = "READY",
                    writtenFrames = 50L,
                    rebuilds = 1L,
                ),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_006_000L,
            nowMonoMs = 16_000L,
        )
        staleTracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 13L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_007_000L,
            nowMonoMs = 17_000L,
        )
        assertEquals(1, staleArchived.size)
        assertEquals(TripOutcome.FAILED, staleArchived.single().outcome)
        assertEquals("首轮激活超时", staleArchived.single().disconnectReason)

        // 用例 A2：第 1 代活跃 -> 第 2 代非活跃失败 -> 第 2 代无新帧 READY，不得绕过失败基线误清
        val gen2FailArchived = mutableListOf<TripHealthRecord>()
        val gen2FailTracker = TripHealthTracker { gen2FailArchived.add(it) }
        gen2FailTracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 15L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 1L, active = true, videoStream = "READY", writtenFrames = 30L),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_000_000L,
            nowMonoMs = 10_000L,
        )
        gen2FailTracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 15L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 2L, active = false, activationFailure = "二代激活失败", writtenFrames = 0L),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_005_000L,
            nowMonoMs = 15_000L,
        )
        gen2FailTracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 15L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 2L, active = true, videoStream = "READY", writtenFrames = 0L),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_006_000L,
            nowMonoMs = 16_000L,
        )
        gen2FailTracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 15L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_007_000L,
            nowMonoMs = 17_000L,
        )
        assertEquals(1, gen2FailArchived.size)
        assertEquals(TripOutcome.FAILED, gen2FailArchived.single().outcome)
        assertEquals("二代激活失败", gen2FailArchived.single().disconnectReason)

        // 用例 B：跨代次真正恢复 READY 清除旧失败标记，并累加保留第 1 代与第 2 代重建计数（1 + 1 = 2）
        val recoveredArchived = mutableListOf<TripHealthRecord>()
        val recoveredTracker = TripHealthTracker { recoveredArchived.add(it) }
        recoveredTracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 14L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(
                    generation = 1L,
                    active = true,
                    videoStream = "READY",
                    writtenFrames = 50L,
                    rebuilds = 1L,
                ),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_000_000L,
            nowMonoMs = 10_000L,
        )
        recoveredTracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 14L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(
                    generation = 1L,
                    active = false,
                    activationFailure = "首轮激活超时",
                    videoProjectionFailed = true,
                    writtenFrames = 50L,
                    rebuilds = 1L,
                ),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_005_000L,
            nowMonoMs = 15_000L,
        )
        recoveredTracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 14L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(
                    generation = 2L,
                    active = true,
                    videoStream = "READY",
                    writtenFrames = 120L,
                    rebuilds = 1L,
                ),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_015_000L,
            nowMonoMs = 25_000L,
        )
        // 同时验证原本已关闭的快连收到恢复时不误报为「已避让并恢复」
        recoveredTracker.onLogLine("CARPLUS-QC: attempt=14 设备快连当前已关闭，已登记断连自动开启", 26_000L)
        recoveredTracker.onLogLine("CARPLUS-QC: attempt=14 已确认恢复 1/1 项 [oplus_app/key->1]（用户断开）", 35_000L)
        recoveredTracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 14L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_040_000L,
            nowMonoMs = 50_000L,
        )

        assertEquals(1, recoveredArchived.size)
        val rec = recoveredArchived.single()
        assertEquals(TripOutcome.NORMAL, rec.outcome)
        assertEquals("原已关闭，断连已开启", rec.quickConnectAction)
        assertEquals(2L, rec.videoRebuilds)
    }

    @Test
    fun transientVideoFailureRecoveredToReadyStaysNormal() {
        val archived = mutableListOf<TripHealthRecord>()
        val tracker = TripHealthTracker { archived.add(it) }
        val profile = HeadUnitProfiles.BMW_ID85.id

        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 11L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 1L, active = true, videoStream = "FAILED"),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_000_000L,
            nowMonoMs = 10_000L,
        )
        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 11L,
                link = LinkState.Connected("BMW M2", 1_700_000_000_000L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 2L, active = true, videoStream = "READY", rebuilds = 1L),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_005_000L,
            nowMonoMs = 15_000L,
        )
        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 11L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_030_000L,
            nowMonoMs = 40_000L,
        )

        assertEquals(1, archived.size)
        assertEquals(TripOutcome.NORMAL, archived.single().outcome)
    }

    @Test
    fun rapidRetrySeparatesAttemptsEvenWhenIdleConflated() {
        val archived = mutableListOf<TripHealthRecord>()
        val tracker = TripHealthTracker { archived.add(it) }
        val profile = HeadUnitProfiles.BMW_ID85.id

        // 尝试 1 未连上且持续 5s
        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 20L, link = LinkState.Negotiating("尝试1")),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_000_000L,
            nowMonoMs = 100_000L,
        )
        tracker.onLogLine("CARPLUS-QC: attempt=20 已确认暂停 0/1 项 err=denied", 101_000L)

        // StateFlow 合并掉了中间 Idle，直接进入尝试 2 并 1.5s 后成功建链
        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 21L, link = LinkState.Negotiating("尝试2")),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_005_000L,
            nowMonoMs = 105_000L,
        )
        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 21L,
                link = LinkState.Connected("BMW M2", 1_700_000_006_500L),
                wifiFrequencyMhz = 5785,
                pipeline = PipelineDiagnostics(generation = 1L, active = true, videoStream = "READY"),
            ),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_006_500L,
            nowMonoMs = 106_500L,
        )
        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 21L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 1_700_000_036_500L,
            nowMonoMs = 136_500L,
        )

        assertEquals(2, archived.size)
        assertEquals(20L, archived[0].attemptId)
        assertEquals(TripOutcome.FAILED, archived[0].outcome)
        assertEquals("未避让（跳过/失败）", archived[0].quickConnectAction)
        assertEquals(21L, archived[1].attemptId)
        assertEquals(TripOutcome.NORMAL, archived[1].outcome)
        assertEquals(1_500L, archived[1].connectLatencyMs)
    }

    @Test
    fun degradedTripAggregatesAcrossPipelineGenerationsAndSanitizesMacAndNewlines() {
        val archived = mutableListOf<TripHealthRecord>()
        val tracker = TripHealthTracker { archived.add(it) }
        val profile = HeadUnitProfiles.BMW_ID85.id

        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 2L,
                link = LinkState.Connected("BMW\nM2 AA:BB:CC:DD:EE:FF", 1_700_000_100_000L),
                wifiFrequencyMhz = 2462,
                pipeline = PipelineDiagnostics(
                    generation = 1L,
                    active = true,
                    videoStream = "READY",
                    rebuilds = 2L,
                    timingSendErrors = 1L,
                    tcpRetransmissions = 12L,
                ),
            ),
            brokerKind = ShellBrokerKind.None,
            profileId = profile,
            nowWallMs = 1_700_000_100_000L,
            nowMonoMs = 100_000L,
        )
        // 实车级音频异常：479 帧不触发、480 帧精确触发、同流计数器归零后新跳帧不漏报、媒体丢帧及补零
        tracker.onLogLine("AUDIO-PACING: RTSP#2 streamConnectionID=55 monoNs=1100 reason=periodic recoveries=10 skipped_source_frames=479 dropped_media_frames_delta=0 expired_media_ingress_frames_delta=0", 108_000L)
        tracker.onLogLine("AUDIO-PACING: RTSP#2 streamConnectionID=55 monoNs=1200 reason=periodic recoveries=28 skipped_source_frames=959 dropped_media_frames_delta=0 expired_media_ingress_frames_delta=0", 110_000L)
        tracker.onLogLine("AUDIO-PACING: RTSP#2 streamConnectionID=55 monoNs=1300 reason=retired recoveries=30 skipped_source_frames=480 dropped_media_frames_delta=0 expired_media_ingress_frames_delta=0", 125_000L)
        tracker.onLogLine("AUDIO-PACING: RTSP#2 streamConnectionID=56 monoNs=1350 reason=periodic recoveries=10 skipped_source_frames=0 dropped_media_frames_delta=0 expired_media_ingress_frames_delta=352", 128_000L)
        tracker.onLogLine("CARLINK-AUDIO: RTSP#2 zeroFillTicks=2 zeroFillFrames=704", 129_000L)

        tracker.onSnapshot(
            snapshot = SessionSnapshot(
                connectionAttemptId = 2L,
                link = LinkState.Connected("BMW\nM2 AA:BB:CC:DD:EE:FF", 1_700_000_100_000L),
                wifiFrequencyMhz = 5180,
                pipeline = PipelineDiagnostics(
                    generation = 2L,
                    active = true,
                    videoStream = "READY",
                    rebuilds = 2L,
                    timingReceiveErrors = 1L,
                    tcpRetransmissions = 4L,
                ),
            ),
            brokerKind = ShellBrokerKind.None,
            profileId = profile,
            nowWallMs = 1_700_000_130_000L,
            nowMonoMs = 130_000L,
        )
        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 2L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.None,
            profileId = profile,
            nowWallMs = 1_700_000_140_000L,
            nowMonoMs = 140_000L,
        )

        assertEquals(1, archived.size)
        val rec = archived.single()
        assertEquals(TripOutcome.DEGRADED, rec.outcome)
        assertTrue(rec.had24GhzDegrade)
        assertEquals(4L, rec.videoRebuilds)
        assertEquals(2L, rec.timingErrors)
        assertEquals(12L, rec.maxTcpRetransmissions)
        assertEquals(4, rec.audioRecoveryEvents)
        assertFalse(rec.carName.contains("\n"))
        assertFalse(rec.carName.contains("AA:BB:CC:DD:EE:FF"))
        assertTrue(rec.carName.contains("[MAC]"))
        val report = TripHealthFormatter.formatDiagnosticReport(rec)
        assertTrue(report.lines().size <= 15)
    }

    @Test
    fun failedTripArchivesOnceAndPhantomShortBounceIsFiltered() {
        val archived = mutableListOf<TripHealthRecord>()
        val tracker = TripHealthTracker { archived.add(it) }
        val profile = HeadUnitProfiles.BMW_ID85.id

        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 3L, link = LinkState.Negotiating("尝试")),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 200_000L,
            nowMonoMs = 200_000L,
        )
        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 3L, link = LinkState.Idle),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 201_000L,
            nowMonoMs = 201_000L,
        )
        assertTrue(archived.isEmpty())

        tracker.onSnapshot(
            snapshot = SessionSnapshot(connectionAttemptId = 4L, link = LinkState.Negotiating("协商中")),
            brokerKind = ShellBrokerKind.BuiltIn,
            profileId = profile,
            nowWallMs = 210_000L,
            nowMonoMs = 210_000L,
        )
        val failedSnap = SessionSnapshot(connectionAttemptId = 4L, link = LinkState.Failed("Wi-Fi 热点连接超时"))
        tracker.onSnapshot(failedSnap, ShellBrokerKind.BuiltIn, profile, 211_200L, 211_200L)
        tracker.onSnapshot(failedSnap.appendLogs(listOf("extra log")), ShellBrokerKind.BuiltIn, profile, 211_500L, 211_500L)
        tracker.onSnapshot(SessionSnapshot(connectionAttemptId = 4L, link = LinkState.Idle), ShellBrokerKind.BuiltIn, profile, 212_000L, 212_000L)

        assertEquals(1, archived.size)
        assertEquals(TripOutcome.FAILED, archived.single().outcome)
        assertNull(archived.single().connectLatencyMs)
        assertEquals("Wi-Fi 热点连接超时", archived.single().disconnectReason)
    }

    @Test
    fun repositorySerializesLoadArchiveClearAndAttemptMatchedBackfill() {
        val file = File(tempFolder.root, "trip_health_history.json")
        val codec = TripHealthFileCodec(file, maxRecords = 20)
        val existing = sampleRecord(id = 100L, attemptId = 5L, quickConnect = "已避让并恢复")
        assertTrue(codec.save(listOf(existing)))

        val executor = Executors.newSingleThreadExecutor()
        try {
            // 阻塞单线程执行器，模拟初始化加载尚未执行前就发生了新归档
            val gate = CountDownLatch(1)
            executor.execute { gate.await(5, TimeUnit.SECONDS) }

            val repo = TripHealthRepository(executor)
            repo.attachCodecAndLoad(codec)

            val fresh = sampleRecord(id = 200L, attemptId = 8L, quickConnect = "已避让")
            repo.archive(fresh)

            gate.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)

            // 磁盘与内存都必须同时保留 fresh 与 existing（绝不能丢失旧历史）
            assertEquals(listOf(200L, 100L), repo.history.value.map { it.id })
            assertEquals(listOf(200L, 100L), codec.load().map { it.id })

            // 不匹配的 attempt 不回填；匹配的 attempt 精确回填为「已避让并恢复」
            assertFalse(repo.patchLatestQuickConnectRestored(attemptId = 999L))
            assertEquals("已避让", repo.history.value.first().quickConnectAction)
            assertTrue(repo.patchLatestQuickConnectRestored(attemptId = 8L))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals("已避让并恢复", codec.load().first().quickConnectAction)

            // 清空后即使此前有归档，磁盘最终也保持为空（不复活）
            repo.clear()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(repo.history.value.isEmpty())
            assertTrue(codec.load().isEmpty())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun fileCodecRoundTripsCapsAt20AndSurvivesCorruption() {
        val file = File(tempFolder.root, "trip_health_codec.json")
        val codec = TripHealthFileCodec(file, maxRecords = 20)

        val records = (1..25).map { idx -> sampleRecord(id = 1_000L + idx, attemptId = idx.toLong()) }
        assertTrue(codec.save(records))
        val loaded = codec.load()
        assertEquals(20, loaded.size)
        assertEquals(1_001L, loaded.first().id)
        assertEquals(1_020L, loaded.last().id)

        file.writeText("{corrupted-json", Charsets.UTF_8)
        assertTrue(codec.load().isEmpty())
    }

    private fun sampleRecord(
        id: Long,
        attemptId: Long = 1L,
        quickConnect: String = "已避让并恢复",
    ) = TripHealthRecord(
        id = id,
        attemptId = attemptId,
        startedAtMs = 1_700_000_000_000L + id,
        endedAtMs = 1_700_000_060_000L + id,
        durationSec = 60L,
        carName = "BMW M2",
        profileId = "bmw_id85",
        brokerKind = ShellBrokerKind.BuiltIn.name,
        connectLatencyMs = 2_500L,
        wifiBand = "5GHz",
        wifiFrequencyMhz = 5785,
        had24GhzDegrade = false,
        clusterStreamingSec = 50L,
        clusterStandbySec = 5L,
        audioBoundaryFlushes = 1,
        audioRecoveryEvents = 0,
        videoRebuilds = 0L,
        maxTcpRetransmissions = 1L,
        timingErrors = 0L,
        quickConnectAction = quickConnect,
        outcome = TripOutcome.NORMAL,
        disconnectReason = "正常结束",
        highlights = emptyList(),
    )
}
