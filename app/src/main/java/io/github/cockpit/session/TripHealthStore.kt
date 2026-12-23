package io.github.cockpit.session

import android.content.Context
import android.os.SystemClock
import io.github.cockpit.session.AsyncLogcat as Log
import io.github.cockpit.core.SessionSnapshot
import io.github.cockpit.shizuku.ShellBrokerKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 纯逻辑单文件原子读写编解码器（支持本地 JVM 单元测试）：
 * - 最多保留最近 [MAX_RECORDS] 趟行程（最新在前）；
 * - 写入先落临时文件再执行 `ATOMIC_MOVE`（不支持原子移动时退回 `REPLACE_EXISTING`），防断电半写损坏；
 * - 文件损坏或格式错误时优雅降级返回空列表，绝不抛出未捕获异常。
 */
internal class TripHealthFileCodec(
    private val file: File,
    private val maxRecords: Int = MAX_RECORDS,
) {
    fun load(): List<TripHealthRecord> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val raw = file.readText(StandardCharsets.UTF_8)
            if (raw.isBlank()) return emptyList()
            val root = JSONObject(raw)
            val arr = root.optJSONArray("trips") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i)?.let(TripHealthRecord::fromJson)
                    if (item != null) add(item)
                }
            }.take(maxRecords)
        }.getOrElse {
            emptyList()
        }
    }

    fun save(records: List<TripHealthRecord>): Boolean = runCatching {
        val trimmed = records.take(maxRecords)
        val root = JSONObject().apply {
            put("version", 1)
            put("trips", JSONArray().apply { trimmed.forEach { put(it.toJson()) } })
        }
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${file.name}.tmp")
        tmp.writeText(root.toString(), StandardCharsets.UTF_8)
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Throwable) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        true
    }.getOrElse {
        false
    }

    companion object {
        const val MAX_RECORDS = 20
    }
}

/**
 * 纯逻辑单写入者历史仓（支持本地 JVM 并发单测）：
 * - 初始磁盘加载、归档、回填与清空全部串行落到同一单线程 `ioExecutor`；
 * - 所有落盘任务不在调用线程捕获快照，而是在 `ioExecutor` 执行时于锁内读取**最新**内存快照且严格等待初始加载完成；
 * - 彻底杜绝「初始化期间先归档覆盖历史」及「清空后旧写任务复活已清空记录」两类竞态。
 */
