package io.github.cockpit.shizuku

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** 当前生效的 UID 2000 Shell 代理来源。 */
enum class ShellBrokerKind {
    /** 无可用特权代理。 */
    None,

    /** Cockpit 内置无线调试自拉起的 UID 2000 守护进程。 */
    BuiltIn,
}

/**
 * 纯逻辑状态机与仲裁器（支持本地 JVM 单元测试）：
 * - 在同一把锁内维护 BuiltIn 身份、PID、版本号，并为每次计算分配单调递增 `version`；
 * - 搭配 [MonotonicSnapshotPublisher] 丢弃乱序迟到的旧快照，彻底杜绝并发线程把新状态覆写成旧状态。
 */
internal class BrokerArbitrator<B : Any>(
    private val isAlive: (B) -> Boolean,
) {
    internal data class Snapshot<B : Any>(
        val version: Long,
        val kind: ShellBrokerKind,
        val binder: B?,
        val builtInPid: Int?,
        val builtInVersionCode: Int?,
        val changed: Boolean,
    )

    private val lock = Any()
    private val versionCounter = AtomicLong(0L)
    private var builtIn: B? = null
    private var builtInPid: Int? = null
    private var builtInVersionCode: Int? = null
    private var publishedKind: ShellBrokerKind = ShellBrokerKind.None
    private var publishedBinder: B? = null

    fun setBuiltIn(broker: B, pid: Int?, versionCode: Int?): Snapshot<B> = synchronized(lock) {
        builtIn = broker
        builtInPid = pid
        builtInVersionCode = versionCode
        recomputeLocked()
    }

    fun onBuiltInDied(broker: B): Snapshot<B> = synchronized(lock) {
        if (builtIn === broker) {
            builtIn = null
            builtInPid = null
            builtInVersionCode = null
        }
        recomputeLocked()
    }

    fun currentBuiltIn(): B? = synchronized(lock) {
        val current = builtIn ?: return null
        if (isAlive(current)) current else null
    }

    fun resolve(): Snapshot<B> = synchronized(lock) {
        recomputeLocked()
    }

    private fun recomputeLocked(): Snapshot<B> {
        val currentBuiltIn = builtIn
        if (currentBuiltIn != null && !isAlive(currentBuiltIn)) {
            builtIn = null
            builtInPid = null
            builtInVersionCode = null
        }
        val (nextKind, nextBinder) = if (builtIn != null) {
            ShellBrokerKind.BuiltIn to builtIn
        } else {
            ShellBrokerKind.None to null
        }
        val changed = (nextKind != publishedKind) || (nextBinder !== publishedBinder)
        publishedKind = nextKind
        publishedBinder = nextBinder
        return Snapshot(
            version = versionCounter.incrementAndGet(),
            kind = nextKind,
            binder = nextBinder,
            builtInPid = if (nextKind == ShellBrokerKind.BuiltIn) builtInPid else null,
            builtInVersionCode = if (nextKind == ShellBrokerKind.BuiltIn) builtInVersionCode else null,
            changed = changed,
        )
    }
}

/**
 * 纯逻辑单调快照发布器（支持本地 JVM 单元测试）：
 * 串行发布快照并丢弃版本号落后于已发布版本的迟到快照。
 */
internal class MonotonicSnapshotPublisher<B : Any>(
    private val onCommit: (BrokerArbitrator.Snapshot<B>) -> Unit,
) {
    private val lock = Any()
    private var lastVersion = 0L
    private var lastKind: ShellBrokerKind = ShellBrokerKind.None
    private var lastBinder: B? = null

    /**
     * 若快照版本严格递增则提交；返回值表示「是否提交成功」与「相较上一次实际提交的代理身份是否变化」。
     * 即使高版本只读快照先提交，也不再丢失代理切换通知。
     */
    fun publish(snapshot: BrokerArbitrator.Snapshot<B>): Pair<Boolean, Boolean> = synchronized(lock) {
        if (snapshot.version <= lastVersion) return false to false
        val identityChanged = snapshot.kind != lastKind || snapshot.binder !== lastBinder
        lastVersion = snapshot.version
        lastKind = snapshot.kind
        lastBinder = snapshot.binder
        onCommit(snapshot)
        true to identityChanged
    }
}

