package io.github.cockpit.autowake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.cockpit.session.CockpitRepo
import io.github.cockpit.settings.SettingsStore

/**
 * 监听系统时间、时区变更与开机完成：
 * - 开机完成时仅重新登记自动连接免打扰/恢复闹钟，不冷拉前台服务（遵守 Android 14+ 开机 FGS 限制）；
 * - 用户手动修改系统时间或切换时区时，立即重算免打扰待机状态与下一切换闹钟。
 */
class QuietHoursClockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val app = context.applicationContext
        if (!SettingsStore.autoConnect) return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                CockpitRepo.rescheduleAutomaticAlarms(app)
            }
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            -> {
                val result = goAsync()
                CockpitRepo.onClockOrTimezoneChanged(app).invokeOnCompletion { result.finish() }
            }
        }
    }
}
