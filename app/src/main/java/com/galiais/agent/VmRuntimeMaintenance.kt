package com.galiais.agent

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.VmRuntimeService.Companion.CHANNEL
import com.galiais.agent.VmRuntimeService.Companion.EXIT_STANDBY
import com.galiais.agent.VmRuntimeService.Companion.EXTRA_DELETE_CACHE
import com.galiais.agent.VmRuntimeService.Companion.EXTRA_MODE
import com.galiais.agent.VmRuntimeService.Companion.EXTRA_OPERATION
import com.galiais.agent.VmRuntimeService.Companion.EXTRA_RESTART
import com.galiais.agent.VmRuntimeService.Companion.EXTRA_SURFACE_REVISION
import com.galiais.agent.VmRuntimeService.Companion.OP_DELETE_ALL
import com.galiais.agent.VmRuntimeService.Companion.OP_RESET_VM
import com.galiais.agent.VmRuntimeService.Companion.OP_RESTORE_LEGACY
import com.galiais.agent.VmRuntimeService.Companion.START
import com.galiais.agent.VmRuntimeService.Companion.STOP
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.system.Os
import com.galiais.agent.engine.Decision
import com.galiais.agent.engine.nativeProfileMuxChannel
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.island.DynamicIslandNotificationAdapter
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.WorkspaceArchive
import org.json.JSONObject
import java.io.File
import java.io.Reader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.galiais.sol.SolAction
import com.galiais.sol.SolOperation
import com.galiais.sol.SolPhase
import com.galiais.sol.SolRequestGate
import com.galiais.sol.SolRuntime
import com.galiais.sol.SolTokens

internal fun VmRuntimeService.requestMaintenance(intent: Intent) {
    val operation = intent.getStringExtra(EXTRA_OPERATION)
    if (operation !in setOf(OP_RESET_VM, OP_DELETE_ALL, OP_RESTORE_LEGACY)) {
        if (!busy) stopSelf()
        return
    }
    if (maintaining || pendingMaintenance != null) return
    if (operation == OP_RESET_VM || operation == OP_RESTORE_LEGACY) {
        val requestedMode = intent.getStringExtra(EXTRA_MODE) ?: settings.effectiveRuntimeMode
        if (state != "ready" || agentHub == null || requestedMode != activeMode) {
            update(state, "请先启动所选模式的环境，完成项目备份后才能重置", progress = progress)
            if (!busy) stopSelf()
            return
        }
        val repo = (application as GaliaisApplication).conversations
        if (repo.conversations.value.values.any { it.running } || repo.requests.value.isNotEmpty()) {
            update("ready", "请先结束运行中的任务并处理审批，再重置工作区", progress = 1f)
            return
        }
    }
    if (!startForegroundSafely("正在准备维护本地运行环境")) {
        update(state, "系统当前限制在后台启动维护服务，请打开应用后重试", progress = progress)
        if (!busy) stopSelf()
        return
    }
    if (operation == OP_RESTORE_LEGACY) {
        val connection = agentHub ?: return
        val mode = activeMode
        maintaining = true
        update("backing-up", "正在恢复旧版项目备份，已有文件将保留", progress = null, operation = SolOperation.RESTORE)
        worker.execute {
            val error = try { WorkspaceArchive.restoreLegacyBackup(this, connection, mode); null }
                catch (failure: Exception) { failure.message ?: "恢复旧版备份失败" }
            main.post {
                maintaining = false
                if (destroyed.get()) stopRuntime("运行环境服务已结束", killDaemons = !settings.keepRuntimeOnExit)
                else update("ready", error ?: "旧版项目备份已恢复到当前模式，已有文件保持不变", progress = 1f)
            }
        }
        return
    }
    if (busy) {
        pendingMaintenance = intent
        val activeHub = if (operation == OP_RESET_VM && state == "ready") agentHub else null
        if (activeHub != null) {
            resetBackupReady = false
            update("backing-up", "正在备份项目，完成后重置", progress = null, operation = SolOperation.BACKUP)
            Thread({
                try {
                    WorkspaceArchive.backupBeforeVmReset(this, activeHub, settings.projects, activeMode)
                    if (pendingMaintenance === intent) {
                        resetBackupReady = true
                        stopRuntime(null, killDaemons = true)
                    }
                } catch (error: Exception) {
                    main.post {
                        if (pendingMaintenance === intent) {
                            pendingMaintenance = null
                            update("ready", "备份失败，已取消重置：${error.message}", progress = 1f)
                        }
                    }
                }
            }, "backup-before-reset").start()
        } else {
            stopRuntime(null, killDaemons = true)
        }
    } else runMaintenance(intent)
}

