package io.github.cockpit.shizuku.server

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.github.cockpit.BuildConfig
import io.github.cockpit.shizuku.ICockpitRemoteProcess
import io.github.cockpit.shizuku.ICockpitShellService
import io.github.cockpit.shizuku.ICockpitUserServiceConnection
import io.github.cockpit.shizuku.InternalShellProvider
import io.github.cockpit.shizuku.ShellBrokerHub
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * 纯逻辑代际子服务表（支持本地 JVM 单元测试）：
 * - 每轮派生分配单调递增 `generation` 并记录实际子进程句柄 [P]；
 * - 注册新连接时先确定 `generation` 再绑定死亡监听（无未初始化对象竞争）；
 * - 新代际替换已死 Binder 时显式返回需解绑的旧死亡监听并重绑新代际监听；
 * - `attach` 阶段发生任何拒绝/死亡监听失败时原子清理整条 pending 记录并返回待通知/解绑连接。
 */
internal class UserServiceRegistry<B : Any, C : Any, D : Any, P : Any>(
    private val isAlive: (B) -> Boolean,
    private val connectionKey: (C) -> Any,
) {
    internal class Entry<B : Any, C : Any, D : Any, P : Any>(
        val tag: String,
        val generation: Long,
        val versionCode: Int,
        val componentClass: String,
        val processName: String,
    ) {
        val connections = LinkedHashMap<Any, Pair<C, D?>>()
        var binder: B? = null
        var pendingToken: String? = null
        var starting: Boolean = false
        var serviceDeath: D? = null
        var spawnedProcess: P? = null
    }

    internal data class AddOutcome<B : Any, C : Any, D : Any, P : Any>(
        val entry: Entry<B, C, D, P>,
        val existingBinder: B?,
        val spawnToken: String?,
        val staleBinderToDestroy: B?,
        val staleProcessToDestroy: P?,
        val replacedConnections: List<Pair<C, D?>>,
        val carriedConnectionsToRebind: List<Pair<C, D?>>,
        val staleServiceDeath: Pair<B, D>?,
    )

    internal sealed class AttachResult<C : Any, D : Any, P : Any> {
        data class Attached<C : Any, D : Any, P : Any>(
            val tag: String,
            val generation: Long,
            val connectionsToNotify: List<C>,
        ) : AttachResult<C, D, P>()

        data class Rejected<C : Any, D : Any, P : Any>(
            val reason: String,
            val droppedConnections: List<Pair<C, D?>>,
            val processToDestroy: P?,
        ) : AttachResult<C, D, P>()
    }

    internal data class RemoveOutcome<B : Any, D : Any, P : Any>(
        val unlinkedConnDeath: D?,
        val destroyedBinder: B?,
        val destroyedProcess: P?,
        val removedServiceDeath: Pair<B, D>?,
        val removedConnDeaths: List<Pair<Any, D>>,
    )

    internal data class CleanupAllOutcome<B : Any, P : Any>(
        val bindersToDestroy: List<B>,
        val processesToDestroy: List<P>,
    )

    private val lock = Any()
    private val nextGen = AtomicLong(1L)
    private val records = LinkedHashMap<String, Entry<B, C, D, P>>()
    private val pendingTokens = HashMap<String, Entry<B, C, D, P>>()

    fun add(
        tag: String,
        versionCode: Int,
        componentClass: String,
        processName: String,
        conn: C,
        tokenFactory: () -> String = { UUID.randomUUID().toString() },
    ): AddOutcome<B, C, D, P> = synchronized(lock) {
        val key = connectionKey(conn)
        val current = records[tag]
        if (current != null && current.versionCode == versionCode) {
            val live = current.binder?.takeIf(isAlive)
            if (live != null) {
                val prev = current.connections.put(key, conn to null)
                val staleConnDeath = prev?.second?.let { listOf(prev.first to it) }.orEmpty()
                return AddOutcome(current, live, null, null, null, staleConnDeath, emptyList(), null)
            }
            if (current.starting && current.pendingToken != null) {
                val prev = current.connections.put(key, conn to null)
                val staleConnDeath = prev?.second?.let { listOf(prev.first to it) }.orEmpty()
                return AddOutcome(current, null, null, null, null, staleConnDeath, emptyList(), null)
            }
            // 旧 Binder 已死但死亡回调尚未执行：创建新代际，并将旧连接迁移到新代际以便重新注册死亡监听。
            val staleDeath = current.binder?.let { b -> current.serviceDeath?.let { b to it } }
            val staleProc = current.spawnedProcess
            val carried = current.connections.values.filter { connectionKey(it.first) != key }
            val sameKeyPrev = current.connections[key]?.second?.let { listOf(conn to it) }.orEmpty()
            current.pendingToken?.let { pendingTokens.remove(it) }
            current.connections.clear()

            val fresh = Entry<B, C, D, P>(tag, nextGen.getAndIncrement(), versionCode, componentClass, processName)
            for ((oldConn, _) in carried) {
                fresh.connections[connectionKey(oldConn)] = oldConn to null
            }
            fresh.connections[key] = conn to null
            fresh.starting = true
            val token = tokenFactory()
            fresh.pendingToken = token
            records[tag] = fresh
            pendingTokens[token] = fresh
            return AddOutcome(fresh, null, token, null, staleProc, sameKeyPrev, carried, staleDeath)
        }

        val staleBinder = current?.binder?.takeIf(isAlive)
        val staleProc = current?.spawnedProcess
        val staleDeath = current?.binder?.let { b -> current.serviceDeath?.let { b to it } }
        val replaced = current?.connections?.values?.toList().orEmpty()
        current?.pendingToken?.let { pendingTokens.remove(it) }
        current?.connections?.clear()

        val fresh = Entry<B, C, D, P>(tag, nextGen.getAndIncrement(), versionCode, componentClass, processName)
        fresh.connections[key] = conn to null
        fresh.starting = true
        val token = tokenFactory()
        fresh.pendingToken = token
        records[tag] = fresh
        pendingTokens[token] = fresh
        AddOutcome(fresh, null, token, staleBinder, staleProc, replaced, emptyList(), staleDeath)
    }

    /** 在确定代际后再保存连接的死亡监听；若该代际已过期返回 `false` 以便调用方立即 unlink。 */
    fun setConnectionDeath(tag: String, generation: Long, conn: C, death: D): Boolean = synchronized(lock) {
        val current = records[tag] ?: return false
        if (current.generation != generation) return false
        val key = connectionKey(conn)
        if (!current.connections.containsKey(key)) return false
        current.connections[key] = conn to death
        true
    }

    /** 注册本代际派生的真实 OS 子进程句柄；若代际已失效则返回 `false` 让调用方立即强杀该进程。 */
    fun registerSpawnedProcess(tag: String, generation: Long, process: P): Boolean = synchronized(lock) {
        val current = records[tag] ?: return false
        if (current.generation != generation) return false
        current.spawnedProcess = process
        true
    }

    fun attach(token: String, binder: B, registerDeath: (Entry<B, C, D, P>) -> D?): AttachResult<C, D, P> = synchronized(lock) {
        val matched = pendingTokens.remove(token)
            ?: return AttachResult.Rejected("unknown or expired token", emptyList(), null)
        if (records[matched.tag] !== matched) {
            return AttachResult.Rejected("stale generation for tag=${matched.tag}", emptyList(), matched.spawnedProcess)
        }
        if (!isAlive(binder)) {
            records.remove(matched.tag)
            matched.starting = false
            matched.pendingToken = null
            val dropped = matched.connections.values.toList()
            matched.connections.clear()
            return AttachResult.Rejected("binder already dead tag=${matched.tag}", dropped, matched.spawnedProcess)
        }
        val death = registerDeath(matched)
            ?: run {
                records.remove(matched.tag)
                matched.starting = false
                matched.pendingToken = null
                val dropped = matched.connections.values.toList()
                matched.connections.clear()
                return AttachResult.Rejected("linkToDeath failed tag=${matched.tag}", dropped, matched.spawnedProcess)
            }
        matched.starting = false
        matched.pendingToken = null
        matched.binder = binder
        matched.serviceDeath = death
        val notify = matched.connections.values.map { it.first }
        AttachResult.Attached(matched.tag, matched.generation, notify)
    }

    fun onServiceDied(tag: String, generation: Long, binder: B): Pair<List<Pair<C, D?>>, P?> = synchronized(lock) {
        val current = records[tag] ?: return emptyList<Pair<C, D?>>() to null
        if (current.generation != generation || current.binder !== binder) return emptyList<Pair<C, D?>>() to null
        records.remove(tag)
        current.pendingToken?.let { pendingTokens.remove(it) }
        val dropped = current.connections.values.toList()
        val proc = current.spawnedProcess
        current.connections.clear()
        current.binder = null
        current.spawnedProcess = null
        current.starting = false
        dropped to proc
    }

    fun onPendingFailedOrTimedOut(token: String): Triple<Long, List<Pair<C, D?>>, P?>? = synchronized(lock) {
        val matched = pendingTokens.remove(token) ?: return null
        if (records[matched.tag] !== matched || matched.binder != null) return null
        records.remove(matched.tag)
        matched.starting = false
        matched.pendingToken = null
        val dropped = matched.connections.values.toList()
        val proc = matched.spawnedProcess
        matched.connections.clear()
        matched.spawnedProcess = null
        Triple(matched.generation, dropped, proc)
    }

    fun onConnectionDied(tag: String, generation: Long, conn: C) {
        synchronized(lock) {
            val current = records[tag] ?: return
            if (current.generation != generation) return
            current.connections.remove(connectionKey(conn))
        }
    }

    fun remove(tag: String, conn: C?, removeService: Boolean): RemoveOutcome<B, D, P> = synchronized(lock) {
        val record = records[tag] ?: return RemoveOutcome(null, null, null, null, emptyList())
        val unlinked = conn?.let { record.connections.remove(connectionKey(it))?.second }
        if (!removeService) {
            return RemoveOutcome(unlinked, null, null, null, emptyList())
        }
        records.remove(tag)
        record.pendingToken?.let { pendingTokens.remove(it) }
        val toDestroy = record.binder?.takeIf(isAlive)
        val procToDestroy = record.spawnedProcess
        val svcDeath = record.binder?.let { b -> record.serviceDeath?.let { b to it } }
        val connDeaths = record.connections.entries.mapNotNull { (k, pair) -> pair.second?.let { k to it } }
        record.connections.clear()
        record.binder = null
        record.spawnedProcess = null
        RemoveOutcome(unlinked, toDestroy, procToDestroy, svcDeath, connDeaths)
    }

    fun clearAllAndCollect(): CleanupAllOutcome<B, P> = synchronized(lock) {
        val binders = records.values.mapNotNull { it.binder?.takeIf(isAlive) }
        val procs = records.values.mapNotNull { it.spawnedProcess }
        records.clear()
        pendingTokens.clear()
        CleanupAllOutcome(binders, procs)
    }
}

