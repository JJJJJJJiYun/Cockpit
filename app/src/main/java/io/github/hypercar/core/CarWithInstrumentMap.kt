package io.github.hypercar.core

import android.graphics.Bitmap
import android.os.IBinder
import android.os.SystemClock
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.spike.SpikeShell
import io.github.hypercar.shizuku.ShizukuTools
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal fun carWithProbeIntervalMs(oppo: Boolean, discovered: Boolean, emptyProbes: Int): Long =
    if (oppo && !discovered && emptyProbes < 6) 400L else 1_000L

/** Guarded by lifecycle. An obsolete finally must never release its successor's slot. */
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

    // Stop publication, but keep the single worker slot occupied until Binder actually returns.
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

/** Samples CarWith's existing native map display; it never launches navigation. */
internal object CarWithInstrumentMap {
    class Binding internal constructor(internal val ticket: CarWithMapBindingState.Binding<IBinder>) {
        val generation get() = ticket.generation
    }
    private val state = CarWithMapBindingState<IBinder>()
    private val foreground = CarWithForegroundEntry()
    val foregroundEntry: Long get() = foreground.current
    private val lifecycle = Any()
    private val observing = CarWithMapProbe<IBinder>()
    private val clock = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "carwith-map-observer-clock").apply { isDaemon = true }
    }
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "carwith-map-observer").apply { isDaemon = true }
    }
    @Volatile private var active = false
    @Volatile private var published: Binding? = null
    @Volatile private var nextProbe = 0L
    @Volatile private var nextCaptureFailLogAt = 0L
    @Volatile private var activatedAtMs = 0L
    private var emptyProbes = 0
    private var loggedOppoDiagnostics = false

    init { clock.scheduleWithFixedDelay({ runCatching { probe() } }, 0, 100, TimeUnit.MILLISECONDS) }

    fun canCapture() = canOffer() && SpikeShell.userServiceBinder != null

    // SETUP is a one-time capability offer; the authorized shell can still be binding here.
    fun canOffer() = HyperCarRepo.carWithInstrumentMapAllowed && ShizukuTools.isReady

    /** Safe on UI threads: schedules discovery and reads immutable state only. */
    fun current(): Binding? {
        refresh()
        return published?.takeIf(::isCurrent)
    }

    fun refresh() {
        if (!canCapture()) { invalidate(); return }
        synchronized(lifecycle) {
            if (!active) activatedAtMs = SystemClock.elapsedRealtime()
            active = true
        }
    }

    fun invalidate() {
        synchronized(lifecycle) {
            active = false
            activatedAtMs = 0L
            observing.invalidate()
            published = null
            // A source reset can occur without the projected page actually changing.
            foreground.observe(null, null)
            state.clear()
            nextProbe = 0L
            nextCaptureFailLogAt = 0L
            emptyProbes = 0
            loggedOppoDiagnostics = false
        }
    }

    fun isCurrent(binding: Binding): Boolean = active && canCapture() &&
        SpikeShell.userServiceBinder === binding.ticket.service && state.isCurrent(binding.ticket)

    fun acquireWrite(binding: Binding): Long {
        if (!isCurrent(binding)) return 0L
        val stamp = state.acquireWrite(binding.ticket)
        if (stamp == 0L || isCurrent(binding)) return stamp
        state.releaseWrite(stamp)
        return 0L
    }
    fun releaseWrite(stamp: Long) = state.releaseWrite(stamp)

    fun snapshot(binding: Binding, w: Int, h: Int, fillBackground: Boolean): Bitmap? {
        if (!isCurrent(binding)) return null
        val ticket = binding.ticket
        val frame = SpikeShell.captureCarWithMap(ticket.service, ticket.source, w, h, fillBackground)
        if (frame == null) {
            val now = SystemClock.elapsedRealtime()
            if (HyperCarRepo.carWithLinkHudFallbackAllowed && now >= nextCaptureFailLogAt) {
                nextCaptureFailLogAt = now + 15_000L
                HyperCarRepo.log("CARWITH-MAP: capture returned null display=${ticket.source.id} owner=${ticket.source.ownerPackage} size=${ticket.source.width}x${ticket.source.height} target=${w}x${h} fill=$fillBackground")
            }
            return null
        }
        if (isCurrent(binding)) return frame
        frame.recycle()
        return null
    }

    private fun probe() {
        if (!active) return
        if (!canCapture()) { invalidate(); return }
        val now = SystemClock.elapsedRealtime()
        if (now < nextProbe) return
        val binder = SpikeShell.userServiceBinder
        if (binder == null) { invalidate(); return }
        val expectedOwner = HyperCarRepo.carWithInstrumentMapOwnerPackage
        val oppo = HyperCarRepo.carWithLinkHudFallbackAllowed
        val request = synchronized(lifecycle) {
            if (!active) return
            val token = observing.begin(binder) { it.isBinderAlive } ?: return
            nextProbe = now + carWithProbeIntervalMs(oppo, published != null, emptyProbes)
            token
        }
        // A stalled Binder query consumes one worker only. Its late result cannot resurrect a source.
        val timeout = clock.schedule({
            synchronized(lifecycle) {
                if (observing.expire(request)) {
                    published = null
                    foreground.observe(null, null)
                    state.clear()
                }
            }
        }, 2500, TimeUnit.MILLISECONDS)
        worker.execute {
            try {
                val observation = CarWithMapObservation.parse(SpikeShell.observeCarWithMap(binder))
                val source = observation.source?.takeIf { expectedOwner != null && it.ownerPackage == expectedOwner }
                val focused = if (observation.source != null && source == null) null else observation.focused
                val parentId = if (observation.source != null && source == null) null else observation.parentId
                synchronized(lifecycle) {
                    if (!observing.finish(request) || !active || !canCapture() ||
                        SpikeShell.userServiceBinder !== binder) return@synchronized
                    foreground.observe(focused, parentId)
                    if (source == null) {
                        if (published != null) HyperCarRepo.log("CARWITH-MAP: native map display no longer available")
                        published = null
                        state.clear()
                        emptyProbes++
                        if (!loggedOppoDiagnostics && emptyProbes >= 5 && HyperCarRepo.carWithLinkHudFallbackAllowed) {
                            loggedOppoDiagnostics = true
                            HyperCarRepo.logCarPlusMapDiscoveryDiagnostics()
                        }
                    } else {
                        emptyProbes = 0
                        val ticket = state.update(source, binder)
                        if (published?.ticket !== ticket) {
                            published = Binding(ticket)
                            val elapsed = activatedAtMs.takeIf { it > 0L }?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
                            HyperCarRepo.log("CARWITH-MAP: native map display=${source.id} owner=${source.ownerPackage} name=${source.name} size=${source.width}x${source.height}" +
                                (elapsed?.let { " discoveredMs=$it" } ?: ""))
                            HyperCarRepo.notifyCarWithMapDisplayReady()
                        }
                    }
                }
            } finally {
                timeout.cancel(false)
                synchronized(lifecycle) { observing.finish(request) }
            }
        }
    }
}