internal class TripHealthRepository(
    private val ioExecutor: ExecutorService,
    private val maxRecords: Int = TripHealthFileCodec.MAX_RECORDS,
    private val onPersistFailure: () -> Unit = {},
) {
    private val lock = Any()
    private val clearGeneration = AtomicLong(0L)
    private var codec: TripHealthFileCodec? = null
    private var diskLoaded = false
    private var dirtyBeforeLoad = false

    private val _history = MutableStateFlow<List<TripHealthRecord>>(emptyList())
    val history: StateFlow<List<TripHealthRecord>> = _history.asStateFlow()

    fun attachCodecAndLoad(fileCodec: TripHealthFileCodec) {
        val genBeforeLoad: Long
        synchronized(lock) {
            if (codec != null) return
            codec = fileCodec
            genBeforeLoad = clearGeneration.get()
        }
        ioExecutor.execute {
            val loaded = fileCodec.load()
            val toPersistNow: List<TripHealthRecord>? = synchronized(lock) {
                diskLoaded = true
                if (clearGeneration.get() == genBeforeLoad && loaded.isNotEmpty()) {
                    val existingIds = _history.value.mapTo(HashSet()) { it.id }
                    val merged = (_history.value + loaded.filterNot { it.id in existingIds }).take(maxRecords)
                    _history.value = merged
                }
                if (dirtyBeforeLoad) {
                    dirtyBeforeLoad = false
                    _history.value
                } else {
                    null
                }
            }
            if (toPersistNow != null && !fileCodec.save(toPersistNow)) {
                onPersistFailure()
            }
        }
    }

    fun archive(record: TripHealthRecord) {
        val shouldSchedule = synchronized(lock) {
            _history.value = (listOf(record) + _history.value).take(maxRecords)
            if (diskLoaded) {
                true
            } else {
                dirtyBeforeLoad = true
                false
            }
        }
        if (shouldSchedule) scheduleLatestPersist()
    }

    /** 按 `attemptId`（含同一次断连链路被抑制的后台重试代次集合）与目标行程 `expectedTripId` 精准回填快连恢复状态。 */
    fun patchLatestQuickConnectRestored(
        attemptId: Long?,
        allowedAttemptIds: Set<Long> = emptySet(),
        expectedTripId: Long? = null,
    ): Boolean {
        var patched = false
        val shouldSchedule = synchronized(lock) {
            val list = _history.value
            val latest = list.firstOrNull() ?: return@synchronized false
            if (expectedTripId != null && latest.id != expectedTripId) {
                return@synchronized false
            }
            val nextLabel = when (latest.quickConnectAction) {
                "已避让" -> "已避让并恢复"
                "已是关闭" -> "原已关闭，断连已开启"
                else -> return@synchronized false
            }
            val matchesAttempt = attemptId == null ||
                latest.attemptId <= 0L ||
                latest.attemptId == attemptId ||
                (attemptId in allowedAttemptIds && latest.attemptId in allowedAttemptIds)
            if (!matchesAttempt) {
                return@synchronized false
            }
            _history.value = listOf(latest.copy(quickConnectAction = nextLabel)) + list.drop(1)
            patched = true
            if (diskLoaded) {
                true
            } else {
                dirtyBeforeLoad = true
                false
            }
        }
        if (shouldSchedule) scheduleLatestPersist()
        return patched
    }

    fun clear() {
        val shouldSchedule = synchronized(lock) {
            clearGeneration.incrementAndGet()
            _history.value = emptyList()
            if (diskLoaded) {
                true
            } else {
                dirtyBeforeLoad = true
                false
            }
        }
        if (shouldSchedule) scheduleLatestPersist()
    }

    private fun scheduleLatestPersist() {
        ioExecutor.execute {
            val (fileCodec, snapshot) = synchronized(lock) {
                val c = codec ?: return@execute
                if (!diskLoaded) return@execute
                c to _history.value
            }
            if (!fileCodec.save(snapshot)) {
                onPersistFailure()
            }
        }
    }
}

/**
 * 纯逻辑行程归档与跨重试快连回填协调器（支持本地 JVM 单元测试）：
 * - 当断连后的后台自动重试未建链结束时，不归档新行程卡，而是将其 `attemptId` 关联到最近一趟有效行程
 *   并刷新 25s 回填窗口锚点，保证延迟到达的 `CARPLUS-QC: attempt=2 已确认恢复` 能精准回填到原行程卡。
 */
