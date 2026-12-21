package io.github.cockpit.shizuku.server

import android.content.AttributionSource
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.util.Log
import java.io.File
import java.lang.reflect.Method

/** 经系统 PackageManager 按目标用户核验后的宿主安装身份。 */
internal data class VerifiedAppIdentity(
    val packageName: String,
    val userId: Int,
    val uid: Int,
    val sourceDir: String,
    val nativeLibraryDir: String?,
) {
    /** 构造供子 `app_process` 使用的 `java.library.path`，同时覆盖解压目录与 APK 内未压缩 arm64 库。 */
    fun buildNativeLibraryPath(): String {
        val paths = LinkedHashSet<String>()
        nativeLibraryDir?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
        if (sourceDir.isNotBlank()) {
            paths.add("$sourceDir!/lib/arm64-v8a")
        }
        return paths.joinToString(File.pathSeparator)
    }
}

/**
 * 供 UID 2000 `app_process` 进程使用的系统跨进程调用兼容层（Android 12+ / minSdk 31）：
 * 1. 按目标 `userId` 查询 `IPackageManager.getApplicationInfo(pkg, flags, userId)` 核验真实 UID 与 APK/SO 路径；
 * 2. 通过 `IActivityManager.getContentProviderExternal(name, userId, null, tag)` + `try/finally`
 *    保证任何异常路径都能释放外部 Provider 引用计数；
 * 3. 按精确 `targetUid` 判断目标用户进程是否存活，杜绝跨用户串号。
 */
internal object BinderDeliveryCompat {
    private const val TAG = "CockpitShellServer"

    private data class AmApi(
        val am: Any,
        val getProviderExternal: Method,
        val removeProviderExternal: Method?,
        val getRunningAppProcesses: Method?,
    )

    private data class PmApi(
        val pm: Any,
        val getApplicationInfoLong: Method?,
        val getApplicationInfoInt: Method?,
    )

    @Volatile
    private var cachedAm: AmApi? = null

    @Volatile
    private var cachedPm: PmApi? = null

