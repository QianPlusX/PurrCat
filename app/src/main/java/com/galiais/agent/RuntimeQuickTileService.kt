package com.galiais.agent

import com.galiais.sol.SolAction
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.galiais.agent.engine.RuntimeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 系统控制中心快捷磁贴：
 * - 声明 ACTIVE_TILE 并结合监听周期实时订阅运行状态；
 * - 运行中点击停止运行环境与 Agent（开启待命常驻时切入待命态）；
 * - 待命中 / 已停止点击立即拉起运行环境与 Agent。
 */
class RuntimeQuickTileService : TileService() {

    private var listenScope: CoroutineScope? = null
    private var collectJob: Job? = null
    private var displayedRevision: Long? = null

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, RuntimeQuickTileService::class.java))
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        val app = applicationContext as? GaliaisApplication
        if (app == null) {
            syncTileState(null)
            return
        }
        collectJob?.cancel()
        val scope = listenScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { listenScope = it }
        collectJob = scope.launch {
            app.runtime.snapshot.collectLatest { snap ->
                syncTileState(snap)
            }
        }
    }

    override fun onStopListening() {
        collectJob?.cancel()
        collectJob = null
        listenScope?.cancel()
        listenScope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val app = applicationContext as? GaliaisApplication ?: return
        val snap = app.runtime.snapshot.value
        if (!snap.bound || snap.revision != displayedRevision) {
            syncTileState(snap)
            return
        }
        val command = when (snap.surface.action) {
            SolAction.STOP -> VmRuntimeService.STOP
            SolAction.START -> VmRuntimeService.START
            SolAction.WAIT -> return
        }
        val execute = Runnable { VmRuntimeService.surfaceAction(snap.revision, command) }
        if (isLocked) unlockAndRun(execute) else execute.run()
    }

    private fun syncTileState(snap: RuntimeSnapshot?) {
        val tile = qsTile ?: return
        val label = getString(R.string.runtime_tile_label)
        val status = snap?.takeIf { it.bound }?.surface?.label ?: "连接中"
        tile.icon = Icon.createWithResource(this, statusIcon())
        tile.label = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) label else "$label · $status"
        tile.contentDescription = "$label · $status"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = status
        tile.state = when (snap?.takeIf { it.bound }?.surface?.action) {
            SolAction.STOP -> Tile.STATE_ACTIVE
            SolAction.START -> Tile.STATE_INACTIVE
            else -> Tile.STATE_UNAVAILABLE
        }
        tile.updateTile()
        displayedRevision = snap?.takeIf { it.bound }?.revision
    }
}
