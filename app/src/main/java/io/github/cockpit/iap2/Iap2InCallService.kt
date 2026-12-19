package io.github.cockpit.iap2

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.PhoneAccount
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Telecom binds this non-UI service when Android permits the companion to access its calls. */
class Iap2InCallService : InCallService() {
    private data class Entry(val id: String, val callback: Call.Callback, var observedDetails: Call.Details?)
    private val entries = linkedMapOf<Call, Entry>()
    @Volatile private var dtmfCallScope = Iap2DtmfCallScope(millis())
    private val dtmf by lazy {
        Iap2DtmfPlayer(handler::postDelayed, handler::removeCallbacks, Call::playDtmfTone, Call::stopDtmfTone)
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)?.also {
        active?.takeIf { it !== this }?.dtmf?.clear()
        val now = millis()
        io.github.cockpit.carui.CarCallPopup.publishCallState(changedAtMillis = now) {
            active = this
            dtmfCallScope = Iap2DtmfCallScope(now)
            reports.value = null
        }
        confirmedIdleAt = null
    }

    override fun onUnbind(intent: Intent): Boolean {
        clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clear()
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        if (call in entries) return
        val callback = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) = publish(callChanged = true)
            override fun onDetailsChanged(call: Call, details: Call.Details) {
                entries[call]?.takeIf { it.callback === this }?.observedDetails = details
                publish()
            }
            override fun onParentChanged(call: Call, parent: Call?) = publish()
            override fun onChildrenChanged(call: Call, children: MutableList<Call>) = publish()
        }
        entries[call] = Entry(UUID.randomUUID().toString(), callback, call.details)
        call.registerCallback(callback, handler)
        publish(callChanged = true)
    }

    override fun onSilenceRinger() {
        if (active === this) {
            silenced.value = entries.mapNotNull { (call, entry) ->
                entry.id.takeIf { call.stateOf() == Iap2CallState.RINGING }
            }.toSet()
        }
    }

    override fun onCallRemoved(call: Call) {
        val removed = entries.remove(call)
        removed?.let { call.unregisterCallback(it.callback) }
        if (entries.isEmpty() && active === this) confirmedIdleAt = millis()
        publish(callChanged = removed != null)
    }

    private fun clear() {
        val now = millis()
        io.github.cockpit.carui.CarCallPopup.publishCallState(changedAtMillis = now) {
            dtmfCallScope = Iap2DtmfCallScope(now)
            if (active === this) {
                active = null
                reports.value = null
            }
        }
        dtmf.clear()
        entries.forEach { (call, entry) -> call.unregisterCallback(entry.callback) }
        entries.clear()
    }

    private fun publish(callChanged: Boolean = false) {
        val now = millis()
        val isActive = active === this
        val next = if (isActive) {
            if (entries.isNotEmpty()) confirmedIdleAt = null
            entries.mapNotNull { (call, entry) -> call.report(entry.id) }
                .takeIf { it.size == entries.size }
        } else null
        if (callChanged || (isActive && reports.value != next)) {
            io.github.cockpit.carui.CarCallPopup.publishCallState(changedAtMillis = now) {
                if (callChanged) dtmfCallScope = Iap2DtmfCallScope(now)
                if (active === this) reports.value = next
            }
        }
        dtmf.discardInvalid()
    }

    private fun Call.report(id: String): Iap2CallReport? {
        val state = stateOf() ?: return null
        val detail = details ?: return null
        return Iap2CallReport(
            state, id,
            detail.handle?.takeIf { detail.handlePresentation == TelecomManager.PRESENTATION_ALLOWED && it.scheme == "tel" }
                ?.schemeSpecificPart.clean(),
            detail.callerDisplayName?.takeIf { detail.callerDisplayNamePresentation == TelecomManager.PRESENTATION_ALLOWED }
                .clean(),
            if (Build.VERSION.SDK_INT >= 29) when (detail.callDirection) {
                Call.Details.DIRECTION_INCOMING -> 1
                Call.Details.DIRECTION_OUTGOING -> 2
                else -> null
            } else null,
            service = 1.takeIf { detail.accountHandle?.let { handle ->
                runCatching {
                    getSystemService(TelecomManager::class.java)?.getPhoneAccount(handle)
                        ?.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
                }.getOrNull()
            } == true },
            conference = parent != null || detail.hasProperty(Call.Details.PROPERTY_CONFERENCE),
            startedSeconds = detail.connectTimeMillis.takeIf { it > 0 }?.div(1000),
            canHold = detail.can(Call.Details.CAPABILITY_HOLD),
        )
    }

    @Suppress("DEPRECATION")
    private fun Call.stateOf(): Iap2CallState? = when (state) {
        Call.STATE_NEW, Call.STATE_SELECT_PHONE_ACCOUNT, Call.STATE_DIALING -> Iap2CallState.SENDING
        Call.STATE_CONNECTING -> Iap2CallState.CONNECTING
        Call.STATE_RINGING -> Iap2CallState.RINGING
        Call.STATE_ACTIVE -> Iap2CallState.ACTIVE
        Call.STATE_HOLDING -> Iap2CallState.HELD
        Call.STATE_DISCONNECTING -> Iap2CallState.DISCONNECTING
        Call.STATE_DISCONNECTED -> Iap2CallState.DISCONNECTED
        else -> null
    }

    private fun playDtmf(command: Iap2CallCommand.Dtmf, expectedId: String, current: () -> Boolean) {
        fun target(): Call? {
            val calls = entries.keys.filter { it.stateOf() != Iap2CallState.DISCONNECTED }
            // Telecom updates the Call before posting its state and details callbacks.
            if (calls.any { call ->
                    val details = call.details
                    details !== entries[call]?.observedDetails || details?.isEmergencyOrUnknown() != false
                }) return null
            return calls.singleOrNull { call ->
                call.stateOf() == Iap2CallState.ACTIVE && (command.id == null || entries[call]?.id == command.id)
            }
        }
        val call = target() ?: return
        if (entries[call]?.id != expectedId) return
        dtmf.submit(call, command.digit) {
            runCatching { target() === call && current() }.getOrDefault(false)
        }
    }

    private fun perform(command: Iap2CallCommand, current: () -> Boolean): Boolean {
        val calls = entries.keys.filter { it.stateOf() != Iap2CallState.DISCONNECTED }
        // Actions are global to the phone audio or operate on a Telecom Call handle.
        if (calls.any { it.details?.isEmergencyOrUnknown() != false } || !current()) return false
        fun target(id: String?, eligible: (Call) -> Boolean): Call? = calls.singleOrNull { call ->
            (id == null || entries[call]?.id == id) && eligible(call)
        }
        return when (command) {
            is Iap2CallCommand.Accept -> {
                if (command.endAndAccept) return false // Telecom has no atomic end-and-answer API for companions.
                target(command.id) { it.stateOf() == Iap2CallState.RINGING }?.answer(0) ?: return false
                true
            }
            is Iap2CallCommand.End -> {
                val call = if (command.id == null) calls.singleOrNull() else target(command.id) { true }
                when (call?.stateOf()) {
                    Iap2CallState.RINGING -> call.reject(false, null)
                    Iap2CallState.ACTIVE, Iap2CallState.HELD, Iap2CallState.CONNECTING, Iap2CallState.SENDING ->
                        call.disconnect()
                    else -> return false
                }
                true
            }
            is Iap2CallCommand.Hold -> {
                val state = if (command.held) Iap2CallState.ACTIVE else Iap2CallState.HELD
                val call = target(command.id) { it.stateOf() == state && it.details.can(Call.Details.CAPABILITY_HOLD) }
                    ?: return false
                if (command.held) call.hold() else call.unhold()
                true
            }
            is Iap2CallCommand.Mute -> {
                if (target(null) { it.stateOf() == Iap2CallState.ACTIVE } == null) return false
                setMuted(command.muted)
                true
            }
            Iap2CallCommand.Swap -> {
                if (calls.size != 2 || target(null) {
                        it.stateOf() == Iap2CallState.ACTIVE && it.details.can(Call.Details.CAPABILITY_HOLD)
                    } == null) return false
                val held = target(null) { it.stateOf() == Iap2CallState.HELD && it.details.can(Call.Details.CAPABILITY_HOLD) }
                    ?: return false
                held.unhold()
                true
            }
            is Iap2CallCommand.Dial, is Iap2CallCommand.Dtmf -> false
        }
    }

    private fun Call.Details.isEmergencyOrUnknown(): Boolean =
        hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) ||
            (Build.VERSION.SDK_INT >= 29 && hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL)) ||
            hasProperty(Call.Details.PROPERTY_SELF_MANAGED) ||
            handle?.takeIf { it.scheme == "tel" }?.schemeSpecificPart?.let { number ->
                getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(number)
            } != false

    internal enum class DispatchOutcome { QUEUED, BUSY, DROPPED, FALLBACK }

    companion object {
        private val handler by lazy { Handler(Looper.getMainLooper()) }
        private val pending = AtomicBoolean()
        private val dtmfPending = AtomicInteger()
        @Volatile private var active: Iap2InCallService? = null
        private val reports = MutableStateFlow<List<Iap2CallReport>?>(null)
        internal val callReports = reports.asStateFlow()
        private val silenced = MutableStateFlow(emptySet<String>())
        internal val ringerSilenced = silenced.asStateFlow()
        internal fun callEpoch(): Any? = active?.dtmfCallScope
        @Volatile private var confirmedIdleAt: Long? = null
        private var lastDialAt: Long? = null

        internal fun snapshot(): List<Iap2CallReport>? = reports.value ?: confirmedIdleAt
            ?.takeIf { millis() - it < 2_500 }?.let { emptyList() }

        internal fun hasPhoneStatePermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

        internal fun hasManageOngoingCallsPermission(context: Context): Boolean = runCatching {
            context.getSystemService(TelecomManager::class.java)?.hasManageOngoingCallsPermission() == true
        }.getOrDefault(false)

        internal fun access(context: Context): Iap2CallAccess = Iap2CallAccess(
            phoneState = hasPhoneStatePermission(context),
            callPhone = context.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED,
            manageOngoingCalls = hasManageOngoingCallsPermission(context),
        )

        internal fun dispatch(
            context: Context,
            command: Iap2CallCommand,
            current: () -> Boolean,
            startedAtMillis: Long? = null,
        ): DispatchOutcome {
            val service = active
            val expected = reports.value
            val now = millis()
            val effectiveStart = startedAtMillis ?: now
            val cmdName = command::class.simpleName ?: "Unknown"
            if (now - effectiveStart !in 0L until 1_000L) {
                io.github.cockpit.session.CockpitRepo.log("CALL-CONTROL: inCall drop cmd=$cmdName reason=expired")
                return DispatchOutcome.DROPPED
            }
            val checkScope = startedAtMillis != null && when (command) {
                is Iap2CallCommand.Accept -> command.id == null
                is Iap2CallCommand.End -> command.id == null
                is Iap2CallCommand.Hold -> command.id == null
                is Iap2CallCommand.Mute, Iap2CallCommand.Swap -> true
                is Iap2CallCommand.Dial, is Iap2CallCommand.Dtmf -> false
            }
            if (checkScope && service != null && !service.dtmfCallScope.accepts(effectiveStart, now)) {
                io.github.cockpit.session.CockpitRepo.log("CALL-CONTROL: inCall drop cmd=$cmdName reason=call-changed-after-ingress")
                return DispatchOutcome.DROPPED
            }
            if (command !is Iap2CallCommand.Dial && (service == null || expected.isNullOrEmpty())) {
                io.github.cockpit.session.CockpitRepo.log(
                    "CALL-CONTROL: inCall skip cmd=$cmdName reason=${if (service == null) "service-unbound" else "no-call-reports"}",
                )
                return DispatchOutcome.FALLBACK
            }
            if (!access(context).allows(command)) {
                io.github.cockpit.session.CockpitRepo.log("CALL-CONTROL: inCall skip cmd=$cmdName reason=permission-denied")
                return DispatchOutcome.FALLBACK
            }
            if (!pending.compareAndSet(false, true)) {
                io.github.cockpit.session.CockpitRepo.log("CALL-CONTROL: inCall busy cmd=$cmdName")
                return DispatchOutcome.BUSY
            }
            if (!handler.post {
                fun mayApply(): Boolean {
                    val currentNow = millis()
                    val fresh = currentNow - effectiveStart in 0L until 1_000L
                    val scopeOk = !checkScope || service == null || service.dtmfCallScope.accepts(effectiveStart, currentNow)
                    return fresh && scopeOk && active === service && reports.value == expected && current()
                }
                try {
                    runCatching {
                        if (mayApply() && access(context).allows(command) && mayApply()) {
                            val applied = if (command is Iap2CallCommand.Dial) {
                                dial(context, command.number, ::mayApply)
                            } else {
                                service?.perform(command, ::mayApply) == true
                            }
                            io.github.cockpit.session.CockpitRepo.log("CALL-CONTROL: inCall exec cmd=$cmdName applied=$applied")
                        } else {
                            io.github.cockpit.session.CockpitRepo.log("CALL-CONTROL: inCall drop-async cmd=$cmdName reason=stale-or-denied")
                        }
                    }.onFailure {
                        io.github.cockpit.session.CockpitRepo.log("CALL-CONTROL: inCall error cmd=$cmdName ${it.javaClass.simpleName}")
                    }
                } finally {
                    pending.set(false)
                }
            }) {
                pending.set(false)
                io.github.cockpit.session.CockpitRepo.log("CALL-CONTROL: inCall skip cmd=$cmdName reason=handler-post-failed")
                return DispatchOutcome.FALLBACK
            }
            return DispatchOutcome.QUEUED
        }

        internal fun dispatchDtmf(context: Context, command: Iap2CallCommand.Dtmf, startedAtMillis: Long,
            current: () -> Boolean) {
            val service = active ?: return
            val callScope = service.dtmfCallScope
            if (!callScope.accepts(startedAtMillis, millis())) return
            val targetId = reports.value?.singleOrNull {
                it.state == Iap2CallState.ACTIVE && (command.id == null || it.id == command.id)
            }?.id ?: return
            if (dtmfPending.incrementAndGet() > 4) {
                dtmfPending.decrementAndGet()
                return
            }
            if (!handler.post {
                fun mayPlay() = active === service && service.dtmfCallScope === callScope &&
                    access(context).canManage && current() && callScope.accepts(startedAtMillis, millis())
                try {
                    runCatching { if (mayPlay()) service.playDtmf(command, targetId, ::mayPlay) }
                } finally {
                    dtmfPending.decrementAndGet()
                }
            }) {
                dtmfPending.decrementAndGet()
            }
        }

        @Suppress("MissingPermission") // Both permissions are checked immediately before using Telecom.
        private fun dial(context: Context, number: String, current: () -> Boolean): Boolean {
            if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED ||
                context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED ||
                lastDialAt?.let { millis() - it < 5_000 } == true) return false
            val telecom = context.getSystemService(TelecomManager::class.java) ?: return false
            if (telecom.isInCall || context.getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(number) != false ||
                !current()) return false
            lastDialAt = millis()
            telecom.placeCall(Uri.fromParts("tel", number, null), Bundle())
            return true
        }

        private fun String?.clean() = this?.substringBefore('\u0000')?.trim()?.take(96)?.takeIf { it.isNotEmpty() }
        private fun millis() = System.nanoTime() / 1_000_000L
    }
}
