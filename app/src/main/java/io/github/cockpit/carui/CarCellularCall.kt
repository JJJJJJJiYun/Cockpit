package io.github.cockpit.carui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import io.github.cockpit.iap2.Iap2CallSample
import io.github.cockpit.iap2.Iap2CallState
import io.github.cockpit.iap2.Iap2CallStateSource
import io.github.cockpit.iap2.Iap2InCallService
import io.github.cockpit.session.CockpitRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive

/** Read-only aggregate evidence shared by the home and map overlays. */
internal object CarCellularCall {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var states: StateFlow<Iap2CallState?>? = null
    private var rawStates: StateFlow<Int?>? = null
    private val phoneEpoch = CarCallEpoch(TelephonyManager.CALL_STATE_IDLE)
    // Published synchronously inside CarCallPopup.publishCallState alongside phoneEpoch so readers
    // never pair an asynchronous StateFlow value with a newer call sequence.
    @Volatile var liveCallState: Iap2CallState? = null
        private set
    @Volatile var hasLiveCallState: Boolean = false
        private set
    internal class SessionObserverPool(
        private val register: () -> (() -> Unit)?,
        private val onInactive: () -> Unit,
    ) {
        private val lock = Any()
        private var count = 0
        private var unregister: (() -> Unit)? = null
        @Volatile var ready: Boolean = false
            private set

        fun attach(): () -> Unit {
            val released = java.util.concurrent.atomic.AtomicBoolean(false)
            synchronized(lock) {
                if (count == 0) {
                    val cleanup = register()
                    unregister = cleanup
                    ready = cleanup != null
                }
                count++
            }
            return {
                if (released.compareAndSet(false, true)) {
                    synchronized(lock) {
                        if (count > 0) count--
                        if (count == 0) {
                            val cleanup = unregister
                            unregister = null
                            ready = false
                            cleanup?.invoke()
                            onInactive()
                        }
                    }
                }
            }
        }
    }

    private val observerLock = Any()
    private var sessionObserverPool: SessionObserverPool? = null
    @Volatile private var sessionObserverReady = false
    val epoch: Any get() = phoneEpoch.current

    fun isObserving(): Boolean = sessionObserverReady

    /**
     * Synchronously attach a phone-state BroadcastReceiver before Wi-Fi iAP2 call commands open,
     * eliminating the async Flow startup gap in Car+ sessions.
     */
    fun attachSessionObserver(context: Context): () -> Unit {
        val app = context.applicationContext
        val pool = synchronized(observerLock) {
            sessionObserverPool ?: SessionObserverPool(
                register = {
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(ctx: Context, intent: Intent) {
                            if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
                            val state = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                                TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                                TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                                TelephonyManager.EXTRA_STATE_IDLE -> readPhoneState(ctx) ?: TelephonyManager.CALL_STATE_IDLE
                                else -> return
                            }
                            publishRawState(state)
                        }
                    }
                    val registered = runCatching {
                        ContextCompat.registerReceiver(app, receiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
                            ContextCompat.RECEIVER_EXPORTED)
                    }.isSuccess
                    if (!registered) null
                    else {
                        val initial = readPhoneState(app)
                        initial?.let(::publishRawState)
                        sessionObserverReady = initial != null
                        {
                            runCatching { app.unregisterReceiver(receiver) }
                        }
                    }
                },
                onInactive = {
                    sessionObserverReady = false
                    publishRawState(TelephonyManager.CALL_STATE_IDLE)
                },
            ).also { sessionObserverPool = it }
        }
        return pool.attach()
    }

    private fun toLiveCallState(state: Int): Iap2CallState? = when (state) {
        TelephonyManager.CALL_STATE_RINGING -> Iap2CallState.RINGING
        TelephonyManager.CALL_STATE_OFFHOOK -> Iap2CallState.CONNECTING
        else -> null
    }

    private fun publishRawState(state: Int) {
        phoneEpoch.update(state) { updateEpoch ->
            CarCallPopup.publishCallState {
                liveCallState = toLiveCallState(state)
                hasLiveCallState = true
                updateEpoch()
            }
        }
    }

    @Synchronized fun states(context: Context): StateFlow<Iap2CallState?> =
        states ?: observe(context.applicationContext).also { states = it }

    @Synchronized fun rawStates(context: Context): StateFlow<Int?> = rawStates ?: phoneStates(context.applicationContext)
        .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null).also { rawStates = it }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observe(context: Context) = rawStates(context).flatMapLatest { state ->
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> flowOf(Iap2CallState.RINGING)
            TelephonyManager.CALL_STATE_OFFHOOK -> offhookStates()
            else -> flowOf(null)
        }
    }.distinctUntilChanged().onEach { CockpitRepo.log("CARUI-CALL: aggregate=${it?.name ?: "none"}") }
        .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null)

    private fun phoneStates(context: Context) = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
                // Read the overall state on IDLE so a SIM ending one call cannot hide another SIM's call.
                val state = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                    TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                    TelephonyManager.EXTRA_STATE_IDLE -> readPhoneState(context) ?: TelephonyManager.CALL_STATE_IDLE
                    else -> return
                }
                publishRawState(state)
                trySend(state)
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED)
        }.isSuccess
        val initial = readPhoneState(context)
        initial?.let(::publishRawState)
        trySend(initial)
        awaitClose {
            if (registered) runCatching { context.unregisterReceiver(receiver) }
            publishRawState(TelephonyManager.CALL_STATE_IDLE)
        }
    }

    @Suppress("DEPRECATION", "MissingPermission") // Aggregate observation, including calls already in progress.
    fun readPhoneState(context: Context): Int? = if (!Iap2InCallService.hasPhoneStatePermission(context)) null
        else runCatching { context.getSystemService(TelephonyManager::class.java)?.callState }.getOrNull()

    private fun offhookStates() = flow {
        val precise = Iap2CallStateSource(fastInitialSample = true)
        emit(Iap2CallState.CONNECTING) // OFFHOOK also covers dialing and holding.
        precise.setSubscribed(true)
        try {
            while (currentCoroutineContext().isActive) {
                val sample = precise.snapshot() as? Iap2CallSample.Known
                emit(sample?.state ?: Iap2CallState.CONNECTING)
                delay(250)
            }
        } finally {
            precise.setSubscribed(false)
        }
    }
}