internal fun VmRuntimeService.runMaintenance(intent: Intent) {
    val operation = intent.getStringExtra(EXTRA_OPERATION)
    val deleteCache = intent.getBooleanExtra(EXTRA_DELETE_CACHE, false)
    val restart = intent.getBooleanExtra(EXTRA_RESTART, false)
    val mode = intent.getStringExtra(EXTRA_MODE) ?: settings.effectiveRuntimeMode
    activeMode = mode
    busy = true; maintaining = true; firstTimeSetup = false
    if (!startForegroundSafely("正在维护本地运行环境")) {
        maintaining = false; busy = false
        update("error", "系统当前限制在后台启动维护服务，请打开应用后重试", progress = null, step = 0, label = "")
        stopSelf()
        return
    }
    acquireStartupWakeLock("GALIAIS:maintenance")
    update("maintenance", if (operation == OP_RESET_VM) "正在重置工作区与会话记录" else "正在删除本地 Linux 环境", progress = null,
        operation = if (operation == OP_RESET_VM) SolOperation.RESET else SolOperation.DELETE)
    worker.execute {
        var failure: String? = null
        try {
            val linux = LinuxRuntime(this, mode)
            if (linux.ready && (daemonPresent(mode) || linux.hasAnyMuxArtifacts())) {
                update("maintenance", "正在停止后台引擎", progress = null)
                stopMuxDaemons(mode)
            }
            val control = RunControl()
            if (operation == OP_RESET_VM) {
                check(resetBackupReady) { "项目备份未完成，已取消重置" }
                resetBackupReady = false
                check(linux.ready) { "尚未安装 Linux 环境，无需重置工作区" }
                linux.resetVm(control) { update("maintenance", it, progress = null) }
            } else {
                if (mode == RUNTIME_MODE_ROOT) runCatching { stopPowerGuardSerialized() }
                linux.deleteEnvironment(deleteCache, control) { update("maintenance", it, progress = null) }
                File(filesDir, if (mode == RUNTIME_MODE_PROOT) "vm-proot-daemon.err" else "vm-daemon.err").delete()
                runCatching { File(filesDir, "runtime-target.state").writeText("stopped\n", Charsets.UTF_8) }
            }
        } catch (error: Exception) { failure = error.message ?: "维护操作失败" }
        main.post {
            maintaining = false; busy = false
            if (failure == null && restart && !destroyed.get()) {
                update("stopped", "维护完成，正在启动运行环境", progress = null)
                beginRun(mode)
                return@post
            }
            releaseStartupWakeLock()
            val done = if (operation == OP_RESET_VM) "工作区与会话已重置，下次启动将恢复项目备份" else
                "运行环境已删除，下次启动时将重新安装"
            update(if (failure == null) "stopped" else "error", failure ?: done, progress = null, step = 0, label = "")
            stopForeground(if (failure == null) Service.STOP_FOREGROUND_REMOVE else Service.STOP_FOREGROUND_DETACH)
            stopSelf()
        }
    }
}

internal fun VmRuntimeService.notification(text: String): Notification {
    val (surface, revision) = synchronized(this) {
        SolRuntime(SolPhase.of(state), surfaceOperation) to surfaceRevision
    }
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    // Android ignores extras when matching PendingIntents. Give each transition its own
    // identity so a retained action can never acquire the next runtime's revision.
    fun action(command: String): PendingIntent = PendingIntent.getBroadcast(
        this,
        0,
        Intent(this, VmRuntimeActionReceiver::class.java).setAction(command)
            .setData(android.net.Uri.fromParts("purrcat-runtime", revision.toString(), null))
            .putExtra(EXTRA_SURFACE_REVISION, revision),
        PendingIntent.FLAG_IMMUTABLE,
    )
    val isStandby = surface.phase == SolPhase.STANDBY
    val title = "$APP_NAME · ${surface.label}"
    val builder = Notification.Builder(this, CHANNEL).setSmallIcon(statusIcon())
        .setColor(when (surface.phase) {
            SolPhase.READY -> SolTokens.ISLAND_SUCCESS
            SolPhase.ERROR -> SolTokens.ISLAND_DANGER
            else -> SolTokens.ISLAND_INFO
        })
        .setContentTitle(title)
        .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
        .setContentIntent(open).setOngoing(busy || isStandby).setShowWhen(false)
    val p = progress
    if (p != null && state in setOf("preparing", "downloading", "starting-vm", "starting-engine")) {
        builder.setProgress(100, (p.coerceIn(0f, 1f) * 100).toInt(), false)
    }
    if (isStandby) {
        builder.addAction(Notification.Action.Builder(null, "启动运行环境", action(START)).build())
        builder.addAction(Notification.Action.Builder(null, "退出常驻", action(EXIT_STANDBY)).build())
    } else if (!maintaining && surface.action == SolAction.STOP) {
        builder.addAction(Notification.Action.Builder(null, "停止运行环境", action(STOP)).build())
    }
    return builder.build()
}

