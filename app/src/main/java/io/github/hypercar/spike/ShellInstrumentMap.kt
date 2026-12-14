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

/** No composed-display readback: SurfaceFlinger filters by UID during composition. */
internal object ShellInstrumentMap {
    private const val TAG = "HyperCar-InstrumentMap"
    @Volatile private var nextFailureLogAt = 0L
    @Volatile internal var lastFailure: String? = null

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
        if (!bound()) return if (trackedWindow) intArrayOf() else null
        if (pixels.size != plan.byteCount) return null
        val pkg = MapProvider.AMAP.packageName
        val pm = context.packageManager
        val uid = pm.getApplicationInfo(pkg, 0).uid
        // Shared UIDs cannot distinguish other packages' layers.
        if (uid < android.os.Process.FIRST_APPLICATION_UID || pm.getPackagesForUid(uid)?.singleOrNull() != pkg) {
            noteFailure("amap_uid", id)
            return null
        }
        val user = UserHandle::class.java.getMethod("getUserId", Int::class.javaPrimitiveType).invoke(null, uid) as Int
        var lostWindow = false
        val result = readInstrumentMap(uid, user,
            window = {
                mapWindow(context, id, source) { lostWindow = true }?.takeIf {
                    bound().also { current -> if (trackedWindow && !current) lostWindow = true }
                } ?: run { noteFailure("window_rejected", id); null }
            },
            captureUid = { ownerUid -> captureLayers(id, plan, ownerUid) },
            publish = publish@{ image ->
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
                lastFailure = null
                intArrayOf(image.width, image.height)
            }, release = Bitmap::recycle)
        return if (lostWindow) intArrayOf() else result
    }

    private fun mapWindow(context: Context, id: Int, source: CarWithMapIdentity?,
        onWindowLost: () -> Unit): io.github.hypercar.carui.InstrumentMapWindow? {
        val displays = windowDump("displays") ?: return null
        if (source != null && (source.windowToken != null || source.ownerPackage in StartupRequirements.SYSTEM_MAP_PACKAGES)) {
            if (source.id != id) return null
            return ShellCarWithMap.currentSystemWindow(context, source, displays, onWindowLost)
        }
        val allowPhoneMap = source?.carPlusOwner == true
        var cachedWindows: List<String>? = null
        fun windows(): List<String>? = cachedWindows ?: windowDump("windows")?.also { cachedWindows = it }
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
    }

    internal fun windowDump(section: String): List<String>? {
        val process = ProcessBuilder("/system/bin/timeout", "2", "/system/bin/dumpsys", "-t", "1", "window", section)
            .redirectErrorStream(true).start()
        return try {
            val lines = process.inputStream.bufferedReader().use { it.readLines() }
            lines.takeIf { process.waitFor() == 0 }
        } finally { process.destroy() }
    }

    private fun captureLayers(id: Int, plan: InstrumentMapCapture, uid: Int): Bitmap? {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "window") as IBinder
        val windowApi = Class.forName("android.view.IWindowManager")
        val wm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
        val surfaceType = SurfaceControl::class.java
        val mirror = surfaceType.getConstructor().newInstance()
        try {
            val created = windowApi.getMethod("mirrorDisplay", Int::class.javaPrimitiveType, surfaceType)
                .invoke(wm, id, mirror)
            if (created != true || !mirror.isValid) {
                noteFailure("mirror_failed", id)
                return null
            }
            val argsType = if (Build.VERSION.SDK_INT < 34) Class.forName("android.view.SurfaceControl\$LayerCaptureArgs")
                else try { Class.forName("android.window.ScreenCaptureInternal\$LayerCaptureArgs") }
                catch (_: ClassNotFoundException) { Class.forName("android.window.ScreenCapture\$LayerCaptureArgs") }
            val api = argsType.declaringClass ?: run { noteFailure("api_missing", id); return null }
            val builderType = Class.forName(argsType.name + "\$Builder")
            val builder = builderType.getConstructor(surfaceType).newInstance(mirror)
            val crop = Rect(plan.left, plan.top, plan.left + plan.width, plan.top + plan.height)
            builderType.getMethod("setSourceCrop", Rect::class.java).invoke(builder, crop)
            builderType.getMethod("setFrameScale", Float::class.javaPrimitiveType).invoke(builder, plan.scale)
            val args = filteredArgs(builder, uid)
            val capture = api.getMethod("captureLayers", argsType)
            val shot = captureLatchedMirror { capture.invoke(null, args) } ?: run {
                noteFailure("capture_null", id, "api=${api.simpleName}")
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
        } finally { mirror.release() }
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
