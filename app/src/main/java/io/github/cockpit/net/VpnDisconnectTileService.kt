package io.github.cockpit.net

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import io.github.cockpit.R
import io.github.cockpit.shizuku.ShizukuTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 系统控制中心「VPN 开关」快捷磁贴：
 * - 采用被动监听模式（非 ACTIVE_TILE），面板收起时零后台耗电，下拉瞬间实时检测活跃 VPN 状态；
 * - 点击强制走 [unlockAndRun] 解锁后执行，杜绝锁屏触发代理切换或强停；
 * - 当前无任何 VPN 时一键启动 FlClash；当前有任何 VPN 时不区分 App 一键关闭（无法强停时兜底跳系统 VPN 设置页）。
 */
class VpnDisconnectTileService : TileService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null
    private var busyObserveJob: Job? = null
    private var isListening: Boolean = false

    override fun onStartListening() {
        super.onStartListening()
        isListening = true
        if (!ShizukuTools.isReady) {
            ShizukuTools.refresh(applicationContext)
        }
        busyObserveJob?.cancel()
        busyObserveJob = serviceScope.launch {
            merge(VpnDisconnectController.busy, ShizukuTools.status).collect {
                if (VpnDisconnectController.busy.value) {
                    applyTile(
                        state = Tile.STATE_UNAVAILABLE,
                        subtitle = applicationContext.getString(R.string.phone_vpn_tile_working),
                    )
                } else {
                    refreshTileState()
                }
            }
        }
    }

    override fun onStopListening() {
        isListening = false
        refreshJob?.cancel()
        refreshJob = null
        busyObserveJob?.cancel()
        busyObserveJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun {
            if (VpnDisconnectController.busy.value) {
                applyTile(Tile.STATE_UNAVAILABLE, applicationContext.getString(R.string.phone_vpn_tile_working))
                return@unlockAndRun
            }
            applyTile(Tile.STATE_UNAVAILABLE, applicationContext.getString(R.string.phone_vpn_tile_working))
            val app = applicationContext
            VpnDisconnectController.appScope.launch {
                val toggleResult = VpnDisconnectController.toggleFromTile(app)
                withContext(Dispatchers.Main) {
                    handleToggleResult(toggleResult)
                    if (isListening) {
                        refreshTileState()
                    }
                }
            }
        }
    }

    private fun refreshTileState() {
        val app = applicationContext
        if (VpnDisconnectController.busy.value) {
            applyTile(Tile.STATE_UNAVAILABLE, app.getString(R.string.phone_vpn_tile_working))
            return
        }
        refreshJob?.cancel()
        refreshJob = serviceScope.launch {
            when (val snapshot = VpnDisconnectController.inspectSnapshot(app, preserveFlClash = false)) {
                is VpnInspectionSnapshot.EngineNotReady -> {
                    if (snapshot.cmActiveVpn) {
                        applyTile(Tile.STATE_ACTIVE, app.getString(R.string.phone_vpn_tile_open_settings))
                    } else if (snapshot.flClashInstalled) {
                        applyTile(Tile.STATE_INACTIVE, app.getString(R.string.phone_vpn_tile_start_flclash))
                    } else {
                        applyTile(Tile.STATE_INACTIVE, app.getString(R.string.phone_vpn_tile_none))
                    }
                }
                is VpnInspectionSnapshot.Ready -> {
                    val plan = snapshot.plan
                    when {
                        plan.targetsToStop.isNotEmpty() -> {
                            val names = snapshot.targetLabels.joinToString(" / ")
                            applyTile(Tile.STATE_ACTIVE, app.getString(R.string.phone_vpn_tile_tap_to_close, names))
                        }
                        plan.protectedEntries.isNotEmpty() -> {
                            val names = snapshot.protectedLabels.joinToString(" / ")
                            applyTile(Tile.STATE_INACTIVE, app.getString(R.string.phone_vpn_tile_kept_protected, names))
                        }
                        plan.unsupportedEntries.isNotEmpty() || plan.unidentifiableEntries.isNotEmpty() || snapshot.cmActiveVpn -> {
                            applyTile(Tile.STATE_ACTIVE, app.getString(R.string.phone_vpn_tile_open_settings))
                        }
                        snapshot.flClashInstalled -> {
                            applyTile(Tile.STATE_INACTIVE, app.getString(R.string.phone_vpn_tile_start_flclash))
                        }
                        else -> {
                            applyTile(Tile.STATE_INACTIVE, app.getString(R.string.phone_vpn_tile_none))
                        }
                    }
                }
            }
        }
    }

    private fun handleToggleResult(toggleResult: VpnTileToggleResult) {
        val app = applicationContext
        when (toggleResult) {
            is VpnTileToggleResult.Closed -> handleDisconnectResult(toggleResult.result)
            is VpnTileToggleResult.StartedFlClash -> {
                // FlClash 响应 action.START 时自身已弹出提示，Cockpit 不再重复弹 Toast。
            }
            is VpnTileToggleResult.StartFlClashViaActivity -> {
                val intent = VpnDisconnectController.buildFlClashStartIntent(app, toggleResult.packageName)
                if (intent == null || !launchActivityFromTile(intent, requestCode = 207056)) {
                    Toast.makeText(
                        app,
                        app.getString(R.string.phone_vpn_start_flclash_failed, toggleResult.label),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            is VpnTileToggleResult.FlClashNotInstalled -> {
                Toast.makeText(app, app.getString(R.string.phone_vpn_flclash_not_installed), Toast.LENGTH_SHORT).show()
            }
            is VpnTileToggleResult.Busy -> Unit
        }
    }

    private fun handleDisconnectResult(result: VpnDisconnectResult) {
        val app = applicationContext
        when (result) {
            is VpnDisconnectResult.Disconnected -> {
                if (result.suppressDuplicateTileToast) return
                val stopped = result.stoppedLabels.joinToString(" / ")
                val msg = if (result.keptProtectedLabels.isNotEmpty()) {
                    val kept = result.keptProtectedLabels.joinToString(" / ")
                    app.getString(R.string.phone_vpn_disconnect_done_with_kept, stopped, kept)
                } else {
                    app.getString(R.string.phone_vpn_disconnect_done, stopped)
                }
                Toast.makeText(app, msg, Toast.LENGTH_SHORT).show()
            }
            is VpnDisconnectResult.ProtectedOnly -> {
                val kept = result.protectedLabels.joinToString(" / ")
                Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_protected_only, kept), Toast.LENGTH_SHORT).show()
            }
            is VpnDisconnectResult.NoActiveVpn -> {
                Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_none), Toast.LENGTH_SHORT).show()
            }
            is VpnDisconnectResult.StillActiveAfterStop -> {
                val names = result.remainingLabels.joinToString(" / ")
                Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_still_active, names), Toast.LENGTH_LONG).show()
                openVpnSettingsFromTile()
            }
            is VpnDisconnectResult.EngineNotReady -> {
                if (result.cmActiveVpn) {
                    Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_engine_offline_open_settings), Toast.LENGTH_SHORT).show()
                    openVpnSettingsFromTile()
                } else {
                    Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_engine_offline_no_vpn), Toast.LENGTH_SHORT).show()
                }
            }
            is VpnDisconnectResult.UnsupportedVpn -> {
                Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_unsupported), Toast.LENGTH_LONG).show()
                openVpnSettingsFromTile()
            }
            is VpnDisconnectResult.UnknownOwner -> {
                Toast.makeText(app, app.getString(R.string.phone_vpn_disconnect_unknown_owner), Toast.LENGTH_LONG).show()
                openVpnSettingsFromTile()
            }
            is VpnDisconnectResult.Busy -> Unit
        }
    }

    private fun applyTile(state: Int, subtitle: String) {
        val tile = qsTile ?: return
        tile.state = state
        tile.label = applicationContext.getString(R.string.qs_tile_vpn_off_label)
        tile.subtitle = subtitle
        tile.updateTile()
    }

    private fun openVpnSettingsFromTile() {
        val intent = Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!launchActivityFromTile(intent, requestCode = 207055)) {
            VpnDisconnectController.openVpnSettings(applicationContext)
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchActivityFromTile(intent: Intent, requestCode: Int): Boolean {
        val collapsed = if (isListening) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val pi = PendingIntent.getActivity(
                        this,
                        requestCode,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    startActivityAndCollapse(pi)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(intent)
                }
            }.isSuccess
        } else {
            false
        }
        if (collapsed) return true
        return runCatching { applicationContext.startActivity(intent) }.isSuccess
    }
}
