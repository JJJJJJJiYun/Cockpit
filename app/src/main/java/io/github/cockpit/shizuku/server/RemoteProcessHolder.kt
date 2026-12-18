package io.github.cockpit.shizuku.server

import android.os.ParcelFileDescriptor
import android.util.Log
import io.github.cockpit.shizuku.ICockpitRemoteProcess
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit

/**
 * 纯逻辑活跃进程追踪器（支持 JVM 单元测试）：
 * 在同一把锁内同步准入状态（`accepting`）与进程集合：
 * - 客户端死亡或守护退出时原子关闭准入并销毁全部活跃进程；
 * - 迟到的注册请求会被拒绝（返回 `false`）并由调用方立即销毁，彻底消除死亡与注册竞态。
 */
internal class ActiveProcessRegistry<P : Any>(
    private val destroyAction: (P) -> Unit,
) {
    private val lock = Any()
    private var accepting = true
    private var permanentlyClosed = false
    private val active = Collections.newSetFromMap(IdentityHashMap<P, Boolean>())

    fun register(process: P): Boolean = synchronized(lock) {
        if (!accepting || permanentlyClosed) return false
        active.add(process)
        true
    }

    fun unregister(process: P) = synchronized(lock) {
        active.remove(process)
    }

    fun resumeAccepting() = synchronized(lock) {
        if (!permanentlyClosed) accepting = true
    }

    /** 客户端死亡时暂停准入并销毁全部在途命令进程。 */
    fun suspendAndDestroyAll(): Int {
        val snapshot = synchronized(lock) {
            accepting = false
            active.toList().also { active.clear() }
        }
        for (proc in snapshot) {
            runCatching { destroyAction(proc) }
        }
        return snapshot.size
    }

    /** 守护进程退出时永久关闭准入并销毁全部活跃进程。 */
    fun closeAndDestroyAll(): Int {
        val snapshot = synchronized(lock) {
            permanentlyClosed = true
            accepting = false
            active.toList().also { active.clear() }
        }
        for (proc in snapshot) {
            runCatching { destroyAction(proc) }
        }
        return snapshot.size
    }

    fun count(): Int = synchronized(lock) { active.size }
}

/**
 * 将 `java.lang.Process` 桥接为自有 AIDL [ICockpitRemoteProcess]（运行在 UID 2000 守护进程中）。
 * 注意：构造阶段不启动回收线程，调用方必须先向 [ActiveProcessRegistry] 完成登记后再调用 [startReaper]，
 * 消除快速退出命令先于登记完成而残留在进程表的竞态。
 */
internal class RemoteProcessHolder(
    private val process: Process,
    private val onFinished: () -> Unit = {},
) : ICockpitRemoteProcess.Stub() {
    private val lock = Any()
    private var stdinExported = false
    private var stdoutExported = false
    private var stderrExported = false
    private var reaperStarted = false
    private var finishedNotified = false

    fun startReaper() {
        val shouldStart = synchronized(lock) {
            if (reaperStarted) false else {
                reaperStarted = true
                true
            }
        }
        if (!shouldStart) return
        Thread({
            try {
                process.waitFor()
            } catch (t: Throwable) {
                Log.w(TAG, "reaper wait failed err=${t.javaClass.simpleName}")
            } finally {
                notifyFinishedOnce()
            }
        }, "cockpit-proc-reaper").apply {
            isDaemon = true
            start()
        }
    }

    override fun getOutputStream(): ParcelFileDescriptor? = synchronized(lock) {
        if (stdinExported) return null
        stdinExported = true
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        pumpStream("cockpit-proc-in") {
            ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { src ->
                process.outputStream.use { dst -> copyAll(src, dst) }
            }
        }
        writeEnd
    }

    override fun getInputStream(): ParcelFileDescriptor? = synchronized(lock) {
        if (stdoutExported) return null
        stdoutExported = true
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        pumpStream("cockpit-proc-out") {
            process.inputStream.use { src ->
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { dst -> copyAll(src, dst) }
            }
        }
        readEnd
    }

    override fun getErrorStream(): ParcelFileDescriptor? = synchronized(lock) {
        if (stderrExported) return null
        stderrExported = true
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        pumpStream("cockpit-proc-err") {
            process.errorStream.use { src ->
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { dst -> copyAll(src, dst) }
            }
        }
        readEnd
    }

    override fun waitFor(): Int = try {
        process.waitFor()
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        -1
    } finally {
        if (!process.isAlive) notifyFinishedOnce()
    }

    override fun exitValue(): Int = process.exitValue()

    override fun destroy() {
        runCatching { process.destroy() }.onFailure { Log.w(TAG, "process.destroy err=${it.javaClass.simpleName}") }
        runCatching { if (process.isAlive) process.destroyForcibly() }
            .onFailure { Log.w(TAG, "process.destroyForcibly err=${it.javaClass.simpleName}") }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
        notifyFinishedOnce()
    }

    override fun alive(): Boolean = process.isAlive

    override fun waitForTimeout(timeout: Long, unitName: String?): Boolean {
        val unit = runCatching {
            if (unitName.isNullOrBlank()) TimeUnit.MILLISECONDS else TimeUnit.valueOf(unitName)
        }.getOrDefault(TimeUnit.MILLISECONDS)
        return try {
            process.waitFor(timeout, unit).also { exited ->
                if (exited) notifyFinishedOnce()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun notifyFinishedOnce() {
        val shouldNotify = synchronized(lock) {
            if (finishedNotified) false else {
                finishedNotified = true
                true
            }
        }
        if (shouldNotify) {
            runCatching(onFinished).onFailure {
                Log.w(TAG, "onFinished callback failed err=${it.javaClass.simpleName}")
            }
        }
    }

    private fun pumpStream(name: String, block: () -> Unit) {
        Thread({
            runCatching(block).onFailure {
                Log.d(TAG, "pipe pump ended name=$name err=${it.javaClass.simpleName}")
            }
        }, name).apply {
            isDaemon = true
            start()
        }
    }

    private fun copyAll(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(8192)
        while (true) {
            val n = src.read(buf)
            if (n <= 0) break
            dst.write(buf, 0, n)
            dst.flush()
        }
    }

    companion object {
        private const val TAG = "RemoteProcessHolder"
    }
}