internal class TripHealthCoordinator(
    private val repository: TripHealthRepository,
    private val clockMonoMs: () -> Long,
    private val postTripQcBackfillWindowMs: Long = POST_TRIP_QC_BACKFILL_WINDOW_MS,
    private val onTripArchived: (TripHealthRecord) -> Unit = {},
) {
    private val backfillLock = Any()
    private var anchorTripId: Long = 0L
    private var lastBackfillAnchorMonoMs: Long = 0L
    private val backfillAttemptIds = HashSet<Long>()

    private val tracker = TripHealthTracker(
        onSuppressedRetryEnded = { suppressed ->
            val target: Pair<Long, Set<Long>>? = synchronized(backfillLock) {
                if (anchorTripId > 0L && lastBackfillAnchorMonoMs > 0L) {
                    if (suppressed.attemptId > 0L) backfillAttemptIds.add(suppressed.attemptId)
                    if (suppressed.endedAtMonoMs > lastBackfillAnchorMonoMs) {
                        lastBackfillAnchorMonoMs = suppressed.endedAtMonoMs
                    }
                    anchorTripId to backfillAttemptIds.toSet()
                } else {
                    null
                }
            }
            if (suppressed.quickConnectRestored && target != null) {
                val (tripId, allowed) = target
                repository.patchLatestQuickConnectRestored(
                    attemptId = suppressed.attemptId.takeIf { it > 0L },
                    allowedAttemptIds = allowed,
                    expectedTripId = tripId,
                )
            }
        },
        onTripFinalized = { finalized ->
            val finalizedMono = clockMonoMs()
            // 先归档入库再发布新行程回填锚点，避免并发 onLogLine 在新卡入库前误改上一趟旧卡
            repository.archive(finalized)
            synchronized(backfillLock) {
                anchorTripId = finalized.id
                lastBackfillAnchorMonoMs = finalizedMono
                backfillAttemptIds.clear()
                if (finalized.attemptId > 0L) backfillAttemptIds.add(finalized.attemptId)
            }
            onTripArchived(finalized)
        },
    )

    fun onSnapshot(
        snapshot: SessionSnapshot,
        brokerKind: ShellBrokerKind,
        profileId: String,
        nowWallMs: Long,
        nowMonoMs: Long,
    ) {
        tracker.onSnapshot(
            snapshot = snapshot,
            brokerKind = brokerKind,
            profileId = profileId,
            nowWallMs = nowWallMs,
            nowMonoMs = nowMonoMs,
        )
    }

    fun onLogLine(line: String, nowMonoMs: Long) {
        // 单次加锁内判定是否已被当前匹配的活跃行程消费，彻底消除读取 activeAttemptId 与入锁间的 TOCTOU 窗口
        if (tracker.onLogLine(line, nowMonoMs)) return
        val event = TripHealthFormatter.parseQuickConnectLog(line) ?: return
        if (event.kind != QuickConnectLogEventKind.RESTORED) return

        val target: Pair<Long, Set<Long>>? = synchronized(backfillLock) {
            val anchor = lastBackfillAnchorMonoMs
            if (anchorTripId > 0L && anchor > 0L && (nowMonoMs - anchor) in 0L..postTripQcBackfillWindowMs) {
                anchorTripId to backfillAttemptIds.toSet()
            } else {
                null
            }
        }
        if (target != null) {
            val (tripId, allowed) = target
            repository.patchLatestQuickConnectRestored(
                attemptId = event.attemptId,
                allowedAttemptIds = allowed,
                expectedTripId = tripId,
            )
        }
    }

    fun clear() {
        synchronized(backfillLock) {
            anchorTripId = 0L
            lastBackfillAnchorMonoMs = 0L
            backfillAttemptIds.clear()
        }
        repository.clear()
    }

    companion object {
        const val POST_TRIP_QC_BACKFILL_WINDOW_MS = 25_000L
    }
}

/**
 * 单趟行程健康卡存储与会话观察入口：
 * - 单线程后台 I/O 落盘，绝不阻塞 UI 或日志热路径；
 * - 对外暴露不可变 [history] `StateFlow` 供首页胶囊与诊断页健康卡订阅。
 */
object TripHealthStore {
    private const val TAG = "TripHealthStore"
    private const val FILE_NAME = "trip_health_history.json"

    private val initialized = AtomicBoolean(false)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cockpit-trip-health").apply { isDaemon = true }
    }

    private val repository = TripHealthRepository(
        ioExecutor = ioExecutor,
        onPersistFailure = { Log.w(TAG, "persist trip health history failed") },
    )

    val history: StateFlow<List<TripHealthRecord>> = repository.history

    private val coordinator = TripHealthCoordinator(
        repository = repository,
        clockMonoMs = SystemClock::elapsedRealtime,
        onTripArchived = { finalized ->
            Log.i(
                TAG,
                "archived trip id=${finalized.id} attempt=${finalized.attemptId} outcome=${finalized.outcome} " +
                    "duration=${finalized.durationSec}s connectMs=${finalized.connectLatencyMs} " +
                    "clusterStream=${finalized.clusterStreamingSec}s wifi=${finalized.wifiBand} reason=${finalized.disconnectReason}",
            )
        },
    )

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        repository.attachCodecAndLoad(TripHealthFileCodec(file))
    }

    internal fun onSnapshot(
        snapshot: SessionSnapshot,
        brokerKind: ShellBrokerKind,
        profileId: String,
    ) {
        coordinator.onSnapshot(
            snapshot = snapshot,
            brokerKind = brokerKind,
            profileId = profileId,
            nowWallMs = System.currentTimeMillis(),
            nowMonoMs = SystemClock.elapsedRealtime(),
        )
    }

    internal fun onLogLine(line: String) {
        coordinator.onLogLine(line, SystemClock.elapsedRealtime())
    }

    fun clear() {
        coordinator.clear()
    }
}
