package io.github.hypercar.session

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.shizuku.ShellBrokerKind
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

    /** 按 `attemptId` 精准回填最近一趟行程的 12s 防抖快连恢复状态。 */
    fun patchLatestQuickConnectRestored(attemptId: Long?): Boolean {
        var patched = false
        val shouldSchedule = synchronized(lock) {
            val list = _history.value
            val latest = list.firstOrNull() ?: return@synchronized false
            val nextLabel = when (latest.quickConnectAction) {
                "已避让" -> "已避让并恢复"
                "已是关闭" -> "原已关闭，断连已开启"
                else -> return@synchronized false
            }
            if (attemptId != null && latest.attemptId > 0L && latest.attemptId != attemptId) {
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
 * 单趟行程健康卡存储与会话观察入口：
 * - 单线程后台 I/O 落盘，绝不阻塞 UI 或日志热路径；
 * - 对外暴露不可变 [history] `StateFlow` 供首页胶囊与诊断页健康卡订阅。
 */
object TripHealthStore {
    private const val TAG = "TripHealthStore"
    private const val FILE_NAME = "trip_health_history.json"
    private const val POST_TRIP_QC_BACKFILL_WINDOW_MS = 25_000L

    private val initialized = AtomicBoolean(false)
    private val lastFinalizedMonoMs = AtomicLong(0L)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cockpit-trip-health").apply { isDaemon = true }
    }

    private val repository = TripHealthRepository(
        ioExecutor = ioExecutor,
        onPersistFailure = { Log.w(TAG, "persist trip health history failed") },
    )

    val history: StateFlow<List<TripHealthRecord>> = repository.history

    private val tracker = TripHealthTracker { finalized ->
        lastFinalizedMonoMs.set(SystemClock.elapsedRealtime())
        repository.archive(finalized)
        Log.i(
            TAG,
            "archived trip id=${finalized.id} attempt=${finalized.attemptId} outcome=${finalized.outcome} " +
                "duration=${finalized.durationSec}s connectMs=${finalized.connectLatencyMs} " +
                "clusterStream=${finalized.clusterStreamingSec}s wifi=${finalized.wifiBand} reason=${finalized.disconnectReason}",
        )
    }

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
        tracker.onSnapshot(
            snapshot = snapshot,
            brokerKind = brokerKind,
            profileId = profileId,
            nowWallMs = System.currentTimeMillis(),
            nowMonoMs = SystemClock.elapsedRealtime(),
        )
    }

    internal fun onLogLine(line: String) {
        val nowMono = SystemClock.elapsedRealtime()
        if (tracker.hasActiveTrip()) {
            tracker.onLogLine(line, nowMono)
            return
        }
        // 会话结束后的 12s 防抖快连恢复日志到达时，按 attempt 精确回填最近一趟卡片状态
        val lastEnded = lastFinalizedMonoMs.get()
        if (lastEnded > 0L && (nowMono - lastEnded) in 0L..POST_TRIP_QC_BACKFILL_WINDOW_MS) {
            val event = TripHealthFormatter.parseQuickConnectLog(line) ?: return
            if (event.kind == QuickConnectLogEventKind.RESTORED) {
                repository.patchLatestQuickConnectRestored(event.attemptId)
            }
        }
    }

    fun clear() {
        lastFinalizedMonoMs.set(0L)
        repository.clear()
    }
}
