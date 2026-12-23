package io.github.cockpit.session

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.Process
import java.io.File
import kotlinx.coroutines.channels.Channel

/** One IO consumer. A delayed /proc or system service read must not stall the media log writer. */
internal class AudioScheduling {
    private val pending = Channel<Pair<String, Long>>(Channel.CONFLATED)

    fun offer(line: String, epoch: Long = 0) {
        if (line.startsWith("AUDIO-PACING: ") && " reason=periodic " in line) pending.trySend(line to epoch)
    }

    suspend fun run(sample: suspend (String, Long) -> Unit) {
        for ((line, epoch) in pending) sample(line, epoch)
    }

    data class Stats(val nice: Int?, val group: String, val cpuNs: Long?, val waitNs: Long?, val comm: String = "cockpit-audio")
    private data class Sample(val stream: String, val tid: Int, val at: Long, val stats: Stats)
    private var last: Sample? = null
    private var lastAac: Sample? = null
    private var reportedAt = 0L

    fun observe(line: String, now: Long, read: ((Int) -> Stats?)? = null): String? {
        if (!line.startsWith("AUDIO-PACING: ") || " reason=periodic " !in line) return null
        fun field(key: String) = line.substringAfter(" $key=", "").substringBefore(' ')
        val at = field("monoNs").toLongOrNull() ?: return null
        val stream = field("streamConnectionID").takeIf { it.toULongOrNull() != null } ?: return null
        if (at <= 0 || now - at !in 0..1_000_000_000L || at <= (last?.at ?: 0L)) return null
        val wake = field("wake").split(',')
        if (wake.size != 3) return null
        val start = wake[0].toLongOrNull() ?: return null
        val end = wake[1].toLongOrNull() ?: return null
        val tid = wake[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        if (start <= 0 || end !in start..at) return null
        val current = if (read != null) read(tid) else readThread(tid, isAac = false)
        if (current == null) {
            lastAac = null
            return null
        }
        val previous = last?.takeIf { it.stream == stream && it.tid == tid && now - it.at <= 10_000_000_000L }
        last = Sample(stream, tid, at, current)

        // Also sample dedicated cockpit-aac thread when AUDIO-PACING carries a valid `aac=start,end,tid`.
        // Reset the AAC baseline whenever `aac` is absent/invalid or its thread disappears so deltas stay exact.
        val aacField = field("aac").split(',')
        var aacTid: Int? = null
        var aacCallMs: Long? = null
        var aacCurrent: Stats? = null
        var aacPrevious: Sample? = null
        if (aacField.size == 3) {
            val aStart = aacField[0].toLongOrNull()
            val aEnd = aacField[1].toLongOrNull()
            val aTid = aacField[2].toIntOrNull()?.takeIf { it > 0 }
            if (aStart != null && aEnd != null && aTid != null && aStart > 0 && aEnd in aStart..at) {
                aacTid = aTid
                aacCallMs = (aEnd - aStart) / 1_000_000
                aacCurrent = if (read != null) read(aTid) else readThread(aTid, isAac = true)
                if (aacCurrent != null) {
                    aacPrevious = lastAac?.takeIf { it.stream == stream && it.tid == aTid && now - it.at <= 10_000_000_000L }
                    lastAac = Sample(stream, aTid, at, aacCurrent)
                } else {
                    lastAac = null
                }
            } else {
                lastAac = null
            }
        } else {
            lastAac = null
        }

        val lateMs = (end - start) / 1_000_000
        val aacSlow = aacCallMs != null && aacCallMs >= 100
        val aacChanged = aacCurrent != null && aacPrevious != null &&
            (aacPrevious.stats.nice != aacCurrent.nice || aacPrevious.stats.group != aacCurrent.group)
        if (previous != null && lateMs < 100 && !aacSlow && !aacChanged &&
            previous.stats.nice == current.nice && previous.stats.group == current.group &&
            at - reportedAt < 30_000_000_000L) return null
        reportedAt = at
        fun delta(value: Long?, old: Long?) =
            if (value != null && old != null && value >= old) ((value - old) / 1_000_000).toString() else "NA"
        val aacSuffix = if (aacTid != null && aacCurrent != null) {
            " aacTid=$aacTid aacCallMs=${aacCallMs ?: "NA"} aacNice=${aacCurrent.nice ?: "NA"} " +
                "aacGroup=${aacCurrent.group} aacIntervalMs=${delta(at, aacPrevious?.at)} " +
                "aacCpuMs=${delta(aacCurrent.cpuNs, aacPrevious?.stats?.cpuNs)} " +
                "aacWaitMs=${delta(aacCurrent.waitNs, aacPrevious?.stats?.waitNs)}"
        } else {
            ""
        }
        return "AUDIO-SCHED: streamConnectionID=$stream tid=$tid comm=${current.comm} monoNs=$at wakeLateMs=$lateMs " +
            "nice=${current.nice ?: "NA"} group=${current.group} intervalMs=${delta(at, previous?.at)} " +
            "cpuMs=${delta(current.cpuNs, previous?.stats?.cpuNs)} waitMs=${delta(current.waitNs, previous?.stats?.waitNs)}$aacSuffix"
    }

    private fun readThread(tid: Int, isAac: Boolean): Stats? {
        val task = File("/proc/self/task/$tid")
        if (!task.isDirectory) return null
        fun read(name: String) = runCatching { File(task, name).readText().trim() }.getOrNull()
        // ART renames JNI-attached native daemon threads to "Thread-N"; verify the exact expected
        // audio vs AAC role name so cockpit-audio and cockpit-aac never cross-match recycled TIDs.
        val comm = read("comm") ?: return null
        val expected = if (isAac) "cockpit-aac" else "cockpit-audio"
        if (comm != expected && !comm.startsWith("Thread-")) return null
        val stat = read("schedstat")?.split(' ')
        val cpuset = read("cpuset") ?: read("cgroup")?.lineSequence()?.firstOrNull { ":cpuset:" in it }
        val group = cpuset?.substringAfterLast('/')?.takeIf { it in groups } ?: "NA"
        return Stats(runCatching { Process.getThreadPriority(tid) }.getOrNull(), group,
            stat?.getOrNull(0)?.toLongOrNull(), stat?.getOrNull(1)?.toLongOrNull(), comm)
    }

    companion object {
        private val groups = setOf("top-app", "foreground", "background", "restricted", "system-background", "audio-app")

        // Sampled after a stall. This describes recovery conditions, not proof of an OS freeze.
        fun backgroundState(context: Context?): String = runCatching {
            val app = context ?: return "process=NA"
            val process = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
            val manager = app.getSystemService(ActivityManager::class.java)
            val power = app.getSystemService(PowerManager::class.java)
            "importance=${process.importance} restricted=${manager.isBackgroundRestricted} " +
                "idle=${power.isDeviceIdleMode} interactive=${power.isInteractive} saver=${power.isPowerSaveMode} " +
                "batteryExempt=${power.isIgnoringBatteryOptimizations(app.packageName)}"
        }.getOrDefault("process=NA")
    }
}
