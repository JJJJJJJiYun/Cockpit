package io.github.hypercar.core

import android.graphics.Bitmap
import android.os.IBinder
import android.os.SystemClock
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.spike.InstrumentMapCapture
import io.github.hypercar.spike.SpikeShell
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal fun carWithProbeIntervalMs(oppo: Boolean, discovered: Boolean, emptyProbes: Int): Long =
    if (oppo && !discovered && emptyProbes < 6) 400L else 1_000L

/** Guarded by lifecycle. Retained for unit-test coverage of probe token serialization. */
internal class CarWithMapProbe<T : Any> {
    private var sequence = 0L
    private var active: T? = null
    private var expired = false

    fun begin(service: T, alive: (T) -> Boolean): Long? {
        val previous = active
        if (previous != null && (previous === service || alive(previous))) return null
        expired = false
        active = service
        return ++sequence
    }

    fun invalidate() {
        active = null
        sequence++
    }

    fun expire(request: Long): Boolean {
        if (request != sequence || active == null) return false
        expired = true
        return true
    }

    fun finish(request: Long): Boolean {
        if (request != sequence || active == null) return false
        active = null
        return !expired
    }
}

/** Samples CarWith, Car+ or system CarLife+ native map displays without launching navigation. */
internal object CarWithInstrumentMap {
    class Binding internal constructor(internal val ticket: CarWithMapBindingState.Binding<IBinder>) {
        val generation get() = ticket.generation
    }
    private val state = CarWithMapBindingState<IBinder>()
    private val foreground = CarWithForegroundEntry()
    @Volatile private var foregroundAccess: Any? = null
    val foregroundEntry: Long get() {
        val access = HyperCarRepo.instrumentMapAccess ?: return 0
        return if (foregroundAccess === access) foreground.current else 0
    }
    private val lifecycle = Any()
    private val revisions = AtomicLong()
    private val probes = CarWithMapProbes()
    private val clock = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "carwith-map-observer-clock").apply { isDaemon = true }
    }
    private val worker = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "carwith-map-observer").apply { isDaemon = true }
    }
    @Volatile private var active = false
    @Volatile private var published: Binding? = null
    @Volatile private var nextProbe = 0L
    private var nextMapDiagnostic = 0L
    private var missingSince: Long? = null
    @Volatile private var activatedAtMs = 0L
    private var emptyProbes = 0
    private var loggedOppoDiagnostics = false
    private var loggedOppoWindowDiagnostics = false
    private val diagLock = Any()
    private var diagKey: String? = null
    private var diagWindowStartMs = 0L
    private var diagOkFrames = 0
    private var diagNullFrames = 0
    private var diagStaleFrames = 0
    private var diagCaptureTotalMs = 0L
    private var diagCaptureMaxMs = 0L
    private var diagVerifyTotalMs = 0L
    private var diagMirrorTotalMs = 0L
    private var diagPublishTotalMs = 0L
    private var diagTimingSamples = 0
    private var diagLastFailure: String? = null
    private var nextCaptureFailureLogAt = 0L

    init { clock.scheduleWithFixedDelay({ runCatching { probe() } }, 0, 100, TimeUnit.MILLISECONDS) }

    /** Safe on UI threads: schedules discovery and reads immutable state only. */
    fun current(): Binding? {
        refresh()
        return published?.takeIf(::isCurrent)
    }

    fun forEncoder(expected: Binding): Binding? = synchronized(lifecycle) {
        if (!isCurrent(expected)) return null
        val ticket = state.forEncoder(expected.ticket) ?: return null
        probes.retire()
        revisions.incrementAndGet()
        nextProbe = 0L
        Binding(ticket).also { published = it }
    }

    fun refresh() {
        if (HyperCarRepo.carWithInstrumentMapAllowed) {
            synchronized(lifecycle) {
                if (!active) activatedAtMs = SystemClock.elapsedRealtime()
                active = true
            }
        }
    }

    fun serviceReady(access: Any) {
        synchronized(lifecycle) {
            if (active && access === HyperCarRepo.instrumentMapAccess && published == null) nextProbe = 0L
        }
    }

    fun invalidate() {
        val activeBinder = SpikeShell.mapServiceBinder
        synchronized(lifecycle) {
            active = false
            activatedAtMs = 0L
            probes.retire()
            revisions.incrementAndGet()
            published = null
            HyperCarRepo.updateClusterMapReady(false)
            foregroundAccess = null
            // A source reset can occur without the projected page actually changing.
            foreground.observe(null, null)
            state.clear()
            nextProbe = 0L
            nextMapDiagnostic = 0L
            missingSince = null
            emptyProbes = 0
            loggedOppoDiagnostics = false
            loggedOppoWindowDiagnostics = false
            synchronized(diagLock) {
                diagKey = null
                diagWindowStartMs = 0L
                diagOkFrames = 0
                diagNullFrames = 0
                diagStaleFrames = 0
                diagCaptureTotalMs = 0L
                diagCaptureMaxMs = 0L
                diagVerifyTotalMs = 0L
                diagMirrorTotalMs = 0L
                diagPublishTotalMs = 0L
                diagTimingSamples = 0
                diagLastFailure = null
                nextCaptureFailureLogAt = 0L
            }
        }
        if (activeBinder != null) {
            worker.execute { runCatching { SpikeShell.releaseInstrumentMapMirror(activeBinder) } }
        }
    }

    fun isCurrent(binding: Binding): Boolean = active && published === binding &&
        state.isCurrent(binding.ticket) && SpikeShell.mapServiceBinder === binding.ticket.service &&
        binding.ticket.access === HyperCarRepo.instrumentMapAccess

    fun verifyWrite(binding: Binding): Boolean = isCurrent(binding) &&
        HyperCarRepo.verifyInstrumentMapAccess() === binding.ticket.access && isCurrent(binding)

    // Called under the native main-screen locks. Only check local generations here.
    fun acquireWrite(binding: Binding): Long {
        if (!isCurrent(binding)) return 0L
        val stamp = state.acquireWrite(binding.ticket)
        if (stamp == 0L || isCurrent(binding)) return stamp
        state.releaseWrite(stamp)
        return 0L
    }
    fun releaseWrite(stamp: Long) = state.releaseWrite(stamp)

    fun snapshot(binding: Binding, plan: InstrumentMapCapture): Bitmap? {
        val ticket = binding.ticket
        if (!isCurrent(binding) || HyperCarRepo.verifyInstrumentMapAccess() !== ticket.access) return null
        val startMs = SystemClock.elapsedRealtime()
        val frame = SpikeShell.captureCarWithMap(ticket.service, ticket.source, plan) {
            synchronized(lifecycle) {
                if (published === binding && state.clearIfCurrent(ticket)) {
                    revisions.incrementAndGet()
                    published = null
                    foreground.observe(null, null)
                    nextProbe = 0L
                    HyperCarRepo.updateClusterMapReady(false)
                }
            }
        }
        val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
        if (frame == null) {
            if (HyperCarRepo.carWithLinkHudFallbackAllowed) {
                val failure = SpikeShell.lastInstrumentMapFailure(ticket.service)
                recordOppoCaptureDiag(ticket.source.id, ticket.source.width, ticket.source.height,
                    plan.areaWidth, plan.areaHeight, ok = false, stale = false, elapsedMs, failure)
            }
            return null
        }
        if (isCurrent(binding) && HyperCarRepo.verifyInstrumentMapAccess() === ticket.access && isCurrent(binding)) {
            if (HyperCarRepo.carWithLinkHudFallbackAllowed) {
                val stages = if (io.github.hypercar.settings.SettingsStore.debugLogEnabled) {
                    SpikeShell.lastInstrumentMapTimings(ticket.service)
                } else null
                recordOppoCaptureDiag(ticket.source.id, ticket.source.width, ticket.source.height,
                    plan.areaWidth, plan.areaHeight, ok = true, stale = false, elapsedMs, stages = stages)
            }
            return frame
        }
        if (HyperCarRepo.carWithLinkHudFallbackAllowed) {
            recordOppoCaptureDiag(ticket.source.id, ticket.source.width, ticket.source.height,
                plan.areaWidth, plan.areaHeight, ok = false, stale = true, elapsedMs)
        }
        frame.recycle()
        return null
    }

    private fun recordOppoCaptureDiag(
        displayId: Int,
        srcW: Int,
        srcH: Int,
        targetW: Int,
        targetH: Int,
        ok: Boolean,
        stale: Boolean,
        captureMs: Long,
        failure: String? = null,
        stages: LongArray? = null,
    ) {
        val now = SystemClock.elapsedRealtime()
        val key = "$displayId:${srcW}x${srcH}->${targetW}x${targetH}"
        var immediateFailure: String? = null
        val summary = synchronized(diagLock) {
            if (diagKey != key || diagWindowStartMs == 0L) {
                diagKey = key
                diagWindowStartMs = now
                diagOkFrames = 0
                diagNullFrames = 0
                diagStaleFrames = 0
                diagCaptureTotalMs = 0L
                diagCaptureMaxMs = 0L
                diagVerifyTotalMs = 0L
                diagMirrorTotalMs = 0L
                diagPublishTotalMs = 0L
                diagTimingSamples = 0
                diagLastFailure = null
            }
            when {
                ok -> {
                    diagOkFrames++
                    if (stages != null && stages.size >= 3) {
                        diagVerifyTotalMs += stages[0]
                        diagMirrorTotalMs += stages[1]
                        diagPublishTotalMs += stages[2]
                        diagTimingSamples++
                    }
                }
                stale -> diagStaleFrames++
                else -> {
                    diagNullFrames++
                    if (failure != null) {
                        diagLastFailure = failure
                        if (now >= nextCaptureFailureLogAt) {
                            nextCaptureFailureLogAt = now + 10_000L
                            immediateFailure = "CARWITH-MAP-CAPTURE: failed $failure src=${srcW}x${srcH} dst=${targetW}x${targetH} elapsedMs=$captureMs"
                        }
                    }
                }
            }
            diagCaptureTotalMs += captureMs
            if (captureMs > diagCaptureMaxMs) diagCaptureMaxMs = captureMs
            val windowMs = now - diagWindowStartMs
            if (windowMs < 15_000L) return@synchronized null
            val total = (diagOkFrames + diagNullFrames + diagStaleFrames).coerceAtLeast(1)
            val fps = diagOkFrames * 1000.0 / windowMs.coerceAtLeast(1L)
            val avgMs = diagCaptureTotalMs / total
            val stageSuffix = if (diagTimingSamples > 0) {
                " verifyAvgMs=${diagVerifyTotalMs / diagTimingSamples} mirrorAvgMs=${diagMirrorTotalMs / diagTimingSamples} publishAvgMs=${diagPublishTotalMs / diagTimingSamples}"
            } else ""
            val failSuffix = diagLastFailure?.let { " lastFail=[$it]" }.orEmpty()
            val line = "CARWITH-MAP-DIAG: display=$displayId src=${srcW}x${srcH} " +
                "dst=${targetW}x${targetH} ok=$diagOkFrames null=$diagNullFrames stale=$diagStaleFrames " +
                "fps=${"%.1f".format(java.util.Locale.US, fps)} avgMs=$avgMs maxMs=$diagCaptureMaxMs$stageSuffix$failSuffix"
            diagWindowStartMs = now
            diagOkFrames = 0
            diagNullFrames = 0
            diagStaleFrames = 0
            diagCaptureTotalMs = 0L
            diagCaptureMaxMs = 0L
            diagVerifyTotalMs = 0L
            diagMirrorTotalMs = 0L
            diagPublishTotalMs = 0L
            diagTimingSamples = 0
            diagLastFailure = null
            line
        }
        if (immediateFailure != null) HyperCarRepo.log(immediateFailure!!)
        if (summary != null) HyperCarRepo.log(summary)
    }

    private fun probe() {
        val revision = revisions.get()
        val now = SystemClock.elapsedRealtime()
        if (!active || now < nextProbe || !probes.available()) return
        val access = HyperCarRepo.verifyInstrumentMapAccess()
        val binder = SpikeShell.mapServiceBinder
        if (access == null || binder == null) {
            if (access != null && binder == null) HyperCarRepo.restoreMapService(access)
            synchronized(lifecycle) {
                if (revision != revisions.get() || !active) return
                // A slower check may have been superseded by a successful reauthorization.
                if (HyperCarRepo.instrumentMapAccess != null && SpikeShell.mapServiceBinder != null) return
                invalidate()
                // Keep observing the pinned source through temporary grant or UserService loss.
                // The next probe must obtain a fresh live grant before any Binder work.
                active = HyperCarRepo.carWithInstrumentMapAllowed
                nextProbe = now + 1000L
            }
            return
        }
        HyperCarRepo.mapShellReady(access)
        val owner = access.owner
        val oppo = owner == CarWithSourceProvider.Oppo.packageName
        val request = synchronized(lifecycle) {
            if (revision != revisions.get() || !active || !probes.start(revision + 1)) return
            nextProbe = now + carWithProbeIntervalMs(oppo, published != null, emptyProbes)
            revisions.incrementAndGet()
        }
        // A stalled Binder query consumes one worker only. Its late result cannot resurrect a source.
        val timeout = clock.schedule({
            synchronized(lifecycle) {
                probes.retire(request)
                if (revisions.compareAndSet(request, request + 1)) {
                    published = null
                    foreground.observe(null, null)
                    state.clear()
                    HyperCarRepo.updateClusterMapReady(false)
                }
            }
        }, 2500, TimeUnit.MILLISECONDS)
        worker.execute {
            try {
                val fields = SpikeShell.observeCarWithMap(binder, owner)
                val label = when (owner) {
                    CarWithSourceProvider.Xiaomi.packageName -> "CarWith"
                    CarWithSourceProvider.Oppo.packageName -> "Car+"
                    else -> "CarLife+"
                }
                val observation = CarWithMapObservation.parse(fields, owner)
                val source = observation.source
                if (revisions.get() != request || HyperCarRepo.verifyInstrumentMapAccess() !== access) return@execute
                synchronized(lifecycle) {
                    if (revisions.get() != request || !active || SpikeShell.mapServiceBinder !== binder ||
                        HyperCarRepo.instrumentMapAccess !== access) return@synchronized
                    // Complete the request so its timeout does not retire a successful observation.
                    revisions.incrementAndGet()
                    foreground.observe(observation.focused, observation.parentId)
                    foregroundAccess = access
                    if (source == null) {
                        if (missingSince == null) missingSince = now
                        val reason = when {
                            fields?.size == 2 && fields[0] == "away" -> fields[1]
                            observation.focused == true -> "parent_focused_without_map"
                            fields == null -> "observation_failed"
                            else -> "no_verified_map"
                        }
                        if (now >= nextMapDiagnostic || published != null) {
                            HyperCarRepo.log("CARWITH-MAP: $label waiting reason=$reason previousDisplay=${published?.ticket?.source?.id} focused=${observation.focused}")
                            nextMapDiagnostic = now + 30_000
                        }
                        if (published != null) HyperCarRepo.log("CARWITH-MAP: native map display no longer available")
                        published = null
                        HyperCarRepo.updateClusterMapReady(false)
                        state.clear()
                        emptyProbes++
                        if (HyperCarRepo.carWithLinkHudFallbackAllowed && HyperCarRepo.isMainVideoFlowing()) {
                            if (!loggedOppoDiagnostics && emptyProbes >= 5) {
                                loggedOppoDiagnostics = true
                                HyperCarRepo.logCarPlusMapDiscoveryDiagnostics()
                            } else if (!loggedOppoWindowDiagnostics && reason.startsWith("no_verified_carplus_window")) {
                                loggedOppoWindowDiagnostics = true
                                HyperCarRepo.logCarPlusMapDiscoveryDiagnostics()
                            }
                        }
                    } else {
                        val waitMs = missingSince?.let { now - it } ?: 0L
                        missingSince = null
                        emptyProbes = 0
                        val ticket = state.update(source, binder, access)
                        if (published?.ticket !== ticket) {
                            published = Binding(ticket)
                            HyperCarRepo.updateClusterMapReady(true)
                            val elapsed = activatedAtMs.takeIf { it > 0L }?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
                            HyperCarRepo.log("CARWITH-MAP: native map display=${source.id} provider=$label size=${source.width}x${source.height} windowBound=${source.windowToken != null} focused=${observation.focused} waitMs=$waitMs" +
                                (elapsed?.let { " discoveredMs=$it" } ?: ""))
                            HyperCarRepo.notifyCarWithMapDisplayReady()
                        }
                    }
                }
            } finally {
                timeout.cancel(false)
                probes.finish(request)
            }
        }
    }
}
