package io.github.hypercar.shizuku.server

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.util.Log
import io.github.hypercar.BuildConfig
import io.github.hypercar.shizuku.InternalShellProvider
import io.github.hypercar.shizuku.ShellBrokerHub
import kotlin.system.exitProcess

/**
 * 独立子 `app_process` 入口：承载 [io.github.hypercar.spike.SpikeShellService]。
 *
 * 1. 宿主包名硬编码为 [BuildConfig.APPLICATION_ID]，拒绝通过参数覆写；
 * 2. 启动参数已通过 `-Djava.library.path` 注入应用 `nativeLibraryDir` 与 APK 内 `arm64-v8a` 库路径，
 *    保证 `ShellCallAudio` 等调用 `libhypercar_core.so` JNI 不静默回退；
 * 3. `attachUserService` 挂载失败（Provider 返回 `attached != true`）时立即退出，绝不空转滞留。
 */
object CockpitUserServiceMain {
    private const val TAG = "CockpitUserServiceMain"

    @JvmStatic
    fun main(args: Array<String>) {
        val parsed = parseArgs(args)
        val pkg = BuildConfig.APPLICATION_ID
        val className = parsed["--class"] ?: run {
            Log.e(TAG, "missing --class")
            exitProcess(2)
        }
        val tag = parsed["--tag"].orEmpty()
        val token = parsed["--token"] ?: run {
            Log.e(TAG, "missing --token")
            exitProcess(2)
        }
        val callerUid = parsed["--uid"]?.toIntOrNull()?.takeIf { it >= 0 } ?: run {
            Log.e(TAG, "missing or invalid --uid")
            exitProcess(2)
        }
        val versionCode = parsed["--ver"]?.toIntOrNull() ?: 0
        val userId = callerUid / 100_000

        try {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            val identity = BinderDeliveryCompat.resolveAppIdentity(pkg, userId)
            if (identity == null || identity.uid != callerUid) {
                Log.e(TAG, "identity verification failed userId=$userId expectedUid=$callerUid actualUid=${identity?.uid}")
                exitProcess(4)
            }
            verifyNativeLibrarySearchPath()
            val appContext = createHostPackageContext(pkg, callerUid)
            val serviceBinder = instantiateUserService(className, appContext)
            val authority = pkg + InternalShellProvider.AUTHORITY_SUFFIX
            val extras = Bundle().apply {
                putBinder(ShellBrokerHub.EXTRA_BINDER, serviceBinder)
                putString(ShellBrokerHub.EXTRA_USER_SERVICE_TAG, tag)
                putString(ShellBrokerHub.EXTRA_USER_SERVICE_TOKEN, token)
                putInt(ShellBrokerHub.EXTRA_VERSION_CODE, versionCode)
            }
            var attached = false
            for (attempt in 1..4) {
                val reply = runCatching {
                    BinderDeliveryCompat.callProvider(
                        authority = authority,
                        userId = userId,
                        method = InternalShellProvider.METHOD_ATTACH_USER_SERVICE,
                        arg = token,
                        extras = extras,
                    )
                }.onFailure {
                    Log.w(TAG, "attachUserService attempt=$attempt tag=$tag err=${it.javaClass.simpleName}: ${it.message}")
                }.getOrNull()
                if (reply?.getBoolean(InternalShellProvider.EXTRA_ATTACHED, false) == true) {
                    attached = true
                    break
                }
                Thread.sleep(250L * attempt)
            }
            if (!attached) {
                Log.e(TAG, "failed to attach user service tag=$tag userId=$userId pid=${Process.myPid()}, exiting")
                exitProcess(3)
            }
            Log.i(TAG, "user service attached tag=$tag userId=$userId pid=${Process.myPid()} uid=${Process.myUid()}")
            Looper.loop()
        } catch (t: Throwable) {
            Log.e(TAG, "fatal error in CockpitUserServiceMain tag=$tag err=${t.javaClass.simpleName}: ${t.message}", t)
            exitProcess(1)
        }
    }

    /** 核查 `java.library.path` 与 `libhypercar_core.so` 可达性（仅诊断告警，不阻断非 JNI 能力）。 */
    private fun verifyNativeLibrarySearchPath() {
        val libPath = System.getProperty("java.library.path").orEmpty()
        val loaded = runCatching {
            System.loadLibrary("hypercar_core")
            true
        }.onFailure {
            Log.w(TAG, "JNI precheck failed libPath=$libPath err=${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
        Log.i(TAG, "JNI precheck loaded=$loaded libPath=$libPath")
    }

    private fun createHostPackageContext(packageName: String, callerUid: Int): Context? = runCatching {
        val atClass = Class.forName("android.app.ActivityThread")
        val thread = atClass.getMethod("systemMain").invoke(null)
        val systemContext = atClass.getMethod("getSystemContext").invoke(thread) as Context
        val userHandle = UserHandle.getUserHandleForUid(callerUid)
        Context::class.java.getMethod(
            "createPackageContextAsUser",
            String::class.java,
            Int::class.javaPrimitiveType,
            UserHandle::class.java,
        ).invoke(systemContext, packageName, 0, userHandle) as Context
    }.onFailure {
        Log.w(TAG, "createHostPackageContext fallback to null err=${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    private fun instantiateUserService(className: String, appContext: Context?): IBinder {
        val clazz = Class.forName(className)
        val instance = try {
            clazz.getConstructor(Context::class.java).newInstance(appContext)
        } catch (_: NoSuchMethodException) {
            clazz.getDeclaredConstructor().newInstance()
        }
        return instance as? IBinder
            ?: error("UserService $className is not an IBinder")
    }

    private fun parseArgs(args: Array<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (a in args) {
            val eq = a.indexOf('=')
            if (eq > 0) out[a.substring(0, eq)] = a.substring(eq + 1)
        }
        return out
    }
}
