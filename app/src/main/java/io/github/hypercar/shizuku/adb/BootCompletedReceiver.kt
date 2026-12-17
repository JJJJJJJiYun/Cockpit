package io.github.hypercar.shizuku.adb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机完成广播接收器：
 * 手机重启解锁后检查是否曾配对内置 UID 2000 引擎且当前未启动，
 * 命中时发送低打扰待唤醒通知并刷新控制中心快捷磁贴。
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        EngineWakeReminder.onBootCompleted(context.applicationContext)
    }
}