/**
 * 内置 Shell Binder 中枢：
 * - 统一管理内置无线调试启动的 [io.github.cockpit.shizuku.server.CockpitShellServer] 活体代理；
 * - 通过 [MonotonicSnapshotPublisher] 保证所有公开 StateFlow 严格按版本单调递增发布；
 * - 仅在新 Binder 成功注册 `linkToDeath` 后才替换旧实例并返回活体 `clientDeathToken`，失败返回 `null`。
 */
object ShellBrokerHub {
    private const val TAG = "ShellBrokerHub"

    internal const val EXTRA_BINDER = "cockpit.internal_shell.BINDER"
    internal const val EXTRA_CLIENT_TOKEN = "cockpit.internal_shell.CLIENT_TOKEN"
    internal const val EXTRA_PID = "cockpit.internal_shell.PID"
    internal const val EXTRA_VERSION_CODE = "cockpit.internal_shell.VERSION_CODE"
    internal const val EXTRA_IPC_PROTOCOL_VERSION = "cockpit.internal_shell.IPC_PROTOCOL_VERSION"
    internal const val EXTRA_USER_SERVICE_TAG = "cockpit.internal_shell.USER_SERVICE_TAG"
    internal const val EXTRA_USER_SERVICE_TOKEN = "cockpit.internal_shell.USER_SERVICE_TOKEN"

    /** 自有 AIDL（ICockpitShellService）协议代次：拒绝未携带或旧版 Shizuku 协议的残留守护进程交付。 */
    internal const val IPC_PROTOCOL_VERSION = 2

    internal fun isCompatibleProtocolVersion(protocolVersion: Int): Boolean =
        protocolVersion == IPC_PROTOCOL_VERSION

    internal const val USER_SERVICE_ARG_COMPONENT = "cockpit.user_service.component"
    internal const val USER_SERVICE_ARG_TAG = "cockpit.user_service.tag"
    internal const val USER_SERVICE_ARG_VERSION_CODE = "cockpit.user_service.version_code"
    internal const val USER_SERVICE_ARG_PROCESS_NAME = "cockpit.user_service.process_name"
    internal const val USER_SERVICE_ARG_DAEMON = "cockpit.user_service.daemon"
    internal const val USER_SERVICE_ARG_DEBUGGABLE = "cockpit.user_service.debuggable"
    internal const val USER_SERVICE_ARG_REMOVE = "cockpit.user_service.remove"

    private val deathLock = Any()
    private val arbitrator = BrokerArbitrator<IBinder>(
        isAlive = { it.isBinderAlive },
    )
    private var builtInDeath: Pair<IBinder, IBinder.DeathRecipient>? = null
    private val clientDeathToken: IBinder = Binder()

    private val _activeKind = MutableStateFlow(ShellBrokerKind.None)
    val activeKind: StateFlow<ShellBrokerKind> = _activeKind.asStateFlow()

    private val _builtInPid = MutableStateFlow<Int?>(null)
    val builtInPid: StateFlow<Int?> = _builtInPid.asStateFlow()

    private val _builtInVersionCode = MutableStateFlow<Int?>(null)
    val builtInVersionCode: StateFlow<Int?> = _builtInVersionCode.asStateFlow()

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val builtInWaiters = CopyOnWriteArrayList<CompletableDeferred<IBinder>>()

    private val publisher = MonotonicSnapshotPublisher<IBinder> { snap ->
        _activeKind.value = snap.kind
        _builtInPid.value = snap.builtInPid
        _builtInVersionCode.value = snap.builtInVersionCode
    }

    fun addChangeListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun activeBinder(): IBinder? {
        val snap = arbitrator.resolve()
        applySnapshot(snap)
        return snap.binder
    }

    fun isBuiltInActive(): Boolean = arbitrator.resolve().also(::applySnapshot).kind == ShellBrokerKind.BuiltIn

    fun syncState() {
        val snap = arbitrator.resolve()
        applySnapshot(snap)
    }

