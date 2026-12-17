package io.github.hypercar.shizuku.adb

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.shizuku.ShellBrokerHub
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * 系统控制中心快捷磁贴（Active Quick Settings Tile）：
 * - 清单声明 `ACTIVE_TILE=true`，配合 [TileService.requestListeningState] 主动刷新状态；
 * - 监听期间同时订阅授权状态与忙碌状态，展开控制中心时也能即时同步；
 * - 全部敏感点击动作经 [unlockAndRun] 要求先解锁，杜绝锁屏触发 UID 2000 守护进程。
 */
class EngineQuickTileService : TileService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listenScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        EngineWakeReminder.init(applicationContext)
        ShizukuTools.refresh(applicationContext)
        refreshTile()
        observeJob?.cancel()
        observeJob = listenScope.launch {
            merge(
                ShizukuTools.status,
                ShellBrokerHub.activeKind,
                EngineWakeReminder.quickWakeBusy,
                LocalAdbManager.progress,
            ).collect {
                refreshTile()
            }
        }
    }

    override fun onStopListening() {
        observeJob?.cancel()
        observeJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun {
            EngineWakeReminder.init(applicationContext)
            ShizukuTools.refresh(applicationContext)
            val authorizedReady = ShizukuTools.isReady
            val paired = SettingsStore.internalAdbPaired
            val busy = isWakeBusy()

            when {
                busy -> refreshTile()
                !authorizedReady && paired -> {
                    EngineWakeReminder.triggerQuickWake(applicationContext) {
                        mainHandler.post { runCatching { refreshTile() } }
                    }
                    refreshTile()
                }
                else -> {
                    openActivitySafely(EngineWakeReminder.openEngineSettingsIntent(applicationContext))
                }
            }
        }
    }

    private fun isWakeBusy(): Boolean = EngineWakeReminder.quickWakeBusy.value ||
        LocalAdbManager.progress.value.phase == InternalShellPhase.Starting ||
        LocalAdbManager.progress.value.phase == InternalShellPhase.Pairing

    private fun refreshTile() {
        val tile = qsTile ?: return
        val ui = EngineWakeReminderPolicy.resolveTileState(
            brokerKind = ShellBrokerHub.activeKind.value,
            isAuthorizedReady = ShizukuTools.isReady,
            internalAdbPaired = SettingsStore.internalAdbPaired,
            isBusy = isWakeBusy(),
        )
        tile.state = when (ui.kind) {
            EngineTileKind.ACTIVE -> Tile.STATE_ACTIVE
            EngineTileKind.BUSY -> Tile.STATE_UNAVAILABLE
            EngineTileKind.INACTIVE -> Tile.STATE_INACTIVE
        }
        tile.label = ui.label
        tile.subtitle = ui.subtitle
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openActivitySafely(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                207054,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
