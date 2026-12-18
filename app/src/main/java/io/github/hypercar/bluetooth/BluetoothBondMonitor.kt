package io.github.hypercar.bluetooth

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Android 12–17 蓝牙配对生命周期与适配器状态观测策略（纯 Kotlin，可单测）。
 *
 * 严格约束：
 * - 仅用字符串常量与受控反射兼容 Android 16/17（SDK 36/37）新增广播和字段，不要求抬升 compileSdk；
 * - **严禁读取或记录任何配对验证码（EXTRA_PAIRING_KEY）、PIN 或链路密钥**。
 */
internal object BluetoothBondEventPolicy {
    const val ACTION_KEY_MISSING = "android.bluetooth.device.action.KEY_MISSING"
    const val ACTION_ENCRYPTION_CHANGE = "android.bluetooth.device.action.ENCRYPTION_CHANGE"
    const val EXTRA_BOND_LOSS_REASON = "android.bluetooth.device.extra.BOND_LOSS_REASON"
    const val EXTRA_PAIRING_CONTEXT = "android.bluetooth.device.extra.PAIRING_CONTEXT"
    const val EXTRA_ENCRYPTION_STATUS = "android.bluetooth.device.extra.ENCRYPTION_STATUS"
    const val EXTRA_ENCRYPTION_ENABLED = "android.bluetooth.device.extra.ENCRYPTION_ENABLED"
    const val EXTRA_TRANSPORT = "android.bluetooth.device.extra.TRANSPORT"

    /** 收到 KEY_MISSING / PAIRING_REQUEST 后暂停自动 SDP 刷新的保护窗口。 */
    const val PAIRING_HOLD_MS = 30_000L
    /** BOND_BONDING 兜底上限：即使系统丢失终态广播也不会永久阻塞自动 SDP 刷新。 */
    const val BONDING_MAX_HOLD_MS = 120_000L

    fun shouldLogDeviceEvent(
        address: String?,
        targetCarMac: String?,
        isPairedCar: Boolean,
        hasCurrentSession: Boolean,
    ): Boolean {
        if (address.isNullOrBlank()) return false
        if (!targetCarMac.isNullOrBlank()) return targetCarMac.equals(address, ignoreCase = true)
        return isPairedCar || hasCurrentSession
    }

    fun isPairingHoldActive(
        bondingActive: Boolean,
        lastPairingEventAtElapsedMs: Long,
        nowElapsedMs: Long,
        holdMs: Long = PAIRING_HOLD_MS,
    ): Boolean {
        if (bondingActive) return true
        if (lastPairingEventAtElapsedMs <= 0L) return false
        if (nowElapsedMs < lastPairingEventAtElapsedMs) return true
        return nowElapsedMs - lastPairingEventAtElapsedMs < holdMs
    }

    fun formatBondState(state: Int): String = when (state) {
        BluetoothDevice.BOND_NONE -> "NONE"
        BluetoothDevice.BOND_BONDING -> "BONDING"
        BluetoothDevice.BOND_BONDED -> "BONDED"
        else -> "UNKNOWN($state)"
    }

    fun formatAdapterState(state: Int): String = when (state) {
        BluetoothAdapter.STATE_OFF -> "OFF"
        BluetoothAdapter.STATE_TURNING_ON -> "TURNING_ON"
        BluetoothAdapter.STATE_ON -> "ON"
        BluetoothAdapter.STATE_TURNING_OFF -> "TURNING_OFF"
        else -> "UNKNOWN($state)"
    }

    fun formatScanMode(mode: Int): String = when (mode) {
        BluetoothAdapter.SCAN_MODE_NONE -> "NONE(20)"
        BluetoothAdapter.SCAN_MODE_CONNECTABLE -> "CONNECTABLE(21)"
        BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE -> "DISCOVERABLE(23)"
        else -> "UNKNOWN($mode)"
    }

