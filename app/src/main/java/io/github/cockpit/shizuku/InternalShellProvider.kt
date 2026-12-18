package io.github.cockpit.shizuku

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log

/**
 * 内置 UID 2000 Shell Binder 接收端。
 *
 * 安全边界：
 * 1. 清单声明 `INTERACT_ACROSS_USERS_FULL` 拦截普通第三方应用；
 * 2. [call] 入口二次硬校验 `Binder.getCallingUid()` 必须为 `SHELL_UID (2000)` 或 `ROOT_UID (0)`。
 */
class InternalShellProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val callingUid = Binder.getCallingUid()
        if (callingUid != Process.SHELL_UID && callingUid != Process.ROOT_UID) {
            Log.w(TAG, "拒绝非特权 UID 调用 InternalShellProvider: uid=$callingUid method=$method")
            throw SecurityException("InternalShellProvider only accepts shell/root callers")
        }
        if (extras == null) return null
        return when (method) {
            METHOD_DELIVER_BINDER -> {
                val binder = extras.getBinder(ShellBrokerHub.EXTRA_BINDER) ?: return null
                val pid = extras.getInt(ShellBrokerHub.EXTRA_PID, -1)
                val versionCode = extras.getInt(ShellBrokerHub.EXTRA_VERSION_CODE, 0)
                val protocolVersion = extras.getInt(ShellBrokerHub.EXTRA_IPC_PROTOCOL_VERSION, 0)
                val clientToken = ShellBrokerHub.onBuiltInBinderReceived(binder, pid, versionCode, protocolVersion)
                    ?: return null
                Bundle().apply {
                    putBinder(ShellBrokerHub.EXTRA_CLIENT_TOKEN, clientToken)
                }
            }

            METHOD_ATTACH_USER_SERVICE -> {
                val serviceBinder = extras.getBinder(ShellBrokerHub.EXTRA_BINDER) ?: return null
                val token = arg ?: extras.getString(ShellBrokerHub.EXTRA_USER_SERVICE_TOKEN) ?: return null
                val tag = extras.getString(ShellBrokerHub.EXTRA_USER_SERVICE_TAG).orEmpty()
                val versionCode = extras.getInt(ShellBrokerHub.EXTRA_VERSION_CODE, 0)
                val attached = ShellBrokerHub.onUserServiceAttached(token, tag, serviceBinder, versionCode)
                Bundle().apply {
                    putBoolean(EXTRA_ATTACHED, attached)
                }
            }

            else -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val TAG = "InternalShellProvider"
        const val AUTHORITY_SUFFIX = ".internal_shell"
        const val METHOD_DELIVER_BINDER = "deliverBinder"
        const val METHOD_ATTACH_USER_SERVICE = "attachUserService"
        const val EXTRA_ATTACHED = "attached"
    }
}