/**
 * 纯逻辑客户端重连守望状态机（支持 JVM 单元测试）：
 * 保证在退出前同锁复查，消除「重连成功与再次死亡竞争」导致的永久漏监听窗口。
 */
internal class ReattachWatcherGate {
    private val lock = Any()
    private var active = false
    private var needsWatch = false

    fun requestWatch(): Boolean = synchronized(lock) {
        needsWatch = true
        if (active) false else {
            active = true
            true
        }
    }

    fun markAttached() = synchronized(lock) {
        needsWatch = false
    }

    fun tryFinish(clientStillDead: Boolean, shuttingDown: Boolean): Boolean = synchronized(lock) {
        if (!shuttingDown && (needsWatch || clientStillDead)) {
            needsWatch = false
            false
        } else {
            active = false
            needsWatch = false
            true
        }
    }

    fun isActive(): Boolean = synchronized(lock) { active }

    fun releaseOnAbort() = synchronized(lock) {
        active = false
    }
}

/**
 * 宿主身份核验四态结果（支持 JVM 单元测试）：
 * - [SameApk]：包名、UID、用户与 APK 路径均完全一致；
 * - [UpgradedApk]：包名、UID、用户完全一致（Android 包管理器已保证同签名证书），仅 APK 路径因覆盖升级变化；
 * - [Missing]：包查询返回空（卸载或覆盖安装瞬间切换窗口）；
 * - [Invalid]：跨用户 UID 不一致、非固定包名或非法参数，必须立即 fail-closed 退出。
 */