    /**
     * 由 [InternalShellProvider] 在收到 UID 2000 守护进程的 deliverBinder 回调时调用。
     * 先完成新 Binder 的存活与 `linkToDeath` 注册，再解除旧监听并接管；任何失败均返回 `null` 拒绝交付。
     */
    internal fun onBuiltInBinderReceived(
        binder: IBinder,
        pid: Int,
        versionCode: Int,
        protocolVersion: Int = 0,
    ): IBinder? {
        if (!isCompatibleProtocolVersion(protocolVersion)) {
            Log.w(TAG, "deliverBinder rejected: incompatible ipc protocol=$protocolVersion expected=$IPC_PROTOCOL_VERSION pid=$pid ver=$versionCode")
            return null
        }
        if (!binder.isBinderAlive) {
            Log.w(TAG, "deliverBinder rejected: incoming binder already dead pid=$pid")
            return null
        }
        val snap = synchronized(deathLock) {
            val recipient = IBinder.DeathRecipient {
                Log.w(TAG, "内置 UID 2000 Shell 守护进程已断开 pid=$pid")
                val deathSnap = synchronized(deathLock) {
                    if (builtInDeath?.first === binder) builtInDeath = null
                    arbitrator.onBuiltInDied(binder)
                }
                applySnapshot(deathSnap)
            }
            try {
                binder.linkToDeath(recipient, 0)
            } catch (e: Throwable) {
                Log.w(TAG, "deliverBinder rejected: linkToDeath failed pid=$pid err=${e.javaClass.simpleName}")
                return null
            }
            if (!binder.isBinderAlive) {
                runCatching { binder.unlinkToDeath(recipient, 0) }
                Log.w(TAG, "deliverBinder rejected: binder died during linkToDeath pid=$pid")
                return null
            }
            val oldDeath = builtInDeath
            builtInDeath = binder to recipient
            oldDeath?.let { (old, oldRecipient) ->
                if (old !== binder) runCatching { old.unlinkToDeath(oldRecipient, 0) }
            }
            arbitrator.setBuiltIn(binder, pid.takeIf { it > 0 }, versionCode.takeIf { it > 0 })
        }
        Log.i(TAG, "已接管内置 UID 2000 Shell 代理 pid=$pid ver=$versionCode")
        applySnapshot(snap)
        builtInWaiters.forEach { it.complete(binder) }
        builtInWaiters.clear()
        return clientDeathToken
    }

    internal fun onUserServiceAttached(token: String, tag: String, serviceBinder: IBinder, versionCode: Int): Boolean {
        val broker = arbitrator.currentBuiltIn() ?: run {
            Log.w(TAG, "attachUserService rejected: no live built-in broker tag=$tag")
            return false
        }
        return runCatching {
            val bundle = Bundle().apply {
                putString(EXTRA_USER_SERVICE_TOKEN, token)
                putString(EXTRA_USER_SERVICE_TAG, tag)
                putInt(EXTRA_VERSION_CODE, versionCode)
            }
            ICockpitShellService.Stub.asInterface(broker).attachUserService(serviceBinder, bundle)
            true
        }.onFailure {
            Log.w(TAG, "attachUserService failed tag=$tag err=${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

    suspend fun awaitBuiltInBinder(timeoutMs: Long = 8_000L): IBinder? {
        arbitrator.currentBuiltIn()?.let { return it }
        val deferred = CompletableDeferred<IBinder>()
        builtInWaiters.add(deferred)
        arbitrator.currentBuiltIn()?.let {
            builtInWaiters.remove(deferred)
            return it
        }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            builtInWaiters.remove(deferred)
        }
    }

    fun stopBuiltInServer(): Boolean {
        val broker = arbitrator.currentBuiltIn() ?: run {
            Log.w(TAG, "stopBuiltInServer: no active built-in broker")
            return false
        }
        return runCatching {
            ICockpitShellService.Stub.asInterface(broker).exit()
            Log.i(TAG, "stopBuiltInServer: exit sent pid=${_builtInPid.value}")
            true
        }.onFailure {
            Log.w(TAG, "stopBuiltInServer failed err=${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

    private fun applySnapshot(snap: BrokerArbitrator.Snapshot<IBinder>) {
        val (applied, identityChanged) = publisher.publish(snap)
        if (applied && identityChanged) {
            Log.i(TAG, "broker switched version=${snap.version} kind=${snap.kind} pid=${snap.builtInPid}")
            notifyListeners()
        }
    }

    private fun notifyListeners() {
        for (listener in listeners) {
            runCatching { listener() }
        }
    }
}