internal fun pendingNotificationDecision(
    locked: Boolean,
    engine: String?,
    conversation: String?,
    requestId: String?,
    pending: List<com.galiais.agent.engine.PendingRequest>,
    instance: String?,
): com.galiais.agent.engine.PendingRequest? {
    if (locked || instance.isNullOrBlank() || engine.isNullOrBlank() || conversation.isNullOrBlank() || requestId.isNullOrBlank()) return null
    return pending.singleOrNull {
        it.surfaceId == instance && it.engine.id == engine && it.conversation?.engine?.id == engine && it.conversation?.id == conversation &&
            it.requestId.toString() == requestId && it !is com.galiais.agent.engine.PendingRequest.UserInput && it !is com.galiais.agent.engine.PendingRequest.Elicitation
    }
}

internal fun handleNotificationDecision(app: GaliaisApplication, intent: Intent) {
    val engine = intent.getStringExtra(VmRuntimeService.EXTRA_ENGINE)
    val conversation = intent.getStringExtra(VmRuntimeService.EXTRA_CONVERSATION_ID)
    val locked = app.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false
    val instance = intent.getStringExtra(VmRuntimeService.EXTRA_APPROVAL_INSTANCE)
    if (locked || conversation.isNullOrBlank() || instance.isNullOrBlank()) {
        android.widget.Toast.makeText(app, "请进入 $APP_NAME 查看待处理审批", android.widget.Toast.LENGTH_SHORT).show()
        val review = Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(com.galiais.agent.island.DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ENGINE, engine)
            .putExtra(com.galiais.agent.island.DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ID, conversation)
        runCatching { app.startActivity(review) }
        return
    }
    val target = pendingNotificationDecision(locked, engine, conversation, intent.getStringExtra(VmRuntimeService.EXTRA_REQ_ID),
        app.conversations.requests.value, instance) ?: return
    val allow = intent.action == VmRuntimeService.APPROVE_REQ
    if (allow && !target.allowOnceOnSurface) return
    app.conversations.resolve(target, if (allow) com.galiais.agent.engine.Decision.Allow else com.galiais.agent.engine.Decision.Deny("通知栏拒绝"))
}

/** 通知栏操作非导出广播接收器：规避 Android 12+ 后台点击通知 PendingIntent.getService() 触发 BackgroundServiceStartNotAllowedException。 */
class VmRuntimeActionReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: Intent?) {
        val app = context.applicationContext as? GaliaisApplication ?: return
        when (intent?.action) {
            VmRuntimeService.START, VmRuntimeService.STOP, VmRuntimeService.EXIT_STANDBY ->
                VmRuntimeService.surfaceAction(intent.getLongExtra(VmRuntimeService.EXTRA_SURFACE_REVISION, 0L), intent.action.orEmpty())
            VmRuntimeService.APPROVE_REQ, VmRuntimeService.DENY_REQ -> {
                handleNotificationDecision(app, intent)
            }
            com.galiais.agent.island.DynamicIslandNotificationAdapter.ACTION_INTERRUPT_CONV -> {
                if (app.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false) return
                val eng = intent.getStringExtra(com.galiais.agent.island.DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ENGINE)
                val id = intent.getStringExtra(com.galiais.agent.island.DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ID)
                if (!eng.isNullOrBlank() && !id.isNullOrBlank()) {
                    app.conversations.interrupt(
                        com.galiais.agent.engine.ConversationKey(com.galiais.agent.engine.EngineKind.of(eng), id),
                    )
                }
            }
            com.galiais.agent.island.DynamicIslandNotificationAdapter.ACTION_DISMISS_ISLAND -> {
                app.dynamicIsland.dismissCurrentIsland()
            }
        }
    }
}
