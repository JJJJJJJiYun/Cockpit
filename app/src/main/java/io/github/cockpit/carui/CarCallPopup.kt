package io.github.cockpit.carui

import android.content.Context
import io.github.cockpit.R
import io.github.cockpit.iap2.Iap2CallCommand
import io.github.cockpit.iap2.Iap2CallReport
import io.github.cockpit.iap2.Iap2CallState
import io.github.cockpit.iap2.Iap2InCallService
import kotlinx.coroutines.flow.combine

internal enum class CarCallAction(@androidx.annotation.StringRes val labelRes: Int, val color: Long) {
    ANSWER(R.string.car_answer, 0xFF17643C),
    END(R.string.car_end_call, 0xFFAB282E),
}

internal data class CarCallActionTicket(val popup: CarCallPopup, val epoch: Any, val receivedAtMillis: Long) {
    fun accepts(current: CarCallPopup?, currentEpoch: Any, nowMillis: Long): Boolean =
        current == popup && currentEpoch == epoch && nowMillis - receivedAtMillis in 0 until 1_000
}

internal data class CarCallPopup(
    val id: String?, val state: Iap2CallState, val number: String?, val notificationTime: Long? = null,
    val controlsAvailable: Boolean = true, val notificationActions: List<CarCallAction>? = null,
    val wechat: Boolean = false,
    val wechatCaller: String? = null,
    val wechatWindowReady: Boolean = false,
    val wechatInvite: Any? = null,
) {
    @get:androidx.annotation.StringRes
    val titleRes get() = if (wechat && wechatCaller != null) {
        if (state == Iap2CallState.RINGING) R.string.car_wechat_incoming else R.string.car_wechat_active
    } else when (state) {
        Iap2CallState.RINGING -> R.string.car_call_incoming
        Iap2CallState.ACTIVE -> R.string.car_call_active
        Iap2CallState.HELD -> R.string.car_call_held
        Iap2CallState.CONNECTING -> if (id == null) R.string.car_call_generic else R.string.car_call_outgoing
        else -> R.string.car_call_outgoing
    }
    val callerLabel get() = if (wechat) wechatCaller else number
    val fallbackLabelRes get() = if (wechat) R.string.car_wechat_call else R.string.car_number_hidden
    val canFindWechatButtons get() = wechat && state == Iap2CallState.RINGING && controlsAvailable &&
        !wechatCaller.isNullOrBlank() && notificationTime != null && id != null && notificationActions?.isEmpty() == true

    fun actionLabel(action: CarCallAction) = if (wechat && state == Iap2CallState.RINGING && action == CarCallAction.END)
        R.string.car_wechat_decline else action.labelRes

    val actions = when {
        canFindWechatButtons && wechatWindowReady -> listOf(CarCallAction.ANSWER, CarCallAction.END)
        !controlsAvailable -> emptyList()
        notificationActions != null -> notificationActions
        state == Iap2CallState.RINGING -> listOf(CarCallAction.ANSWER, CarCallAction.END)
        else -> listOf(CarCallAction.END)
    }

    fun command(action: CarCallAction): Iap2CallCommand? {
        if (wechat || id == null || notificationTime != null || action !in actions) return null
        return when (action) {
            CarCallAction.ANSWER -> Iap2CallCommand.Accept(id, endAndAccept = false)
            CarCallAction.END -> Iap2CallCommand.End(id)
        }
    }

    fun hidAction(usage: Int): CarCallAction? = when (usage) {
        0xb0020 -> when (state) {
            Iap2CallState.RINGING -> CarCallAction.ANSWER
            Iap2CallState.ACTIVE, Iap2CallState.SENDING, Iap2CallState.CONNECTING -> CarCallAction.END
            else -> null
        }
        0xb0026 -> CarCallAction.END
        else -> null
    }?.takeIf { it in actions && (!wechat || it == CarCallAction.ANSWER) }

    /**
     * Discrete iAP2 call command fallback for notification/local popups.
     * Accept never hangs up an active/connecting call, and any explicit (non-null) command ID must match.
     */
    fun fallbackAction(command: Iap2CallCommand): CarCallAction? {
        val targetId = when (command) {
            is Iap2CallCommand.Accept -> if (command.endAndAccept) return null else command.id
            is Iap2CallCommand.End -> command.id
            else -> return null
        }
        if (targetId != null && (targetId.isBlank() || id != targetId)) return null
        val action = when (command) {
            is Iap2CallCommand.Accept -> if (state == Iap2CallState.RINGING) CarCallAction.ANSWER else null
            is Iap2CallCommand.End -> CarCallAction.END
            else -> null
        }
        return action?.takeIf { it in actions && (!wechat || it == CarCallAction.ANSWER) }
    }

    fun dispatch(context: Context, action: CarCallAction, current: () -> Boolean): Boolean {
        if (action !in actions) return false
        val ticket = CarCallActionTicket(this, epoch(wechat), monotonicMillis())
        fun stillSelected() = current() && ticket.accepts(Companion.current(context), epoch(wechat), monotonicMillis())
        if (notificationTime != null) {
            return MusicNotificationListener.dispatchCall(this, action, ::stillSelected)
        }
        val command = command(action) ?: return false
        return Iap2InCallService.dispatch(context, command, ::stillSelected) == Iap2InCallService.DispatchOutcome.QUEUED
    }

    sealed interface CarWithFallbackDecision {
        data class Allowed(val usage: Int, val remainingMs: Long) : CarWithFallbackDecision
        data class Rejected(val reason: String) : CarWithFallbackDecision
    }

    companion object {
        private val callPublishLock = Any()
        // Seqlock counter: even = stable published state, odd = publication in progress.
        private val nativeCallSequence = java.util.concurrent.atomic.AtomicLong(2L)
        @Volatile private var lastCallChangedAtMs = 0L

        /** Same CLOCK_MONOTONIC timebase as Rust wifi_iap2 ingress timestamps (excludes deep sleep). */
        internal fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

        internal fun callSequence(): Long = nativeCallSequence.get()

        internal fun lastCallChangedAtMillis(): Long = lastCallChangedAtMs

        /** Atomically invalidate native prior epoch, update call state, then commit even epoch. */
        internal fun publishCallState(
            changedAtMillis: Long = monotonicMillis(),
            syncNativeEpoch: (Long) -> Unit = { seq ->
                runCatching { io.github.cockpit.core.RustCoreBridge.nativeSetPhoneCallEpoch(seq) }
            },
            update: () -> Unit,
        ) {
            synchronized(callPublishLock) {
                val writing = nativeCallSequence.incrementAndGet() // odd: writing
                // Immediately invalidate prior even epoch in Rust BEFORE mutating state or releasing lock.
                syncNativeEpoch(writing)
                try {
                    update()
                    lastCallChangedAtMs = maxOf(lastCallChangedAtMs, changedAtMillis)
                } finally {
                    val committed = nativeCallSequence.incrementAndGet() // even: committed
                    syncNativeEpoch(committed)
                }
            }
        }

        internal fun evaluateCarWithFallback(
            command: Iap2CallCommand,
            popup: CarCallPopup?,
            phoneState: Int?,
            startedAtMillis: Long,
            nowMillis: Long,
            lastCallChangedAtMillis: Long = 0L,
            cellularObserverReady: Boolean = true,
        ): CarWithFallbackDecision {
            val elapsed = nowMillis - startedAtMillis
            if (elapsed !in 0L until 1_000L) return CarWithFallbackDecision.Rejected("expired")
            val remainingMs = (1_000L - elapsed).coerceIn(1L, 1_000L)
            val (targetId, usage, isAccept) = when (command) {
                is Iap2CallCommand.Accept -> {
                    if (command.endAndAccept) return CarWithFallbackDecision.Rejected("end-and-accept-unsupported")
                    Triple(command.id, 0xb0020, true)
                }
                is Iap2CallCommand.End -> Triple(command.id, 0xb0026, false)
                else -> return CarWithFallbackDecision.Rejected("unsupported-command")
            }
            if (targetId != null && (targetId.isBlank() || popup?.id != targetId)) {
                return CarWithFallbackDecision.Rejected("id-unverified")
            }
            if (targetId == null && lastCallChangedAtMillis > 0L && startedAtMillis <= lastCallChangedAtMillis) {
                return CarWithFallbackDecision.Rejected("call-changed-after-ingress")
            }
            if (targetId == null && popup == null && !cellularObserverReady) {
                return CarWithFallbackDecision.Rejected("cellular-observer-not-ready")
            }
            if (isAccept) {
                if (popup != null && !popup.wechat && popup.state == Iap2CallState.RINGING &&
                    phoneState != null && phoneState != android.telephony.TelephonyManager.CALL_STATE_RINGING) {
                    return CarWithFallbackDecision.Rejected("ringing-conflicts-with-phone-state")
                }
                val ringingEvidence = (popup?.state == Iap2CallState.RINGING) ||
                    (popup == null && phoneState == android.telephony.TelephonyManager.CALL_STATE_RINGING)
                if (!ringingEvidence) return CarWithFallbackDecision.Rejected("no-ringing-evidence")
            } else {
                val activeEvidence = (popup != null) ||
                    phoneState == android.telephony.TelephonyManager.CALL_STATE_RINGING ||
                    phoneState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
                if (!activeEvidence) return CarWithFallbackDecision.Rejected("no-active-call-evidence")
            }
            return CarWithFallbackDecision.Allowed(usage, remainingMs)
        }
        internal fun epoch(includeWechat: Boolean = true): Any = Triple(
            Iap2InCallService.callEpoch(), MusicNotificationListener.callEpoch,
            CarCellularCall.epoch to if (includeWechat) WechatCalls.epoch else null,
        )
        fun updates(context: Context) =
            combine(Iap2InCallService.callReports, MusicNotificationListener.dialerCall,
                CarCellularCall.states(context), WechatCalls.popup) { reports, dialer, cellular, wechat ->
                select(context, reports, dialer?.popup, cellular) ?: wechat
            }

        fun current(context: Context): CarCallPopup? {
            val cellular = if (CarCellularCall.hasLiveCallState) CarCellularCall.liveCallState
                else CarCellularCall.states(context).value
            return select(context, Iap2InCallService.callReports.value,
                MusicNotificationListener.dialerCall.value?.popup, cellular) ?: WechatCalls.popup.value
        }

        private fun select(context: Context, reports: List<Iap2CallReport>?, dialer: CarCallPopup?,
            cellular: Iap2CallState?) =
            select(reports, dialer, !reports.isNullOrEmpty() && Iap2InCallService.access(context).canManage, cellular)

        fun select(reports: List<Iap2CallReport>?, dialer: CarCallPopup? = null, canManage: Boolean = true,
            cellular: Iap2CallState? = null): CarCallPopup? {
            if (!canManage && dialer != null) return dialer
            val identified = reports.orEmpty().filter { !it.id.isNullOrBlank() }
            val report = liveStates.firstNotNullOfOrNull { state -> identified.firstOrNull { it.state == state } }
            if (report != null) return CarCallPopup(report.id, report.state, report.number, controlsAvailable = canManage)
            return dialer ?: cellular?.takeIf { it in liveStates }?.let {
                CarCallPopup(null, it, null, controlsAvailable = false)
            }
        }

        private val liveStates = listOf(Iap2CallState.RINGING, Iap2CallState.ACTIVE,
            Iap2CallState.SENDING, Iap2CallState.CONNECTING, Iap2CallState.HELD)
    }
}