internal sealed class HostIdentityCheck {
    data class SameApk(val identity: VerifiedAppIdentity) : HostIdentityCheck()
    data class UpgradedApk(val identity: VerifiedAppIdentity) : HostIdentityCheck()
    data object Missing : HostIdentityCheck()
    data object Invalid : HostIdentityCheck()
}

/**
 * 宿主身份核验逻辑（支持 JVM 单元测试）：
 * 拒绝任何跨用户 UID 不一致、非固定宿主包名或缺失参数的请求，并精确区分同 APK 与同签名覆盖升级。
 */
internal object ServerIdentityVerifier {
    const val FIXED_PACKAGE: String = BuildConfig.APPLICATION_ID

    fun classify(
        requestedUid: Int,
        resolved: VerifiedAppIdentity?,
        expectedApkPath: String,
    ): HostIdentityCheck {
        if (requestedUid < 0 || expectedApkPath.isBlank()) return HostIdentityCheck.Invalid
        if (resolved == null) return HostIdentityCheck.Missing
        if (resolved.packageName != FIXED_PACKAGE) return HostIdentityCheck.Invalid
        if (resolved.uid != requestedUid) return HostIdentityCheck.Invalid
        if (resolved.userId != requestedUid / 100_000) return HostIdentityCheck.Invalid
        if (resolved.sourceDir.isBlank()) return HostIdentityCheck.Invalid
        return if (resolved.sourceDir == expectedApkPath) {
            HostIdentityCheck.SameApk(resolved)
        } else {
            HostIdentityCheck.UpgradedApk(resolved)
        }
    }

    fun verify(
        requestedUid: Int,
        resolved: VerifiedAppIdentity?,
        expectedApkPath: String,
    ): VerifiedAppIdentity? =
        (classify(requestedUid, resolved, expectedApkPath) as? HostIdentityCheck.SameApk)?.identity
}

/**
 * 覆盖安装替换目录瞬间的缺失宽限计数器（支持 JVM 单元测试）：
 * 连续缺失达到阈值才判定宿主已卸载并退出，避免包管理器原子切换瞬间误杀守护进程。
 */
internal class MissingIdentityGrace(private val maxConsecutiveMissing: Int = 4) {
    private var consecutiveMissing = 0

    fun onMissing(): Boolean {
        consecutiveMissing += 1
        return consecutiveMissing >= maxConsecutiveMissing
    }

    fun reset() {
        consecutiveMissing = 0
    }
}

/**
 * 严格 fail-closed 按用户文件锁单例（支持 JVM 单元测试）：
 * 无法打开锁文件或无法独占锁时一律抛出 [IOException] 并关闭已打开句柄，绝不允许降级为无锁多实例。
 */
internal class SingletonFileLock private constructor(
    private val raf: RandomAccessFile,
    private val fileLock: FileLock,
) : Closeable {
    override fun close() {
        runCatching { fileLock.release() }
        runCatching { raf.close() }
    }

    companion object {
        @Throws(IOException::class)
        fun acquire(
            lockFile: File,
            pidFile: File,
            myPid: Int,
            terminatePrevious: (oldPid: Int) -> Unit,
            sleepMs: (Long) -> Unit = { Thread.sleep(it) },
            nowMs: () -> Long = { System.currentTimeMillis() },
            waitLimitMs: Long = 1_500L,
        ): SingletonFileLock {
            val raf = RandomAccessFile(lockFile, "rw")
            var acquired: FileLock? = null
            try {
                acquired = runCatching { raf.channel.tryLock() }.getOrNull()
                if (acquired == null) {
                    val oldPid = runCatching { pidFile.readText().trim().toIntOrNull() }.getOrNull()
                    if (oldPid != null && oldPid > 1 && oldPid != myPid) {
                        runCatching { terminatePrevious(oldPid) }
                    }
                    val deadline = nowMs() + waitLimitMs
                    while (acquired == null && nowMs() < deadline) {
                        sleepMs(100L)
                        acquired = runCatching { raf.channel.tryLock() }.getOrNull()
                    }
                }
                if (acquired == null) {
                    throw IOException("Singleton file lock already held: ${lockFile.absolutePath}")
                }
                runCatching { pidFile.writeText(myPid.toString()) }
                return SingletonFileLock(raf, acquired)
            } catch (t: Throwable) {
                runCatching { acquired?.release() }
                runCatching { raf.close() }
                if (t is IOException) throw t
                throw IOException("Failed to acquire singleton lock: ${t.message}", t)
            }
        }
    }
}

/**
 * Cockpit 内置自托管 UID 2000 守护进程（通过无线调试 `app_process` 拉起）。
 *
 * 安全与稳定性设计：
 * 1. 宿主包名硬编码为 [BuildConfig.APPLICATION_ID]，启动必须传入完整 `--uid` 与非空 `--apk`，
 *    按目标 `userId` 经系统 `IPackageManager` 核验真实身份，后续持续核对宿主身份：
 *    卸载或 UID/包名异常时立即清理并退出，同包同 UID 覆盖升级时原地热接力至新版 APK；
 * 2. 所有 Binder 事务严格限制仅允许 `targetUid` 与 `UID 2000/0`；
 * 3. [SingletonFileLock] 强 fail-closed 保证按用户原子单例；
 * 4. [UserServiceRegistry] 代际隔离并持有真实子进程句柄，超时/替换/卸载/退出均强制回收；
 * 5. [ActiveProcessRegistry] 在客户端死亡时同步暂停准入并回收全部在途命令，[ReattachWatcherGate] 守望冷启动。
 */