    fun formatPairingVariant(variant: Int): String = when (variant) {
        BluetoothDevice.PAIRING_VARIANT_PIN -> "PIN"
        BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION -> "PASSKEY_CONFIRM"
        else -> "VARIANT($variant)"
    }

    fun formatTransport(transport: Int): String = when (transport) {
        BluetoothDevice.TRANSPORT_AUTO -> "AUTO"
        BluetoothDevice.TRANSPORT_BREDR -> "BREDR"
        BluetoothDevice.TRANSPORT_LE -> "LE"
        else -> "UNKNOWN($transport)"
    }

    /** 追踪目标车机的配对进行态与密钥丢失时间，供 SDP 自动刷新避让。 */
    class PairingHoldTracker(
        private val holdMs: Long = PAIRING_HOLD_MS,
        private val bondingMaxHoldMs: Long = BONDING_MAX_HOLD_MS,
    ) {
        private val bondingStartedAt = mutableMapOf<String, Long>()
        private val lastEventAt = mutableMapOf<String, Long>()

        private fun norm(peer: String): String = peer.trim().uppercase(Locale.US)

        private fun isBondingActive(startedAt: Long?, nowElapsedMs: Long): Boolean {
            if (startedAt == null) return false
            // 若并发调用携带了早于新事件开始时间的旧时间戳，保守视为仍在保护期且绝不误删新记录。
            if (nowElapsedMs < startedAt) return true
            return nowElapsedMs - startedAt < bondingMaxHoldMs
        }

        @Synchronized
        fun isTracked(peer: String): Boolean {
            val key = norm(peer)
            return key.isNotEmpty() && (key in bondingStartedAt || key in lastEventAt)
        }

        @Synchronized
        fun bondingEntriesSnapshot(): Map<String, Long> = bondingStartedAt.toMap()

        /** 在不持锁查询系统蓝牙状态后回写：仅当开始时间与快照一致且已非 BOND_BONDING 时清理，防 ABA 误删新配对。 */
        @Synchronized
        fun applyLiveBondState(peer: String, expectedStartedAt: Long, liveState: Int, nowElapsedMs: Long) {
            val key = norm(peer)
            if (key.isEmpty() || bondingStartedAt[key] != expectedStartedAt) return
            if (liveState != BluetoothDevice.BOND_BONDING) {
                onBondState(key, liveState, nowElapsedMs)
            }
        }

        @Synchronized
        fun onBondState(peer: String, newState: Int, nowElapsedMs: Long) {
            val key = norm(peer)
            if (key.isEmpty()) return
            when (newState) {
                BluetoothDevice.BOND_BONDING -> {
                    bondingStartedAt[key] = nowElapsedMs
                    lastEventAt[key] = nowElapsedMs
                }
                BluetoothDevice.BOND_BONDED -> {
                    bondingStartedAt.remove(key)
                    lastEventAt.remove(key)
                }
                BluetoothDevice.BOND_NONE -> {
                    bondingStartedAt.remove(key)
                }
            }
        }

        @Synchronized
        fun onKeyMissingOrPairingRequest(peer: String, nowElapsedMs: Long) {
            val key = norm(peer)
            if (key.isEmpty()) return
            lastEventAt[key] = nowElapsedMs
        }

        @Synchronized
        fun isHolding(targetPeer: String?, nowElapsedMs: Long): Boolean {
            if (!targetPeer.isNullOrBlank()) {
                val key = norm(targetPeer)
                val bondingActive = isBondingActive(bondingStartedAt[key], nowElapsedMs)
                if (!bondingActive && key in bondingStartedAt) bondingStartedAt.remove(key)
                return isPairingHoldActive(
                    bondingActive = bondingActive,
                    lastPairingEventAtElapsedMs = lastEventAt[key] ?: 0L,
                    nowElapsedMs = nowElapsedMs,
                    holdMs = holdMs,
                )
            }
            val expired = bondingStartedAt.entries.filterNot { (_, at) -> isBondingActive(at, nowElapsedMs) }.map { it.key }
            expired.forEach { bondingStartedAt.remove(it) }
            if (bondingStartedAt.isNotEmpty()) return true
            return lastEventAt.values.any { at ->
                isPairingHoldActive(false, at, nowElapsedMs, holdMs)
            }
        }

        @Synchronized
        fun clear() {
            bondingStartedAt.clear()
            lastEventAt.clear()
        }
    }
}