    private fun activityManager(): AmApi {
        cachedAm?.let { return it }
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "activity") as? IBinder
            ?: error("ServiceManager.getService(activity) returned null")
        val stub = Class.forName("android.app.IActivityManager\$Stub")
        val am = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: error("IActivityManager.Stub.asInterface returned null")
        val amClass = am.javaClass
        val getExt = amClass.getMethod(
            "getContentProviderExternal",
            String::class.java,
            Int::class.javaPrimitiveType,
            IBinder::class.java,
            String::class.java,
        )
        val removeExt = runCatching {
            amClass.getMethod(
                "removeContentProviderExternalAsUser",
                String::class.java,
                IBinder::class.java,
                Int::class.javaPrimitiveType,
            )
        }.getOrElse {
            runCatching {
                amClass.getMethod("removeContentProviderExternal", String::class.java, IBinder::class.java)
            }.getOrNull()
        }
        val runningProcs = runCatching {
            amClass.getMethod("getRunningAppProcesses")
        }.getOrNull()
        return AmApi(am, getExt, removeExt, runningProcs).also { cachedAm = it }
    }

    private fun packageManager(): PmApi {
        cachedPm?.let { return it }
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "package") as? IBinder
            ?: error("ServiceManager.getService(package) returned null")
        val stub = Class.forName("android.content.pm.IPackageManager\$Stub")
        val pm = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: error("IPackageManager.Stub.asInterface returned null")
        val pmClass = pm.javaClass
        // Android 13+ (API 33+) uses long flags; Android 12 (API 31-32) uses int flags.
        val longMethod = runCatching {
            pmClass.getMethod(
                "getApplicationInfo",
                String::class.java,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        val intMethod = runCatching {
            pmClass.getMethod(
                "getApplicationInfo",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        return PmApi(pm, longMethod, intMethod).also { cachedPm = it }
    }

    /**
     * 按目标用户编号 `userId` 向系统 `IPackageManager` 反查固定宿主包名的安装身份。
     * 严格要求 APK 路径存在且所属用户与 `userId` 一致，失败返回 `null`（fail-closed）。
     */
    fun resolveAppIdentity(packageName: String, userId: Int): VerifiedAppIdentity? = runCatching {
        if (userId < 0) return null
        val api = packageManager()
        val info = (when {
            api.getApplicationInfoLong != null -> api.getApplicationInfoLong.invoke(api.pm, packageName, 0L, userId)
            api.getApplicationInfoInt != null -> api.getApplicationInfoInt.invoke(api.pm, packageName, 0, userId)
            else -> null
        }) as? ApplicationInfo ?: return null
        val sourceDir = info.sourceDir?.takeIf { it.isNotBlank() && File(it).let { f -> f.exists() && f.canRead() } } ?: return null
        if (info.uid / 100_000 != userId) return null
        VerifiedAppIdentity(
            packageName = packageName,
            userId = userId,
            uid = info.uid,
            sourceDir = sourceDir,
            nativeLibraryDir = info.nativeLibraryDir?.takeIf { it.isNotBlank() },
        )
    }.onFailure {
        Log.w(TAG, "resolveAppIdentity failed pkg=$packageName userId=$userId err=${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /** 严格按完整目标 UID 检查进程是否正在运行（禁止仅按包名匹配以防跨用户误判）。 */
    fun isAppProcessRunning(targetUid: Int): Boolean {
        val api = runCatching { activityManager() }.getOrNull() ?: return false
        val method = api.getRunningAppProcesses ?: return false
        val list = runCatching { method.invoke(api.am) as? List<*> }.getOrNull() ?: return false
        for (item in list) {
            if (item == null) continue
            val itemUid = runCatching { item.javaClass.getField("uid").getInt(item) }.getOrNull()
            if (itemUid == targetUid) return true
        }
        return false
    }

    /** 尝试为目标用户应用申请短暂后台省电豁免（防止 ColorOS 延迟唤起 Provider）。 */
    fun grantTempPowerWhitelist(packageName: String, userId: Int) {
        runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "deviceidle") as? IBinder
                ?: return
            val stub = Class.forName("android.os.IDeviceIdleController\$Stub")
            val controller = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return
            val method = controller.javaClass.getMethod(
                "addPowerSaveTempWhitelistApp",
                String::class.java,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            // PowerExemptionManager.REASON_SHELL = 316
            method.invoke(controller, packageName, 30_000L, userId, 316, "shell")
        }
    }

    /**
     * 调用目标应用的 `InternalShellProvider.call(method, arg, extras)` 并返回应答 Bundle。
     * 获取外部引用后立即进入 `try/finally`，确保任何反射/通信异常路径都能成对释放引用计数。
     */
    fun callProvider(
        authority: String,
        userId: Int,
        method: String,
        arg: String?,
        extras: Bundle,
    ): Bundle? {
        val api = activityManager()
        val remove = api.removeProviderExternal ?: run {
            Log.e(TAG, "callProvider refused: removeContentProviderExternal method unavailable")
            return null
        }
        val holder = api.getProviderExternal.invoke(api.am, authority, userId, null, authority) ?: return null
        try {
            val provider = holder.javaClass.getField("provider").get(holder) ?: return null
            val providerBinder = provider.javaClass.getMethod("asBinder").invoke(provider) as? IBinder
            if (providerBinder == null || !providerBinder.pingBinder()) {
                Log.w(TAG, "provider binder dead authority=$authority userId=$userId method=$method")
                return null
            }
            val callingPkg = if (Process.myUid() == Process.SHELL_UID) "com.android.shell" else null
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val attr = AttributionSource.Builder(Process.myUid())
                    .setPackageName(callingPkg)
                    .build()
                val callMethod = provider.javaClass.getMethod(
                    "call",
                    AttributionSource::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Bundle::class.java,
                )
                callMethod.invoke(provider, attr, authority, method, arg, extras) as? Bundle
            } else {
                val callMethod = provider.javaClass.getMethod(
                    "call",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Bundle::class.java,
                )
                callMethod.invoke(provider, callingPkg, null, authority, method, arg, extras) as? Bundle
            }
        } finally {
            runCatching {
                if (remove.parameterCount == 3) {
                    remove.invoke(api.am, authority, null, userId)
                } else {
                    remove.invoke(api.am, authority, null)
                }
            }.onFailure {
                Log.w(TAG, "removeProviderExternal failed authority=$authority userId=$userId err=${it.javaClass.simpleName}")
            }
        }
    }
}