class CockpitShellServer private constructor(
    private val targetUid: Int,
    private val verifiedApkPath: String,
    private val serverVersionCode: Int,
    private val systemContext: Context?,
    private val singletonLock: SingletonFileLock,
) : ICockpitShellService.Stub() {

    private val targetPackage: String = ServerIdentityVerifier.FIXED_PACKAGE
    private val userId: Int = targetUid / 100_000
    private val authority: String = targetPackage + InternalShellProvider.AUTHORITY_SUFFIX
    private val mainHandler = Handler(Looper.getMainLooper())

    private val clientLock = Any()
    @Volatile
    private var clientToken: IBinder? = null
    private var clientDeathRecipient: IBinder.DeathRecipient? = null
    private val reattachGate = ReattachWatcherGate()

    @Volatile
    private var shuttingDown = false
    private val terminalStarted = AtomicBoolean(false)

    private val activeProcesses = ActiveProcessRegistry<RemoteProcessHolder> { it.destroy() }

    private val registry = UserServiceRegistry<IBinder, ICockpitUserServiceConnection, IBinder.DeathRecipient, java.lang.Process>(
        isAlive = { it.isBinderAlive },
        connectionKey = { it.asBinder() },
    )

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION) {
            val callingUid = Binder.getCallingUid()
            if (callingUid != targetUid && callingUid != Process.myUid() && callingUid != Process.ROOT_UID) {
                Log.w(TAG, "onTransact rejected callingUid=$callingUid expectedUid=$targetUid userId=$userId")
                throw SecurityException("Caller uid=$callingUid is not authorized")
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    override fun getVersion(): Int = 14

    override fun getUid(): Int = Process.myUid()

    override fun checkPermission(permission: String?): Int {
        if (permission.isNullOrBlank()) return PackageManager.PERMISSION_DENIED
        return runCatching {
            val pm = systemContext?.packageManager ?: return PackageManager.PERMISSION_DENIED
            pm.checkPermission(permission, "com.android.shell")
        }.getOrDefault(PackageManager.PERMISSION_DENIED)
    }

    override fun newProcess(cmd: Array<String>?, env: Array<String>?, dir: String?): ICockpitRemoteProcess {
        val startedAt = SystemClock.elapsedRealtime()
        val argv = cmd?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("cmd is empty")
        val prog = argv[0]
        val proc = try {
            val pb = ProcessBuilder(*argv)
            if (!dir.isNullOrBlank()) pb.directory(File(dir))
            if (!env.isNullOrEmpty()) {
                val map = pb.environment()
                for (entry in env) {
                    val eq = entry.indexOf('=')
                    if (eq > 0) map[entry.substring(0, eq)] = entry.substring(eq + 1)
                }
            }
            pb.start()
        } catch (t: Throwable) {
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            Log.w(TAG, "newProcess failed prog=$prog userId=$userId elapsedMs=$elapsed err=${t.javaClass.simpleName}")
            throw t
        }
        lateinit var holder: RemoteProcessHolder
        holder = RemoteProcessHolder(proc) {
            activeProcesses.unregister(holder)
        }
        if (!activeProcesses.register(holder)) {
            holder.destroy()
            Log.w(TAG, "newProcess rejected prog=$prog reason=client_inactive_or_stopping userId=$userId")
            throw IllegalStateException("CockpitShellServer is not accepting processes")
        }
        holder.startReaper()
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        Log.d(TAG, "newProcess ok prog=$prog active=${activeProcesses.count()} userId=$userId elapsedMs=$elapsed")
        return holder
    }

    override fun addUserService(conn: ICockpitUserServiceConnection?, options: Bundle?): Int {
        val startedAt = SystemClock.elapsedRealtime()
        if (conn == null || options == null) {
            Log.w(TAG, "addUserService rejected reason=null_args userId=$userId")
            return -1
        }
        options.classLoader = ComponentName::class.java.classLoader
        @Suppress("DEPRECATION")
        val component = options.getParcelable<ComponentName>(ShellBrokerHub.USER_SERVICE_ARG_COMPONENT)
            ?: run {
                Log.w(TAG, "addUserService rejected reason=missing_component userId=$userId")
                return -1
            }
        if (component.packageName != targetPackage) {
            Log.w(TAG, "addUserService rejected reason=pkg_mismatch pkg=${component.packageName} userId=$userId")
            throw SecurityException("Component package mismatch: ${component.packageName}")
        }
        val tag = options.getString(ShellBrokerHub.USER_SERVICE_ARG_TAG)?.takeIf { it.isNotBlank() }
            ?: component.className
        val requestedVer = options.getInt(ShellBrokerHub.USER_SERVICE_ARG_VERSION_CODE, 0)
        val processName = options.getString(ShellBrokerHub.USER_SERVICE_ARG_PROCESS_NAME)?.takeIf { it.isNotBlank() }
            ?: "spike"

        val outcome = registry.add(
            tag = tag,
            versionCode = requestedVer,
            componentClass = component.className,
            processName = processName,
            conn = conn,
        )
        val gen = outcome.entry.generation

        // 在确定 generation 后绑定连接死亡监听，彻底消除未初始化对象竞态。
        registerConnDeathForGeneration(tag, gen, conn)
        for ((carriedConn, oldDeath) in outcome.carriedConnectionsToRebind) {
            oldDeath?.let { runCatching { carriedConn.asBinder().unlinkToDeath(it, 0) } }
            registerConnDeathForGeneration(tag, gen, carriedConn)
        }

        outcome.staleServiceDeath?.let { (b, d) -> runCatching { b.unlinkToDeath(d, 0) } }
        for ((oldConn, oldDeath) in outcome.replacedConnections) {
            oldDeath?.let { d -> runCatching { oldConn.asBinder().unlinkToDeath(d, 0) } }
            if (oldConn.asBinder() != conn.asBinder()) {
                runCatching { oldConn.died() }.onFailure {
                    Log.w(TAG, "addUserService notify replaced conn failed tag=$tag err=${it.javaClass.simpleName}")
                }
            }
        }
        outcome.staleBinderToDestroy?.let { destroyRemoteUserService(it) }
        outcome.staleProcessToDestroy?.let { destroyChildProcess(it, "replaced") }

        val elapsed = SystemClock.elapsedRealtime() - startedAt
        outcome.existingBinder?.let { live ->
            Log.i(TAG, "addUserService reuse tag=$tag gen=$gen userId=$userId elapsedMs=$elapsed")
            runCatching { conn.connected(live) }.onFailure {
                Log.w(TAG, "addUserService reuse callback failed tag=$tag err=${it.javaClass.simpleName}")
            }
            return 0
        }

        val token = outcome.spawnToken
        if (token != null) {
            Log.i(TAG, "addUserService spawn tag=$tag gen=$gen userId=$userId elapsedMs=$elapsed")
            spawnChildUserService(outcome.entry, token)
        } else {
            Log.i(TAG, "addUserService join_pending tag=$tag gen=$gen userId=$userId elapsedMs=$elapsed")
        }
        return 0
    }

    private fun registerConnDeathForGeneration(tag: String, generation: Long, conn: ICockpitUserServiceConnection) {
        val cbBinder = conn.asBinder()
        val death = IBinder.DeathRecipient {
            registry.onConnectionDied(tag, generation, conn)
        }
        val linked = runCatching {
            cbBinder.linkToDeath(death, 0)
            true
        }.getOrDefault(false)
        if (!linked) {
            registry.onConnectionDied(tag, generation, conn)
            return
        }
        if (!registry.setConnectionDeath(tag, generation, conn, death)) {
            runCatching { cbBinder.unlinkToDeath(death, 0) }
        }
    }

    override fun removeUserService(conn: ICockpitUserServiceConnection?, options: Bundle?): Int {
        val startedAt = SystemClock.elapsedRealtime()
        if (options == null) {
            Log.w(TAG, "removeUserService rejected reason=null_options userId=$userId")
            return -1
        }
        options.classLoader = ComponentName::class.java.classLoader
        @Suppress("DEPRECATION")
        val component = options.getParcelable<ComponentName>(ShellBrokerHub.USER_SERVICE_ARG_COMPONENT)
        val tag = options.getString(ShellBrokerHub.USER_SERVICE_ARG_TAG)?.takeIf { it.isNotBlank() }
            ?: component?.className ?: run {
                Log.w(TAG, "removeUserService rejected reason=missing_tag userId=$userId")
                return -1
            }
        val removeService = options.getBoolean(ShellBrokerHub.USER_SERVICE_ARG_REMOVE, true)
        val result = registry.remove(tag, conn, removeService)
        result.unlinkedConnDeath?.let { d -> conn?.let { runCatching { it.asBinder().unlinkToDeath(d, 0) } } }
        result.removedServiceDeath?.let { (b, d) -> runCatching { b.unlinkToDeath(d, 0) } }
        for ((binderKey, d) in result.removedConnDeaths) {
            (binderKey as? IBinder)?.let { runCatching { it.unlinkToDeath(d, 0) } }
        }
        result.destroyedBinder?.let { destroyRemoteUserService(it) }
        result.destroyedProcess?.let { destroyChildProcess(it, "removed") }
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        Log.i(TAG, "removeUserService ok tag=$tag remove=$removeService destroyed=${result.destroyedBinder != null} procKilled=${result.destroyedProcess != null} userId=$userId elapsedMs=$elapsed")
        return 0
    }

    override fun attachUserService(binder: IBinder?, options: Bundle?) {
        val startedAt = SystemClock.elapsedRealtime()
        if (binder == null || options == null) {
            Log.w(TAG, "attachUserService rejected reason=null_args userId=$userId")
            throw IllegalStateException("attachUserService rejected: missing binder or options")
        }
        val token = options.getString(ShellBrokerHub.EXTRA_USER_SERVICE_TOKEN) ?: run {
            Log.w(TAG, "attachUserService rejected reason=missing_token userId=$userId")
            throw IllegalStateException("attachUserService rejected: missing token")
        }

        val attachResult = registry.attach(token, binder) { entry ->
            val death = IBinder.DeathRecipient {
                val (dropped, proc) = registry.onServiceDied(entry.tag, entry.generation, binder)
                proc?.let { destroyChildProcess(it, "service_died") }
                if (dropped.isNotEmpty()) {
                    Log.w(TAG, "UserService died tag=${entry.tag} gen=${entry.generation} listeners=${dropped.size}")
                    for ((c, d) in dropped) {
                        d?.let { runCatching { c.asBinder().unlinkToDeath(it, 0) } }
                        runCatching { c.died() }
                    }
                }
            }
            runCatching {
                binder.linkToDeath(death, 0)
                death
            }.getOrNull()
        }

        when (attachResult) {
            is UserServiceRegistry.AttachResult.Rejected -> {
                for ((c, d) in attachResult.droppedConnections) {
                    d?.let { runCatching { c.asBinder().unlinkToDeath(it, 0) } }
                    runCatching { c.died() }
                }
                attachResult.processToDestroy?.let { destroyChildProcess(it, "attach_rejected") }
                Log.w(TAG, "attachUserService rejected reason=${attachResult.reason} dropped=${attachResult.droppedConnections.size}")
                throw IllegalStateException("attachUserService rejected: ${attachResult.reason}")
            }

            is UserServiceRegistry.AttachResult.Attached -> {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                Log.i(TAG, "attachUserService ok tag=${attachResult.tag} gen=${attachResult.generation} listeners=${attachResult.connectionsToNotify.size} elapsedMs=$elapsed")
                for (c in attachResult.connectionsToNotify) {
                    runCatching { c.connected(binder) }.onFailure {
                        Log.w(TAG, "attachUserService callback failed tag=${attachResult.tag} err=${it.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    override fun checkSelfPermission(): Boolean = Binder.getCallingUid() == targetUid

    override fun exit() {
        Log.i(TAG, "exit received pid=${Process.myPid()} userId=$userId")
        shutdownAndExit("rpc_exit", 0)
    }

    private fun shutdownAndExit(reason: String, code: Int) {
        if (!terminalStarted.compareAndSet(false, true)) return
        shuttingDown = true
        cleanupOwnedResources(reason)
        runCatching { singletonLock.close() }
        mainHandler.postDelayed({ exitProcess(code) }, 120L)
    }

    private fun cleanupOwnedResources(reason: String) {
        val reaped = activeProcesses.closeAndDestroyAll()
        val cleanup = registry.clearAllAndCollect()
        for (b in cleanup.bindersToDestroy) destroyRemoteUserService(b)
        for (p in cleanup.processesToDestroy) destroyChildProcess(p, reason)
        Log.i(TAG, "cleanup reason=$reason reapedProcs=$reaped destroyedServices=${cleanup.bindersToDestroy.size} killedChildren=${cleanup.processesToDestroy.size}")
    }

    /**
     * 覆盖安装原地热接力：
     * 1. 单次防重入并先回收旧命令与旧子服务；
     * 2. 先释放单例文件锁，再以当前 UID 2000 派生新版 APK 的守护进程（消除锁争抢）；
     * 3. 限时等待外层 shell 后台化返回后退出旧进程，由新守护进程自动向新版宿主投递 Binder。
     */
    private fun handoffToUpgradedApk(upgraded: VerifiedAppIdentity, stage: String) {
        if (!terminalStarted.compareAndSet(false, true)) return
        shuttingDown = true
        val reason = "upgrade_handoff_$stage"
        Log.i(TAG, "detected in-place APK upgrade stage=$stage userId=$userId targetUid=$targetUid oldApk=$verifiedApkPath newApk=${upgraded.sourceDir}")
        cleanupOwnedResources(reason)
        runCatching { singletonLock.close() }
        val shellCmd = buildReexecShellCommand(appUid = targetUid, newApkPath = upgraded.sourceDir)
        runCatching {
            val proc = ProcessBuilder("/system/bin/sh", "-c", shellCmd)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(REEXEC_WRAPPER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!finished) {
                Log.w(TAG, "reexec wrapper timed out stage=$stage userId=$userId")
                proc.destroyForcibly()
            } else {
                val out = runCatching { proc.inputStream.bufferedReader().readText().trim().take(160) }.getOrDefault("")
                Log.i(TAG, "reexec wrapper exited code=${proc.exitValue()} stage=$stage userId=$userId out=$out")
            }
        }.onFailure {
            Log.e(TAG, "reexec into upgraded APK failed stage=$stage userId=$userId err=${it.javaClass.simpleName}: ${it.message}")
        }
        mainHandler.postDelayed({ exitProcess(0) }, 120L)
    }

    private fun destroyRemoteUserService(serviceBinder: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            val descriptor = serviceBinder.interfaceDescriptor ?: "io.github.cockpit.spike.ISpikeShell"
            data.writeInterfaceToken(descriptor)
            serviceBinder.transact(IBinder.LAST_CALL_TRANSACTION - 100, data, reply, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            Log.d(TAG, "destroyRemoteUserService transact err=${t.javaClass.simpleName}")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun destroyChildProcess(proc: java.lang.Process, reason: String) {
        runCatching {
            if (proc.isAlive) {
                proc.destroy()
                proc.destroyForcibly()
                Log.i(TAG, "destroyed child user service process reason=$reason")
            }
        }.onFailure {
            Log.w(TAG, "destroyChildProcess failed reason=$reason err=${it.javaClass.simpleName}")
        }
    }

    private fun verifyHostIdentityOrHandle(stage: String, allowMissingGrace: Boolean): VerifiedAppIdentity? {
        return when (
            val check = ServerIdentityVerifier.classify(
                requestedUid = targetUid,
                resolved = BinderDeliveryCompat.resolveAppIdentity(targetPackage, userId),
                expectedApkPath = verifiedApkPath,
            )
        ) {
            is HostIdentityCheck.SameApk -> check.identity
            is HostIdentityCheck.UpgradedApk -> {
                handoffToUpgradedApk(check.identity, stage)
                null
            }
            HostIdentityCheck.Missing -> {
                if (!allowMissingGrace) {
                    Log.w(TAG, "host package missing stage=$stage userId=$userId targetUid=$targetUid, shutting down")
                    shutdownAndExit("identity_missing_$stage", 0)
                }
                null
            }
            HostIdentityCheck.Invalid -> {
                Log.w(TAG, "host identity invalid stage=$stage userId=$userId targetUid=$targetUid, shutting down")
                shutdownAndExit("identity_invalid_$stage", 0)
                null
            }
        }
    }

    private fun spawnChildUserService(
        entry: UserServiceRegistry.Entry<IBinder, ICockpitUserServiceConnection, IBinder.DeathRecipient, java.lang.Process>,
        token: String,
    ) {
        val verified = verifyHostIdentityOrHandle("spawn", allowMissingGrace = false) ?: run {
            failPendingSpawn(token, "identity_mismatch")
            return
        }

        val apkPath = verified.sourceDir
        val libPath = verified.buildNativeLibraryPath()
        val niceName = "cockpit_${entry.processName}"
        val cmd = ArrayList<String>().apply {
            add("/system/bin/app_process")
            if (libPath.isNotBlank()) add("-Djava.library.path=$libPath")
            add("/system/bin")
            add("--nice-name=$niceName")
            add(CockpitUserServiceMain::class.java.name)
            add("--class=${entry.componentClass}")
            add("--tag=${entry.tag}")
            add("--token=$token")
            add("--uid=$targetUid")
            add("--ver=${entry.versionCode}")
        }

        mainHandler.postDelayed({
            failPendingSpawn(token, "spawn_timeout")
        }, USER_SERVICE_SPAWN_TIMEOUT_MS)

        Thread({
            try {
                val pb = ProcessBuilder(cmd)
                pb.environment()["CLASSPATH"] = apkPath
                pb.redirectErrorStream(true)
                val proc = pb.start()
                if (!registry.registerSpawnedProcess(entry.tag, entry.generation, proc)) {
                    destroyChildProcess(proc, "stale_generation_after_start")
                    return@Thread
                }
                Log.i(TAG, "spawned child user service tag=${entry.tag} gen=${entry.generation} niceName=$niceName libPath=$libPath")
                runCatching {
                    proc.inputStream.bufferedReader().use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            Log.d(TAG, "[us:${entry.tag}] $line")
                        }
                    }
                }
                val code = proc.waitFor()
                Log.i(TAG, "child user service exited tag=${entry.tag} gen=${entry.generation} exit=$code")
                failPendingSpawn(token, "child_exited_$code")
            } catch (t: Throwable) {
                Log.e(TAG, "spawnChildUserService error tag=${entry.tag} gen=${entry.generation} err=${t.javaClass.simpleName}: ${t.message}")
                failPendingSpawn(token, "spawn_exception")
            }
        }, "cockpit-us-spawn-${entry.tag}").apply {
            isDaemon = true
            start()
        }
    }

    private fun failPendingSpawn(token: String, reason: String) {
        val dropped = registry.onPendingFailedOrTimedOut(token) ?: return
        val (gen, conns, proc) = dropped
        proc?.let { destroyChildProcess(it, reason) }
        Log.w(TAG, "pending user service failed gen=$gen reason=$reason listeners=${conns.size}")
        for ((c, d) in conns) {
            d?.let { runCatching { c.asBinder().unlinkToDeath(it, 0) } }
            runCatching { c.died() }
        }
    }

    /**
     * 将本守护进程 Binder 投递到宿主主进程。
     * 仅当客户端实际接管代理并返回活体 `clientDeathToken` 且成功挂接 `DeathRecipient` 后才判定投递成功。
     */
    private fun deliverBinderToApp(): Boolean {
        if (shuttingDown) return false
        val startedAt = SystemClock.elapsedRealtime()
        verifyHostIdentityOrHandle("deliver", allowMissingGrace = true) ?: return false
        BinderDeliveryCompat.grantTempPowerWhitelist(targetPackage, userId)
        val extras = Bundle().apply {
            putBinder(ShellBrokerHub.EXTRA_BINDER, this@CockpitShellServer)
            putInt(ShellBrokerHub.EXTRA_PID, Process.myPid())
            putInt(ShellBrokerHub.EXTRA_VERSION_CODE, serverVersionCode)
            putInt(ShellBrokerHub.EXTRA_IPC_PROTOCOL_VERSION, ShellBrokerHub.IPC_PROTOCOL_VERSION)
        }
        val reply = runCatching {
            BinderDeliveryCompat.callProvider(
                authority = authority,
                userId = userId,
                method = InternalShellProvider.METHOD_DELIVER_BINDER,
                arg = null,
                extras = extras,
            )
        }.onFailure {
            Log.w(TAG, "deliverBinder failed userId=$userId err=${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull() ?: return false

        val token = reply.getBinder(ShellBrokerHub.EXTRA_CLIENT_TOKEN)
        if (token == null || !token.isBinderAlive) {
            Log.w(TAG, "deliverBinder rejected or incomplete: missing/dead clientToken userId=$userId")
            return false
        }
        if (!attachClientDeathWatcher(token)) {
            Log.w(TAG, "deliverBinder incomplete: linkToDeath failed userId=$userId")
            return false
        }
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        Log.i(TAG, "deliverBinder ok pid=${Process.myPid()} userId=$userId targetUid=$targetUid elapsedMs=$elapsed")
        return true
    }

    private fun attachClientDeathWatcher(token: IBinder): Boolean {
        synchronized(clientLock) {
            val death = IBinder.DeathRecipient {
                val reaped = activeProcesses.suspendAndDestroyAll()
                Log.i(TAG, "client died userId=$userId targetUid=$targetUid reapedProcs=$reaped")
                synchronized(clientLock) {
                    if (clientToken === token) {
                        clientToken = null
                        clientDeathRecipient = null
                    }
                }
                startReattachWatcher()
            }
            val linked = runCatching {
                token.linkToDeath(death, 0)
                true
            }.getOrDefault(false)
            if (!linked) return false
            clientDeathRecipient?.let { oldDeath ->
                clientToken?.let { oldToken -> runCatching { oldToken.unlinkToDeath(oldDeath, 0) } }
            }
            clientToken = token
            clientDeathRecipient = death
            reattachGate.markAttached()
            activeProcesses.resumeAccepting()
            return true
        }
    }

    private fun startReattachWatcher() {
        if (shuttingDown) return
        if (!reattachGate.requestWatch()) return
        Thread({
            var finishedCleanly = false
            val missingGrace = MissingIdentityGrace(REATTACH_MISSING_GRACE_TICKS)
            try {
                while (!shuttingDown) {
                    val alive = synchronized(clientLock) { clientToken?.isBinderAlive == true }
                    if (!alive) {
                        val verified = verifyHostIdentityOrHandle("reattach", allowMissingGrace = true)
                        if (shuttingDown) {
                            finishedCleanly = true
                            return@Thread
                        }
                        if (verified == null) {
                            if (missingGrace.onMissing()) {
                                Log.w(TAG, "host missing for $REATTACH_MISSING_GRACE_TICKS checks userId=$userId targetUid=$targetUid, shutting down")
                                shutdownAndExit("identity_missing_reattach", 0)
                                finishedCleanly = true
                                return@Thread
                            }
                        } else {
                            missingGrace.reset()
                            if (BinderDeliveryCompat.isAppProcessRunning(targetUid)) {
                                deliverBinderToApp()
                            }
                        }
                    } else {
                        missingGrace.reset()
                    }
                    if (shuttingDown) {
                        finishedCleanly = true
                        return@Thread
                    }
                    val stillDead = synchronized(clientLock) { clientToken?.isBinderAlive != true }
                    if (!stillDead) {
                        if (reattachGate.tryFinish(clientStillDead = false, shuttingDown = shuttingDown)) {
                            finishedCleanly = true
                            break
                        }
                        continue
                    }
                    Thread.sleep(REATTACH_POLL_MS)
                }
            } catch (_: InterruptedException) {
            } finally {
                if (!finishedCleanly) {
                    reattachGate.releaseOnAbort()
                    val stillDead = synchronized(clientLock) { clientToken?.isBinderAlive != true }
                    if (stillDead && !shuttingDown) startReattachWatcher()
                }
            }
        }, "cockpit-shell-reattach-u$userId").apply {
            isDaemon = true
            start()
        }
    }

    private fun startInitialDelivery() {
        Thread({
            for (attempt in 1..6) {
                if (shuttingDown) return@Thread
                if (deliverBinderToApp()) return@Thread
                Thread.sleep(250L * attempt)
            }
            startReattachWatcher()
        }, "cockpit-shell-deliver-u$userId").apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        private const val TAG = "CockpitShellServer"
        private const val REATTACH_POLL_MS = 500L
        private const val REATTACH_MISSING_GRACE_TICKS = 4
        private const val REEXEC_WRAPPER_TIMEOUT_MS = 2_000L
        private const val USER_SERVICE_SPAWN_TIMEOUT_MS = 15_000L

        internal fun posixShellQuote(arg: String): String = "'${arg.replace("'", "'\"'\"'")}'"

        internal fun buildReexecShellCommand(appUid: Int, newApkPath: String): String {
            val userId = appUid / 100_000
            val logFile = "/data/local/tmp/cockpit_shell_u$userId.log"
            val appProc = "CLASSPATH=${posixShellQuote(newApkPath)} /system/bin/app_process /system/bin " +
                "--nice-name=cockpit_shell ${CockpitShellServer::class.java.name} " +
                "--uid=$appUid --apk=${posixShellQuote(newApkPath)} --ver=0 " +
                ">${posixShellQuote(logFile)} 2>&1 </dev/null"
            return "if command -v setsid >/dev/null 2>&1; then " +
                "setsid sh -c ${posixShellQuote(appProc)} </dev/null >/dev/null 2>&1 & " +
                "else nohup sh -c ${posixShellQuote(appProc)} </dev/null >/dev/null 2>&1 & fi"
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val parsed = parseArgs(args)
            val requestedUid = parsed["--uid"]?.toIntOrNull()
            val expectedApk = parsed["--apk"]?.takeIf { it.isNotBlank() }
            val ver = parsed["--ver"]?.toIntOrNull()?.takeIf { it > 0 } ?: BuildConfig.VERSION_CODE

            if (requestedUid == null || requestedUid < 0 || expectedApk == null) {
                Log.e(TAG, "startup rejected: missing or invalid --uid/--apk")
                exitProcess(2)
            }
            val userId = requestedUid / 100_000

            try {
                @Suppress("DEPRECATION")
                Looper.prepareMainLooper()
                val systemContext = createSystemContext()
                val verified = ServerIdentityVerifier.verify(
                    requestedUid = requestedUid,
                    resolved = BinderDeliveryCompat.resolveAppIdentity(ServerIdentityVerifier.FIXED_PACKAGE, userId),
                    expectedApkPath = expectedApk,
                )
                if (verified == null) {
                    Log.e(TAG, "startup rejected: host verification failed userId=$userId requestedUid=$requestedUid")
                    exitProcess(4)
                }

                val lock = acquirePerUserSingletonOrFail(userId)
                val server = CockpitShellServer(
                    targetUid = verified.uid,
                    verifiedApkPath = verified.sourceDir,
                    serverVersionCode = ver,
                    systemContext = systemContext,
                    singletonLock = lock,
                )
                Log.i(TAG, "CockpitShellServer started pid=${Process.myPid()} uid=${Process.myUid()} targetUid=${verified.uid} userId=$userId ver=$ver")
                server.startInitialDelivery()
                Looper.loop()
            } catch (t: Throwable) {
                Log.e(TAG, "CockpitShellServer fatal startup error err=${t.javaClass.simpleName}: ${t.message}", t)
                exitProcess(5)
            }
        }

        private fun createSystemContext(): Context? = runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val thread = atClass.getMethod("systemMain").invoke(null)
            atClass.getMethod("getSystemContext").invoke(thread) as Context
        }.onFailure {
            Log.w(TAG, "ActivityThread.systemMain failed err=${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()

        @Throws(IOException::class)
        private fun acquirePerUserSingletonOrFail(userId: Int): SingletonFileLock {
            val lockPath = File("/data/local/tmp/cockpit_shell_u$userId.lock")
            val pidPath = File("/data/local/tmp/cockpit_shell_u$userId.pid")
            val myPid = Process.myPid()
            return SingletonFileLock.acquire(
                lockFile = lockPath,
                pidFile = pidPath,
                myPid = myPid,
                terminatePrevious = { oldPid ->
                    val cmdline = runCatching { File("/proc/$oldPid/cmdline").readText() }.getOrDefault("")
                    if ("cockpit_shell" in cmdline || "CockpitShellServer" in cmdline) {
                        Log.i(TAG, "stopping previous cockpit_shell pid=$oldPid userId=$userId")
                        runCatching { android.system.Os.kill(oldPid, android.system.OsConstants.SIGTERM) }
                        Thread.sleep(300L)
                        if (File("/proc/$oldPid").exists()) {
                            Process.killProcess(oldPid)
                        }
                    }
                },
            )
        }

        private fun parseArgs(args: Array<String>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (a in args) {
                val eq = a.indexOf('=')
                if (eq > 0) out[a.substring(0, eq)] = a.substring(eq + 1)
            }
            return out
        }
    }
}