/**
 * 系统蓝牙配对与适配器状态监听器（独立于普通出站线程，在 BMW ID8.5 被动监听模式下同样生效）。
 */
internal class BluetoothBondMonitor(
    private val shouldTrackDevice: (String) -> Boolean,
    private val log: (String) -> Unit,
    private val onTargetBondRestored: (String) -> Unit,
    private val onBluetoothNotOn: (String) -> Unit,
    private val onDiscoverabilityEnded: (String) -> Unit,
) {
    val pairingHold = BluetoothBondEventPolicy.PairingHoldTracker()

    @Volatile private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            val now = SystemClock.elapsedRealtime()
            when (action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val prev = intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, BluetoothAdapter.ERROR)
                    val curr = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    log("BT-ADAPTER: state=${BluetoothBondEventPolicy.formatAdapterState(prev)}" +
                        "->${BluetoothBondEventPolicy.formatAdapterState(curr)}")
                    if (curr != BluetoothAdapter.STATE_ON) {
                        pairingHold.clear()
                        onBluetoothNotOn("蓝牙状态=${BluetoothBondEventPolicy.formatAdapterState(curr)}")
                    }
                }
                BluetoothAdapter.ACTION_SCAN_MODE_CHANGED -> {
                    val prev = intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_SCAN_MODE, -1)
                    val curr = intent.getIntExtra(BluetoothAdapter.EXTRA_SCAN_MODE, -1)
                    if (prev != curr) {
                        log("BT-ADAPTER: scanMode=${BluetoothBondEventPolicy.formatScanMode(prev)}" +
                            "->${BluetoothBondEventPolicy.formatScanMode(curr)}")
                    }
                    if (prev == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE &&
                        curr != BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
                        onDiscoverabilityEnded("系统扫描模式退出可发现(${BluetoothBondEventPolicy.formatScanMode(curr)})")
                    }
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device = extractDevice(intent) ?: return
                    val addr = safeAddress(device) ?: return
                    val prev = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
                    val curr = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                    val tracked = shouldTrackDevice(addr)
                    // 目标切换后若旧设备收到配对终态，独立于日志过滤先清理保护状态，防止永久残留。
                    if (!tracked) {
                        if ((curr == BluetoothDevice.BOND_BONDED || curr == BluetoothDevice.BOND_NONE) &&
                            pairingHold.isTracked(addr)) {
                            pairingHold.onBondState(addr, curr, now)
                        }
                        return
                    }
                    val lossReason = readIntExtraOrNull(intent, BluetoothBondEventPolicy.EXTRA_BOND_LOSS_REASON)
                    val keyMissingCount = readKeyMissingCount(device)
                    pairingHold.onBondState(addr, curr, now)
                    log(
                        "BT-BOND: peer=$addr ${BluetoothBondEventPolicy.formatBondState(prev)}" +
                            "->${BluetoothBondEventPolicy.formatBondState(curr)}" +
                            (lossReason?.let { " lossReason=$it" } ?: "") +
                            (keyMissingCount?.let { " keyMissingCount=$it" } ?: ""),
                    )
                    if (curr == BluetoothDevice.BOND_BONDED && prev != BluetoothDevice.BOND_BONDED) {
                        onTargetBondRestored(addr)
                    }
                }
                BluetoothBondEventPolicy.ACTION_KEY_MISSING -> {
                    val device = extractDevice(intent) ?: return
                    val addr = safeAddress(device) ?: return
                    if (!shouldTrackDevice(addr)) return
                    val lossReason = readIntExtraOrNull(intent, BluetoothBondEventPolicy.EXTRA_BOND_LOSS_REASON)
                    val keyMissingCount = readKeyMissingCount(device)
                    pairingHold.onKeyMissingOrPairingRequest(addr, now)
                    log(
                        "BT-BOND: KEY_MISSING peer=$addr" +
                            (lossReason?.let { " lossReason=$it" } ?: "") +
                            (keyMissingCount?.let { " keyMissingCount=$it" } ?: "") +
                            "（蓝牙密钥缺失，暂停自动 SDP 刷新 30s，请留意系统通知栏重配对确认）",
                    )
                }
                BluetoothDevice.ACTION_PAIRING_REQUEST -> {
                    val device = extractDevice(intent) ?: return
                    val addr = safeAddress(device) ?: return
                    if (!shouldTrackDevice(addr)) return
                    val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, BluetoothDevice.ERROR)
                    val pairingContext = readIntExtraOrNull(intent, BluetoothBondEventPolicy.EXTRA_PAIRING_CONTEXT)
                    pairingHold.onKeyMissingOrPairingRequest(addr, now)
                    log(
                        "BT-BOND: PAIRING_REQUEST peer=$addr variant=${BluetoothBondEventPolicy.formatPairingVariant(variant)}" +
                            (pairingContext?.let { " context=$it" } ?: "") +
                            "（不记录验证码与密钥）",
                    )
                }
                BluetoothBondEventPolicy.ACTION_ENCRYPTION_CHANGE -> {
                    val device = extractDevice(intent) ?: return
                    val addr = safeAddress(device) ?: return
                    if (!shouldTrackDevice(addr)) return
                    val status = readIntExtraOrNull(intent, BluetoothBondEventPolicy.EXTRA_ENCRYPTION_STATUS)
                    val enabled = if (intent.hasExtra(BluetoothBondEventPolicy.EXTRA_ENCRYPTION_ENABLED)) {
                        intent.getBooleanExtra(BluetoothBondEventPolicy.EXTRA_ENCRYPTION_ENABLED, false)
                    } else null
                    val transport = readIntExtraOrNull(intent, BluetoothBondEventPolicy.EXTRA_TRANSPORT)
                    log(
                        "BT-BOND: ENCRYPTION_CHANGE peer=$addr" +
                            (enabled?.let { " enabled=$it" } ?: "") +
                            (status?.let { " status=$it" } ?: "") +
                            (transport?.let { " transport=${BluetoothBondEventPolicy.formatTransport(it)}" } ?: ""),
                    )
                }
            }
        }
    }

    @Synchronized
    fun register(context: Context) {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            if (Build.VERSION.SDK_INT >= 36) {
                addAction(BluetoothBondEventPolicy.ACTION_KEY_MISSING)
                addAction(BluetoothBondEventPolicy.ACTION_ENCRYPTION_CHANGE)
            }
        }
        runCatching {
            ContextCompat.registerReceiver(context.applicationContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            registered = true
        }.onFailure { err ->
            log("BT-BOND: 注册配对生命周期监听失败：${err.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun extractDevice(intent: Intent): BluetoothDevice? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }.getOrNull()

    private fun safeAddress(device: BluetoothDevice): String? =
        runCatching { device.address }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun readIntExtraOrNull(intent: Intent, key: String): Int? =
        if (intent.hasExtra(key)) intent.getIntExtra(key, -1) else null

    private fun readKeyMissingCount(device: BluetoothDevice): Int? {
        if (Build.VERSION.SDK_INT < 36) return null
        return runCatching {
            val method = device.javaClass.getMethod("getKeyMissingCount")
            (method.invoke(device) as? Number)?.toInt()
        }.getOrNull()
    }
}
