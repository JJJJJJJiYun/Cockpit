package io.github.hypercar.spike

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.IBinder
import android.os.SharedMemory
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import android.view.SurfaceControl
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.core.CarWithMapIdentity
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.carui.instrumentMapWindow
import io.github.hypercar.carui.readInstrumentMap
import io.github.hypercar.carui.visibleInstrumentMapWindow
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** No composed-display readback: SurfaceFlinger filters by UID during composition. */
internal object ShellInstrumentMap {
    private const val TAG = "HyperCar-InstrumentMap"
    @Volatile private var nextFailureLogAt = 0L
    @Volatile internal var lastFailure: String? = null
    @Volatile internal var lastTimingsMs: LongArray? = null

    private val dumpThreadId = AtomicInteger(1)
    private val dumpExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "hypercar-map-dump-${dumpThreadId.getAndIncrement()}").apply { isDaemon = true }
    }

    private val userIdMethod: Method by lazy {
        UserHandle::class.java.getMethod("getUserId", Int::class.javaPrimitiveType)
    }

    private val reflectionLock = Any()
    private var cachedWmBinder: IBinder? = null
    private var cachedWm: Any? = null
    private var cachedMirrorDisplayMethod: Method? = null
    private var cachedLayerCaptureApi: LayerCaptureApi? = null

    private data class LayerCaptureApi(
        val apiName: String,
        val builderCtor: Constructor<*>,
        val setSourceCrop: Method,
        val setFrameScale: Method,
        val captureLayers: Method,
    )

    internal data class MirrorKey(
        val displayId: Int,
        val uniqueId: String?,
        val windowToken: String?,
        val ownerPackage: String?,
        val wmBinder: Any?,
        val carPlusHostToken: String? = null,
    )

    internal data class WindowVerifyKey(
        val displayId: Int,
        val uniqueId: String?,
        val windowToken: String?,
        val ownerPackage: String?,
        val carPlusOwner: Boolean,
        val uid: Int,
        val user: Int,
        val carPlusHostToken: String? = null,
    )

    internal class WindowVerifyCache<K, W>(private val ttlMs: Long = WINDOW_VERIFY_TTL_MS) {
        private val lock = Any()
        private var cachedKey: K? = null
        private var cachedWindow: W? = null
        private var verifiedAtMs: Long = 0L

        fun get(key: K, nowMs: Long): W? = synchronized(lock) {
            val window = cachedWindow ?: return null
            if (cachedKey == key && nowMs - verifiedAtMs in 0L until ttlMs) {
                window
            } else {
                cachedKey = null
                cachedWindow = null
                verifiedAtMs = 0L
                null
            }
        }

        fun put(key: K, window: W, nowMs: Long) = synchronized(lock) {
            cachedKey = key
            cachedWindow = window
            verifiedAtMs = nowMs
        }

        fun clear() = synchronized(lock) {
            cachedKey = null
            cachedWindow = null
            verifiedAtMs = 0L
        }
    }

    internal const val WINDOW_VERIFY_TTL_MS = 1_200L

    internal class ReusableMirrorCache<K, M> {
        private val lock = Any()
        private var cachedKey: K? = null
        private var mirror: M? = null

        fun <T> capture(
            key: K,
            isValid: (M) -> Boolean,
            create: () -> M?,
            release: (M) -> Unit,
            captureOnce: (M) -> T?,
            captureFresh: (M) -> T?,
        ): T? = synchronized(lock) {
            val existing = mirror
            if (existing != null) {
                if (cachedKey == key && isValid(existing)) {
                    val reused = try { captureOnce(existing) } catch (_: Exception) { null }
                    if (reused != null) return reused
                }
                mirror = null
                cachedKey = null
                runCatching { release(existing) }
            }
            val created = create() ?: return null
            if (!isValid(created)) {
                runCatching { release(created) }
                return null
            }
            val shot = try {
                captureFresh(created)
            } catch (error: Throwable) {
                runCatching { release(created) }
                throw error
            }
            if (shot != null && isValid(created)) {
                cachedKey = key
                mirror = created
                return shot
            }
            runCatching { release(created) }
            null
        }

        fun clear(release: (M) -> Unit) {
            synchronized(lock) {
                val existing = mirror ?: return
                mirror = null
                cachedKey = null
                runCatching { release(existing) }
            }
        }
    }

    private val mirrorCache = ReusableMirrorCache<MirrorKey, SurfaceControl>()
    private val windowVerifyCache = WindowVerifyCache<WindowVerifyKey, io.github.hypercar.carui.InstrumentMapWindow>()

    internal fun releaseCachedMirror() {
        mirrorCache.clear { it.release() }
        windowVerifyCache.clear()
    }

    internal fun noteFailure(stage: String, displayId: Int, detail: String? = null) {
        val suffix = detail?.let { " detail=$it" }.orEmpty()
        val message = "stage=$stage display=$displayId$suffix"
        lastFailure = message
        val now = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        if (now > 0L && now < nextFailureLogAt) return
        if (now > 0L) nextFailureLogAt = now + 10_000L
        runCatching {
            Log.w(TAG, "capture_failed $message")
        }
    }

    fun capture(
        context: Context, id: Int, width: Int, height: Int, areaWidth: Int, areaHeight: Int,
        fillBackground: Boolean, cropLeft: Int, pixels: SharedMemory, source: CarWithMapIdentity? = null, bound: () -> Boolean,
    ): IntArray? {
        if (id <= 0 || source != null && (source.id != id || source.type != 5)) return null
        val plan = InstrumentMapCapture.plan(width, height, areaWidth, areaHeight, fillBackground) { cropLeft } ?: run {
            noteFailure("plan_invalid", id, "${width}x${height}->${areaWidth}x${areaHeight}")
            return null
        }
        // A zero-length reply explicitly retires the requested CarLife+ window. A null
        // reply is just a missed frame (e.g. no pixels yet) and keeps the binding.
        val trackedWindow = source?.windowToken != null
        if (!bound()) {
            releaseCachedMirror()
            return if (trackedWindow) intArrayOf() else null
        }
        if (pixels.size != plan.byteCount) return null
        val pkg = MapProvider.AMAP.packageName
        val pm = context.packageManager
        val uid = pm.getApplicationInfo(pkg, 0).uid
        // Shared UIDs cannot distinguish other packages' layers.
        if (uid < android.os.Process.FIRST_APPLICATION_UID || pm.getPackagesForUid(uid)?.singleOrNull() != pkg) {
            noteFailure("amap_uid", id)
            return null
        }
        val user = userIdMethod.invoke(null, uid) as Int
        val verifyKey = WindowVerifyKey(
            displayId = id,
            uniqueId = source?.uniqueId,
            windowToken = source?.windowToken,
            ownerPackage = source?.ownerPackage,
            carPlusOwner = source?.carPlusOwner == true,
            uid = uid,
            user = user,
            carPlusHostToken = source?.carPlusHostToken,
        )
        var lostWindow = false
        var verifyMs = 0L
        var captureMs = 0L
        var publishMs = 0L
        val result = readInstrumentMap(uid, user,
            window = {
                val t0 = SystemClock.elapsedRealtime()
                if (!bound()) {
                    if (trackedWindow) lostWindow = true
                    windowVerifyCache.clear()
                    releaseCachedMirror()
                    null
                } else {
                    val cached = windowVerifyCache.get(verifyKey, t0)
                    val win = cached ?: mapWindow(context, id, source) { lostWindow = true }?.takeIf {
                        bound().also { current -> if (trackedWindow && !current) lostWindow = true }
                    }?.also { verified ->
                        windowVerifyCache.put(verifyKey, verified, SystemClock.elapsedRealtime())
                    }
                    verifyMs += (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
                    win ?: run {
                        noteFailure("window_rejected", id)
                        releaseCachedMirror()
                        null
                    }
                }
            },
            captureUid = { ownerUid ->
                val t0 = SystemClock.elapsedRealtime()
                val bmp = captureLayers(id, plan, ownerUid, source)
                captureMs += (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
                bmp
            },
            publish = publish@{ image ->
                val t0 = SystemClock.elapsedRealtime()
                if (image.rowBytes != image.width * 4) {
                    noteFailure("row_bytes", id)
                    return@publish null
                }
                val buffer = pixels.mapReadWrite()
                try {
                    image.copyPixelsToBuffer(buffer)
                    buffer.flip()
                    if (!plan.hasMapPixels(buffer.asIntBuffer(), image.width, image.height)) {
                        noteFailure("blank_pixels", id)
                        return@publish null
                    }
                } finally { SharedMemory.unmap(buffer) }
                publishMs += (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
                lastFailure = null
                lastTimingsMs = longArrayOf(verifyMs, captureMs, publishMs)
                intArrayOf(image.width, image.height)
            }, release = Bitmap::recycle)
        if (result == null || lostWindow) windowVerifyCache.clear()
        if (lostWindow) releaseCachedMirror()
        return if (lostWindow) intArrayOf() else result
    }

    private fun mapWindow(context: Context, id: Int, source: CarWithMapIdentity?,
        onWindowLost: () -> Unit): io.github.hypercar.carui.InstrumentMapWindow? {
        val systemTracked = source != null &&
            (source.windowToken != null || source.ownerPackage in StartupRequirements.SYSTEM_MAP_PACKAGES)
        val allowPhoneMap = !systemTracked && source?.carPlusOwner == true
        // Both system-tracked Car+/CarLife+ (currentSystemWindow) and phone-map Car+ require
        // displays + windows dumps on every check; overlapping them avoids double serial dumpsys latency.
        val parallelWindows = systemTracked || allowPhoneMap
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500L)
        val windowsProcess = AtomicReference<Process?>()
        val windowsFuture: Future<List<String>?>? = if (parallelWindows) {
            dumpExecutor.submit<List<String>?> { windowDump("windows", windowsProcess) }
        } else null
        try {
            val displays = windowDump("displays") ?: return null
            var cachedWindows: List<String>? = null
            var windowsFetched = false
            fun windows(): List<String>? {
                if (windowsFetched) return cachedWindows
                windowsFetched = true
                val fetched = if (windowsFuture != null) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()).coerceAtLeast(1L)
                    runCatching { windowsFuture.get(remainingMs, TimeUnit.MILLISECONDS) }.getOrNull()
                } else {
                    windowDump("windows")
                }
                return fetched.also { cachedWindows = it }
            }
            if (systemTracked) {
                if (source?.id != id) return null
                val preloaded = windows() ?: return null
                return ShellCarWithMap.currentSystemWindow(context, source, displays, preloadedWindows = preloaded, onWindowLost = onWindowLost)
            }
            return instrumentMapWindow(
                displays.asSequence(),
                id,
                allowPhoneMapActivity = allowPhoneMap,
                verifyFocusedWindow = { candidate ->
                    val lines = windows() ?: return@instrumentMapWindow null
                    candidate.takeUnless {
                        io.github.hypercar.carui.hasOtherVisibleAmapWindow(lines, id, allowPhoneMapActivity = allowPhoneMap)
                    }
                },
            ) {
                if (source != null) windows()?.let {
                    visibleInstrumentMapWindow(it, id, allowPhoneMapActivity = allowPhoneMap)
                } else null
            }
        } finally {
            if (windowsFuture != null && !windowsFuture.isDone) {
                windowsFuture.cancel(true)
                runCatching { windowsProcess.getAndSet(null)?.destroyForcibly() }
            }
        }
    }

    internal fun windowDump(section: String, processRef: AtomicReference<Process?>? = null): List<String>? {
        if (Thread.currentThread().isInterrupted) return null
        val process = ProcessBuilder("/system/bin/timeout", "2", "/system/bin/dumpsys", "-t", "1", "window", section)
            .redirectErrorStream(true).start()
        processRef?.set(process)
        if (Thread.currentThread().isInterrupted) {
            processRef?.compareAndSet(process, null)
            runCatching { process.destroyForcibly() }
            return null
        }
        return try {
            val lines = process.inputStream.bufferedReader().use { it.readLines() }
            lines.takeIf { process.waitFor() == 0 }
        } catch (_: Exception) {
            null
        } finally {
            processRef?.compareAndSet(process, null)
            process.destroy()
        }
    }

    private fun windowManagerAndMirrorMethod(): Triple<IBinder, Any, Method> = synchronized(reflectionLock) {
        val binder = cachedWmBinder
        val wm = cachedWm
        val method = cachedMirrorDisplayMethod
        if (binder != null && wm != null && method != null && binder.isBinderAlive) {
            return Triple(binder, wm, method)
        }
        val freshBinder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "window") as IBinder
        val windowApi = Class.forName("android.view.IWindowManager")
        val freshWm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, freshBinder) ?: throw IllegalStateException("IWindowManager unavailable")
        val freshMethod = windowApi.getMethod("mirrorDisplay", Int::class.javaPrimitiveType, SurfaceControl::class.java)
        cachedWmBinder = freshBinder
        cachedWm = freshWm
        cachedMirrorDisplayMethod = freshMethod
        Triple(freshBinder, freshWm, freshMethod)
    }

    private fun layerCaptureApi(id: Int): LayerCaptureApi? = synchronized(reflectionLock) {
        cachedLayerCaptureApi?.let { return it }
        val argsType = if (Build.VERSION.SDK_INT < 34) Class.forName("android.view.SurfaceControl\$LayerCaptureArgs")
            else try { Class.forName("android.window.ScreenCaptureInternal\$LayerCaptureArgs") }
            catch (_: ClassNotFoundException) { Class.forName("android.window.ScreenCapture\$LayerCaptureArgs") }
        val api = argsType.declaringClass ?: run { noteFailure("api_missing", id); return null }
        val builderType = Class.forName(argsType.name + "\$Builder")
        LayerCaptureApi(
            apiName = api.simpleName,
            builderCtor = builderType.getConstructor(SurfaceControl::class.java),
            setSourceCrop = builderType.getMethod("setSourceCrop", Rect::class.java),
            setFrameScale = builderType.getMethod("setFrameScale", Float::class.javaPrimitiveType),
            captureLayers = api.getMethod("captureLayers", argsType),
        ).also { cachedLayerCaptureApi = it }
    }

    private fun captureLayers(id: Int, plan: InstrumentMapCapture, uid: Int, source: CarWithMapIdentity?): Bitmap? {
        val (wmBinder, wm, mirrorDisplay) = windowManagerAndMirrorMethod()
        val api = layerCaptureApi(id) ?: return null
        val crop = Rect(plan.left, plan.top, plan.left + plan.width, plan.top + plan.height)
        fun captureFromMirror(mirror: SurfaceControl): Any? {
            val builder = api.builderCtor.newInstance(mirror)
            api.setSourceCrop.invoke(builder, crop)
            api.setFrameScale.invoke(builder, plan.scale)
            val args = filteredArgs(builder, uid)
            return api.captureLayers.invoke(null, args)
        }
        val key = MirrorKey(
            displayId = id,
            uniqueId = source?.uniqueId,
            windowToken = source?.windowToken,
            ownerPackage = source?.ownerPackage,
            wmBinder = wmBinder,
            carPlusHostToken = source?.carPlusHostToken,
        )
        var mirrorFailed = false
        val shot = mirrorCache.capture(
            key = key,
            isValid = { it.isValid },
            create = {
                val mirror = SurfaceControl::class.java.getConstructor().newInstance()
                val created = try {
                    mirrorDisplay.invoke(wm, id, mirror)
                } catch (error: Throwable) {
                    runCatching { mirror.release() }
                    throw error
                }
                if (created != true || !mirror.isValid) {
                    runCatching { mirror.release() }
                    mirrorFailed = true
                    noteFailure("mirror_failed", id)
                    null
                } else mirror
            },
            release = { it.release() },
            captureOnce = { mirror -> captureFromMirror(mirror) },
            captureFresh = { mirror -> captureLatchedMirror { captureFromMirror(mirror) } },
        ) ?: run {
            if (!mirrorFailed) noteFailure("capture_null", id, "api=${api.apiName}")
            return null
        }
        val shotType = shot.javaClass
        val buffer = shotType.getMethod("getHardwareBuffer").invoke(shot) as? HardwareBuffer ?: run {
            noteFailure("buffer_null", id)
            return null
        }
        buffer.use {
            if (!plan.accepts(buffer.width, buffer.height)) {
                noteFailure("buffer_size", id, "${buffer.width}x${buffer.height}")
                return null
            }
            if (shotType.getMethod("containsSecureLayers").invoke(shot) != false) {
                noteFailure("secure_layer", id)
                return null
            }
            val image = shotType.getMethod("asBitmap").invoke(shot) as? Bitmap ?: run {
                noteFailure("bitmap_null", id)
                return null
            }
            try { return image.copy(Bitmap.Config.ARGB_8888, false) } finally { image.recycle() }
        }
    }

    // WMS returns the mirror before SurfaceFlinger commits its layers. Keep the same
    // mirror and UID-filtered arguments. A non-null shot still undergoes all checks.
    internal inline fun <T> captureLatchedMirror(waitForCommit: () -> Unit = { Thread.sleep(40) }, capture: () -> T?): T? {
        capture()?.let { return it }
        waitForCommit()
        return capture()
    }

    internal fun filteredArgs(builder: Any, uid: Int, policyValues: () -> Class<*> = {
        Class.forName("android.window.ScreenCapture\$ScreenCaptureParams")
    }): Any {
        require(uid >= android.os.Process.FIRST_APPLICATION_UID)
        val type = builder.javaClass
        type.getMethod("setUid", Long::class.javaPrimitiveType).invoke(builder, uid.toLong())
        val legacy = try { type.getMethod("setCaptureSecureLayers", Boolean::class.javaPrimitiveType) }
            catch (_: NoSuchMethodException) { null }
        if (legacy != null) legacy.invoke(builder, false)
        else {
            val policy = policyValues()
            type.getMethod("setSecureContentPolicy", Int::class.javaPrimitiveType).invoke(builder,
                policy.getField("SECURE_CONTENT_POLICY_REDACT").getInt(null))
            type.getMethod("setProtectedContentPolicy", Int::class.javaPrimitiveType).invoke(builder,
                policy.getField("PROTECTED_CONTENT_POLICY_REDACT").getInt(null))
        }
        return type.getMethod("build").invoke(builder)
    }
}
