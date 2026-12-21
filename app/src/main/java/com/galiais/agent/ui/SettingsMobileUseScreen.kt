package com.galiais.agent.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_ACCESSIBILITY
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_AUTO
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_ROOT
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_SHIZUKU
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_BALANCED
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_STRICT
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_UNRESTRICTED
import com.galiais.agent.engine.mobile.MobileUseConfig
import com.galiais.agent.engine.mobile.GaliaisAccessibilityService
import com.galiais.agent.engine.mobile.GaliaisNotificationListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Mobile-Use 双模式 AI 手机操控配置与现场自检中心（支持 Root/chroot 与 免 Root PRoot/无障碍双引擎）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobileUseSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings by app.settings.state.collectAsState()
    val stopping by app.mobileUse.stopping.collectAsState()
    val status by app.mobileUse.status.collectAsState()
    val rootAvail by app.runtime.rootAvailable.collectAsState()
    val a11yConn by GaliaisAccessibilityService.connected.collectAsState()
    val notifConn by GaliaisNotificationListenerService.connected.collectAsState()
    val shizukuSt by app.mobileUse.shizuku.status.collectAsState()
    var dhizukuStatus by remember {
        mutableStateOf(
            com.galiais.agent.engine.mobile.DhizukuStatus(
                installed = false,
                active = false,
                granted = false,
                summary = "检查中…",
            ),
        )
    }
    val scope = rememberCoroutineScope()

    fun refreshDhizukuAsync() {
        scope.launch {
            dhizukuStatus = withContext(Dispatchers.IO) {
                com.galiais.agent.engine.mobile.DhizukuBridge.queryStatus(context)
            }
        }
    }

    val cfg = settings.mobileUse
    var a11yTogglePending by remember { mutableStateOf<Boolean?>(null) }
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var testSummary by remember { mutableStateOf<String?>(null) }
    var pendingClear by remember(cfg) { mutableStateOf<MobileUseConfig?>(null) }
    var whitelistText by remember(cfg.allowedSmsRecipients) { mutableStateOf(cfg.allowedSmsRecipients.joinToString(", ")) }
    var blockedPkgsText by remember(cfg.blockedPackages) { mutableStateOf(cfg.blockedPackages.joinToString(", ")) }
    var sensitivePkgsText by remember(cfg.customSensitivePackages) { mutableStateOf(cfg.customSensitivePackages.joinToString(", ")) }
    val auditTimeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    val runtimePermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        app.mobileUse.refreshStatus()
        val grantedCount = results.values.count { it }
        app.conversations.notify("已授予 $grantedCount / ${results.size} 项系统权限")
    }

    fun missingEnabledRuntimePermissions(): List<String> = buildList {
        if (cfg.allowSmsRead && !status.smsReadGranted) add(Manifest.permission.READ_SMS)
        if (cfg.allowSmsSend && !status.smsSendGranted) add(Manifest.permission.SEND_SMS)
        if (cfg.allowContacts && !status.contactsGranted) {
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.WRITE_CONTACTS)
        }
        if (cfg.allowPhoneCalls) {
            if (!status.callLogGranted) add(Manifest.permission.READ_CALL_LOG)
            if (!status.callPhoneGranted) add(Manifest.permission.CALL_PHONE)
            if (!status.phoneStateGranted) add(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !status.answerCallsGranted) add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        if (cfg.allowCalendarAndMedia) {
            if (!status.calendarGranted) {
                add(Manifest.permission.READ_CALENDAR)
                add(Manifest.permission.WRITE_CALENDAR)
            }
            if (!status.mediaGranted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.READ_MEDIA_IMAGES)
                    add(Manifest.permission.READ_MEDIA_VIDEO)
                    add(Manifest.permission.READ_MEDIA_AUDIO)
                } else {
                    add(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }
        }
        if (cfg.allowLocation && !status.locationGranted) {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    LaunchedEffect(cfg, rootAvail, a11yConn, notifConn, shizukuSt, settings.effectiveRuntimeMode) {
        if (rootAvail == null) app.runtime.probeRoot()
        app.mobileUse.refreshStatus()
    }
    LaunchedEffect(Unit) {
        app.mobileUse.onAppResumed()
        refreshDhizukuAsync()
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                app.mobileUse.onAppResumed()
                refreshDhizukuAsync()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    fun updateCfg(next: MobileUseConfig, toast: String? = null) {
        runCatching {
            val validated = next.validated()
            app.settings.setMobileUseConfig(validated)
            app.mobileUse.refreshStatus()
            scope.launch {
                runCatching {
                    app.runtime.hubRequest(
                        "skydive/setConfig",
                        JSONObject().put("config", validated.skydive.toJson(redactSecret = false)),
                        timeoutMs = 8_000L,
                    )
                }
            }
            if (!toast.isNullOrBlank()) app.conversations.notify(toast)
        }.onFailure {
            app.conversations.notify("保存失败：${it.message}")
        }
    }

    pendingClear?.let { next ->
        GaliaisConfirmDialog(
            title = "清空外发号码白名单？",
            message = "清空后，短信和直接拨号不再限制收件人。",
            confirmText = "清空并保存",
            danger = true,
            onConfirm = { pendingClear = null; updateCfg(next, "已保存安全名单") },
            onDismiss = { pendingClear = null },
        )
    }

    val ready = status.ready
    SettingsTabs(
        "手机操控", listOf("驱动与权限", "能力与策略", "检查与记录"), onBack, snackbar,
        loading = busyLabel != null,
        pinned = {
            Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val screen = if (cfg.allowForeground) "主屏" else "独立副屏"
                val state = when {
                    stopping -> "正在停止"
                    status.emergencyStopped -> "已急停"
                    !cfg.enabled -> "已关闭"
                    status.activeActionLabel != null -> status.activeActionLabel
                    ready -> "已就绪"
                    else -> mobileControlSummary(cfg.enabled, status)
                }
                Text("$screen · $state", Modifier.weight(1f), style = SolTheme.typography.titleSmall,
                    maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    color = if (status.emergencyStopped) G.danger else G.ink)
                if (status.emergencyStopped) {
                    CompactActionButton("恢复操控", enabled = !stopping, onClick = {
                        app.mobileUse.resumeFromEmergencyStop()
                        app.conversations.notify("已恢复手机操控")
                    })
                } else {
                    CompactActionButton("立即停止", danger = true, enabled = !stopping && cfg.enabled,
                        onClick = { app.mobileUse.triggerEmergencyStop() })
                }
            }
        },
        first = {
        val shell = status.hostShell
        val modeLabel = if (settings.effectiveRuntimeMode == RUNTIME_MODE_PROOT) "PRoot" else "Root"
        CrispCard(
            background = if (ready) G.accentContainer.copy(alpha = 0.22f) else G.surface,
            borderColor = if (ready) G.accent.copy(alpha = 0.45f) else G.border,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TagPill(
                        text = when {
                            !cfg.enabled -> "已关闭"
                            stopping -> "正在停止"
                            status.emergencyStopped -> "已停止"
                            ready -> "已就绪 · ${status.activeBackend.label}"
                            !cfg.allowForeground && android.os.Build.VERSION.SDK_INT < 34 -> "当前系统不支持独立副屏"
                            !cfg.allowForeground -> "副屏需要 Root 或 Shizuku"
                            else -> "待授权驱动"
                        },
                        fg = if (ready) G.success else G.warning,
                        bg = if (ready) G.successTint else G.warningTint,
                    )
                    TagPill(text = "Linux · $modeLabel", fg = G.accent, bg = G.accentContainer)
                }
                Text(
                    text = shell.reason?.let { "Android 命令 · $it" }
                        ?: "Android 命令 · ${shell.identity} · ${if (shell.approvalRequired) "执行前确认" else "可执行"}",
                    style = SolTheme.typography.bodySmall,
                    color = if (shell.ready) G.ink else G.inkMuted,
                )
                SettingsToggleRow(
                    title = "启用手机操控",
                    subtitle = "按下方授权读取界面、控制应用与系统功能",
                    checked = cfg.enabled,
                    onCheckedChange = { enabled -> updateCfg(cfg.copy(enabled = enabled)) },
                    icon = GaliaisIcons.Smartphone,
                )
                Column(Modifier.settingsAnchor(SettingsTarget.DISPLAY), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("作用屏幕", style = SolTheme.typography.titleSmall, color = G.ink)
                    SegmentedPillBar(
                        options = listOf(true to "主屏", false to "独立副屏"),
                        selected = cfg.allowForeground,
                        onSelect = { updateCfg(cfg.copy(allowForeground = it)) },
                        enabled = !stopping && status.activeActionLabel == null,
                    )
                    Text(
                        when {
                            status.activeActionLabel != null -> "当前操作结束后可切换屏幕"
                            cfg.allowForeground -> "操控当前屏幕"
                            else -> "独立副屏需要 Android 14 及以上版本，并授予 Root 或 Shizuku 权限"
                        },
                        style = SolTheme.typography.bodySmall, color = G.inkMuted,
                    )
                }
            }
        }
        // 3. 三级后端与扩展权限状态
        SectionLabel("驱动与权限", Modifier.settingsAnchor(SettingsTarget.DRIVER))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val items = listOf(
                    Triple(
                        "Android Root",
                        status.rootAvailable,
                        if (status.rootAvailable) "已授权" else if (rootAvail == null) "正在检查" else "权限未确认",
                    ),
                    Triple(
                        "常驻控制通道",
                        status.controlDaemonConnected || status.hasPrivilegedChannel,
                        when {
                            status.controlDaemonConnected -> "已连接 · ${status.controlDaemonSummary.ifBlank { "Binder 直连" }}"
                            status.hasPrivilegedChannel -> "待命，首次操作自动建立 Binder 连接"
                            else -> "需 Root 或 Shizuku，当前回退无障碍服务"
                        },
                    ),
                    Triple(
                        "Shizuku",
                        status.shizukuAlive && status.shizukuGranted,
                        when {
                            status.shizukuAlive && status.shizukuGranted -> if (status.shizukuUid >= 0) "已授权 · UID ${status.shizukuUid}" else "已授权"
                            status.shizukuAlive -> "服务已启动，等待授权"
                            status.shizukuInstalled -> "已安装，请打开 Shizuku 启动服务"
                            else -> "未安装"
                        },
                    ),
                    Triple(
                        "Dhizuku 设备管理员安装",
                        dhizukuStatus.active && dhizukuStatus.granted,
                        dhizukuStatus.summary,
                    ),
                    Triple(
                        "无障碍服务",
                        status.accessibilityConnected,
                        when {
                            status.accessibilityConnected -> buildString {
                                append("已连接 · 截屏需要 Android 11 或更高版本")
                                if (cfg.enableAccessibilityViaShizuku) append(" · 由 Shizuku 开启")
                            }
                            status.accessibilitySettingEnabled -> "正在重连，持续失败请重新开启"
                            cfg.enableAccessibilityViaShizuku && status.shizukuAlive && status.shizukuGranted -> "等待 Shizuku 写入系统设置后重连"
                            else -> "请在系统设置中开启无障碍服务"
                        },
                    ),
                    Triple(
                        "通知读取与回复",
                        status.notificationListenerConnected,
                        when {
                            status.notificationListenerConnected -> "已连接，可读取通知、验证码并回复"
                            status.notificationListenerEnabled -> "已授权，等待系统重新绑定服务"
                            status.rootAvailable || (status.shizukuAlive && status.shizukuGranted) -> "未开启，可点击下方一键授权"
                            else -> "未开启，请前往系统设置授权"
                        },
                    ),
                    Triple(
                        "悬浮急停与系统设置",
                        cfg.showOverlayPill && (status.accessibilityConnected || status.overlayPermissionGranted),
                        buildString {
                            append(
                                when {
                                    !cfg.showOverlayPill -> "悬浮急停已关闭"
                                    status.accessibilityConnected -> "无障碍急停按钮已就绪"
                                    status.overlayPermissionGranted -> "悬浮急停按钮已就绪"
                                    else -> "可从通知栏急停"
                                },
                            )
                            append(" · 系统设置写入：")
                            append(if (status.writeSettingsGranted || status.rootAvailable) "已就绪" else "未授权")
                        },
                    ),
                    Triple(
                        "系统数据权限",
                        (if (cfg.allowSmsRead) status.smsReadGranted else true) &&
                            (if (cfg.allowSmsSend) status.smsSendGranted else true) &&
                            (if (cfg.allowContacts) status.contactsGranted else true) &&
                            (if (cfg.allowPhoneCalls) status.callLogGranted else true) &&
                            (if (cfg.allowCalendarAndMedia) status.calendarGranted && status.mediaGranted else true) &&
                            (if (cfg.allowLocation) status.locationGranted else true),
                        buildString {
                            append("短信 读${if (status.smsReadGranted) "✓" else "✗"}/发${if (status.smsSendGranted) "✓" else "✗"}")
                            append(" · 通讯录${if (status.contactsGranted) "✓" else "✗"}")
                            append(" · 通话 读${if (status.callLogGranted) "✓" else "✗"}/拨${if (status.callPhoneGranted) "✓" else "✗"}")
                            append(" · 日历${if (status.calendarGranted) "✓" else "✗"}")
                            append(" · 媒体${if (status.mediaGranted) "✓" else "✗"}")
                            append(" · 定位${if (status.locationGranted) "✓" else "✗"}")
                        },
                    ),
                )
                Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        items.forEach { (title, ok, detail) ->
                            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                StatusGlyph(
                                    visual = if (ok) StatusVisual.SUCCESS else StatusVisual.WARNING,
                                    color = if (ok) G.success else G.warning,
                                    size = 15.5.dp,
                                    modifier = Modifier.padding(top = 1.dp),
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(title, style = SolTheme.typography.labelMedium, color = G.ink, fontWeight = FontWeight.Medium)
                                    Text(detail, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                }
                            }
                        }
                    }
                }
                SettingsToggleRow(
                    title = "通过 Shizuku 开启无障碍",
                    subtitle = if (status.shizukuAlive && status.shizukuGranted) {
                        "由 Shizuku 写入系统设置，自动启用内置无障碍服务；关闭后一并停用"
                    } else {
                        "需要先启动 Shizuku 并授权，就绪后自动开启"
                    },
                    checked = a11yTogglePending ?: cfg.enableAccessibilityViaShizuku,
                    onCheckedChange = { want ->
                        if (a11yTogglePending != null) return@SettingsToggleRow
                        a11yTogglePending = want
                        scope.launch {
                            val latest = app.settings.state.value.mobileUse
                            val live = app.mobileUse.status.value
                            val shizukuReady = live.shizukuAlive && live.shizukuGranted
                            busyLabel = if (want) "正在通过 Shizuku 开启无障碍…" else "正在停用无障碍服务…"
                            try {
                                val message = when {
                                    want && shizukuReady ->
                                        app.mobileUse.applyAccessibilityViaShizuku(enable = true)
                                    want -> "已记录，Shizuku 就绪后自动开启无障碍"
                                    latest.enableAccessibilityViaShizuku && shizukuReady ->
                                        app.mobileUse.applyAccessibilityViaShizuku(enable = false)
                                    latest.enableAccessibilityViaShizuku -> "已停止自动开启无障碍"
                                    else -> "无障碍服务当前未启用"
                                }
                                updateCfg(latest.copy(enableAccessibilityViaShizuku = want), message)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (e: Exception) {
                                app.conversations.notify("操作失败：${e.message}")
                            } finally {
                                busyLabel = null
                                a11yTogglePending = null
                            }
                        }
                    },
                )
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPillButton(
                            text = if (status.accessibilityConnected) "管理无障碍服务" else "开启无障碍服务",
                            solid = !status.accessibilityConnected,
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }.onFailure { app.conversations.notify("无法打开无障碍设置：${it.message}") }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (status.shizukuAlive && !status.shizukuGranted) {
                            PrimaryPillButton(
                                text = "授权 Shizuku",
                                onClick = {
                                    if (!app.mobileUse.requestShizukuPermission()) {
                                        app.conversations.notify("无法发起 Shizuku 授权，请确认 Shizuku 版本 >= v11")
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            SecondaryPillButton(
                                text = "刷新状态",
                                onClick = {
                                    app.runtime.probeRoot(force = true)
                                    app.mobileUse.onAppResumed()
                                    refreshDhizukuAsync()
                                },
                            )
                        }
                    }
                    val missingPerms = missingEnabledRuntimePermissions()
                    val showExtraActions = status.hasPrivilegedChannel ||
                        missingPerms.isNotEmpty() ||
                        !status.notificationListenerConnected ||
                        (!status.writeSettingsGranted && !status.rootAvailable) ||
                        (!status.overlayPermissionGranted && !status.accessibilityConnected) ||
                        (dhizukuStatus.active && !dhizukuStatus.granted) ||
                        (status.shizukuAlive && !status.shizukuGranted)
                    if (showExtraActions) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (status.hasPrivilegedChannel) {
                                CompactActionButton(
                                    text = "一键同步并修复权限",
                                    tonal = true,
                                    enabled = busyLabel == null,
                                    onClick = {
                                        scope.launch {
                                            busyLabel = "正在同步权限并重连系统服务…"
                                            try {
                                                val res = app.mobileUse.bootstrapEnabledDomainPermissions(includeSystemServices = true)
                                                val count = res.optJSONArray("granted")?.length() ?: 0
                                                val notifOk = res.optBoolean("notificationListenerConnected", false)
                                                val daemonOk = res.optBoolean("controlDaemonConnected", false)
                                                app.conversations.notify(
                                                    "已同步 $count 项权限 · 通知${if (notifOk) "已连" else "待连"} · 通道${if (daemonOk) "已连" else "待命"}",
                                                )
                                            } catch (cancel: CancellationException) {
                                                throw cancel
                                            } catch (e: Exception) {
                                                app.conversations.notify("同步权限失败：${e.message}")
                                            } finally {
                                                busyLabel = null
                                            }
                                        }
                                    },
                                )
                            }
                            if (missingPerms.isNotEmpty()) {
                                CompactActionButton(
                                    text = "申请缺失权限",
                                    tonal = !status.hasPrivilegedChannel,
                                    onClick = { runtimePermLauncher.launch(missingPerms.toTypedArray()) },
                                )
                            }
                            if (!status.notificationListenerConnected) {
                                CompactActionButton(
                                    text = when {
                                        status.notificationListenerEnabled -> "重连通知监听"
                                        status.hasPrivilegedChannel -> "授权通知监听"
                                        else -> "开启通知使用权"
                                    },
                                    tonal = !status.hasPrivilegedChannel,
                                    enabled = busyLabel == null,
                                    onClick = {
                                        if (status.hasPrivilegedChannel || status.notificationListenerEnabled) {
                                            scope.launch {
                                                busyLabel = "正在连接通知监听服务…"
                                                try {
                                                    val res = app.mobileUse.execute("notification", JSONObject().put("operation", "auto_grant"))
                                                    val ok = res.optBoolean("connected", false)
                                                    app.conversations.notify(if (ok) "通知监听已连接" else "已请求系统重连，若仍未就绪请在系统设置中重新开关")
                                                } catch (cancel: CancellationException) {
                                                    throw cancel
                                                } catch (e: Exception) {
                                                    app.conversations.notify("连接通知监听失败：${e.message}")
                                                } finally {
                                                    busyLabel = null
                                                }
                                            }
                                        } else {
                                            runCatching {
                                                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                            }.onFailure { app.conversations.notify("无法打开通知使用权设置：${it.message}") }
                                        }
                                    },
                                )
                            }
                            if (dhizukuStatus.active && !dhizukuStatus.granted) {
                                CompactActionButton(
                                    text = "授权 Dhizuku",
                                    onClick = {
                                        if (!com.galiais.agent.engine.mobile.DhizukuBridge.requestPermission(context)) {
                                            app.conversations.notify("无法打开 Dhizuku 授权页")
                                        }
                                    },
                                )
                            }
                            if (!status.writeSettingsGranted && !status.rootAvailable) {
                                CompactActionButton(
                                    text = "系统设置写入",
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                            )
                                        }.onFailure { app.conversations.notify("无法打开系统设置写入页：${it.message}") }
                                    },
                                )
                            }
                            if (!status.overlayPermissionGranted && !status.accessibilityConnected) {
                                CompactActionButton(
                                    text = "授予悬浮窗",
                                    onClick = {
                                        runCatching {
                                            val intent = Intent(
                                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                Uri.parse("package:${context.packageName}"),
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            context.startActivity(intent)
                                        }.onFailure { app.conversations.notify("无法打开悬浮窗设置：${it.message}") }
                                    },
                                )
                            }
                            if (status.shizukuAlive && !status.shizukuGranted) {
                                CompactActionButton(
                                    text = "刷新状态",
                                    onClick = {
                                        app.runtime.probeRoot(force = true)
                                        app.mobileUse.refreshStatus()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }, second = {
        // 4. 能力权限
        SectionLabel("能力权限", Modifier.settingsAnchor(SettingsTarget.ABILITIES))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "各项能力独立生效；免 Root 模式受系统权限约束",
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.LAUNCH_APP),
                    title = "自动启动应用与浏览器",
                    subtitle = "通过 Intent 或 am start 直接打开应用与网页",
                    checked = cfg.allowAutoLaunch,
                    onCheckedChange = { updateCfg(cfg.copy(allowAutoLaunch = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.DEVICE_CONTROL),
                    title = "设备与系统设置",
                    subtitle = "控制音量、亮度、闪光灯、网络开关、亮屏与输入法",
                    checked = cfg.allowDeviceControl,
                    onCheckedChange = { updateCfg(cfg.copy(allowDeviceControl = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.APP_CONTROL),
                    title = "应用生命周期管理",
                    subtitle = "安装、卸载、强停、清除数据与缓存、冻结及权限管理",
                    checked = cfg.allowAppManagement,
                    onCheckedChange = { updateCfg(cfg.copy(allowAppManagement = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.READ_NOTIFICATIONS),
                    title = "读取与回复通知",
                    subtitle = "读取通知栏、提取验证码、点击按钮与回复。本地提醒不受限",
                    checked = cfg.allowNotifications,
                    onCheckedChange = { updateCfg(cfg.copy(allowNotifications = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.READ_SMS),
                    title = "读取短信",
                    subtitle = "只读访问短信会话、搜索记录与提取验证码",
                    checked = cfg.allowSmsRead,
                    onCheckedChange = { updateCfg(cfg.copy(allowSmsRead = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.SEND_SMS),
                    title = "发送短信",
                    subtitle = "外发短信，独立于读取权限；受白名单、频控与确认保护",
                    checked = cfg.allowSmsSend,
                    onCheckedChange = { updateCfg(cfg.copy(allowSmsSend = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.CONTACTS),
                    title = "通讯录管理",
                    subtitle = "查询、新建与删除联系人。写入前需确认",
                    checked = cfg.allowContacts,
                    onCheckedChange = { updateCfg(cfg.copy(allowContacts = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.CALLS),
                    title = "通话记录与拨号",
                    subtitle = "读取通话记录与双卡状态，控制拨号、接听与挂断",
                    checked = cfg.allowPhoneCalls,
                    onCheckedChange = { updateCfg(cfg.copy(allowPhoneCalls = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.MEDIA),
                    title = "日历与媒体库",
                    subtitle = "读写日历日程，检索照片、截图、视频、音频与下载",
                    checked = cfg.allowCalendarAndMedia,
                    onCheckedChange = { updateCfg(cfg.copy(allowCalendarAndMedia = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.LOCATION),
                    title = "读取设备定位",
                    subtitle = "按需获取当前经纬度与定位状态",
                    checked = cfg.allowLocation,
                    onCheckedChange = { updateCfg(cfg.copy(allowLocation = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.HOST_SHELL),
                    title = "执行系统命令",
                    subtitle = "主屏与独立副屏均可使用，通过 Root 或 Shizuku 执行 shell / dumpsys / settings / logcat",
                    checked = cfg.allowHostShell,
                    onCheckedChange = { updateCfg(cfg.copy(allowHostShell = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.AUTO_GRANT),
                    title = "自动授予已开能力权限",
                    subtitle = "仅对已开启能力自动授权",
                    checked = cfg.allowAutoGrantPermissions,
                    onCheckedChange = { enabled ->
                        updateCfg(cfg.copy(allowAutoGrantPermissions = enabled))
                        if (enabled && status.hasPrivilegedChannel) {
                            scope.launch {
                                runCatching {
                                    app.mobileUse.bootstrapEnabledDomainPermissions(includeSystemServices = true)
                                    app.conversations.notify("已按已开启能力自动同步权限")
                                }
                            }
                        }
                    },
                )
            }
        }

        // 5. 驱动与安全策略
        SectionLabel("驱动与安全策略", Modifier.settingsAnchor(SettingsTarget.POLICY))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("首选驱动", style = SolTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf(
                        MOBILE_BACKEND_AUTO to "自动路由",
                        MOBILE_BACKEND_ROOT to "Root",
                        MOBILE_BACKEND_SHIZUKU to "Shizuku",
                        MOBILE_BACKEND_ACCESSIBILITY to "无障碍",
                    ),
                    selected = cfg.preferredBackend,
                    onSelect = { updateCfg(cfg.copy(preferredBackend = it)) },
                )
                Text(
                    "自动优先级：Root → Shizuku → 无障碍；独立副屏需 Root 或 Shizuku",
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                Text("敏感界面策略", style = SolTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf(
                        MOBILE_SAFETY_BALANCED to "标准保护",
                        MOBILE_SAFETY_STRICT to "严格确认",
                        MOBILE_SAFETY_UNRESTRICTED to "自由执行",
                    ),
                    selected = cfg.safetyMode,
                    onSelect = { updateCfg(cfg.copy(safetyMode = it)) },
                )
                Text(
                    when (cfg.safetyMode) {
                        MOBILE_SAFETY_STRICT -> "所有交互操作均需逐次确认。"
                        MOBILE_SAFETY_UNRESTRICTED -> "常规界面自动放行，受限操作仍按下方规则校验。"
                        else -> "自动拦截支付、银行、安装器与授权界面。"
                    },
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.CONFIRM_SENSITIVE),
                    title = "敏感写入与外发二次确认",
                    subtitle = "短信、拨号、卸载清数据、删文件及写入系统数据时弹窗确认",
                    checked = cfg.requireConfirmHighRisk,
                    onCheckedChange = { updateCfg(cfg.copy(requireConfirmHighRisk = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "解除内置硬限制",
                    subtitle = "放开密码框、内置应用列表、危险命令拦截、系统数据关键词与外发频控（自定义黑名单与急停仍生效）",
                    checked = cfg.bypassBuiltinGuards,
                    onCheckedChange = { updateCfg(cfg.copy(bypassBuiltinGuards = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.OVERLAY_STOP),
                    title = "显示悬浮急停按钮",
                    subtitle = "点按立即停止，拖动可换边。按钮会避开主屏手势",
                    checked = cfg.showOverlayPill,
                    onCheckedChange = { updateCfg(cfg.copy(showOverlayPill = it)) },
                )
                Hairline()
                Text("外发号码白名单", modifier = Modifier.settingsAnchor(SettingsTarget.RECIPIENTS), style = SolTheme.typography.labelMedium, color = G.ink)
                GaliaisTextField(
                    value = whitelistText,
                    onValueChange = { whitelistText = it },
                    label = { Text("逗号分隔，留空不限，如 +8613800138000, 10086") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("禁止访问应用", modifier = Modifier.settingsAnchor(SettingsTarget.BLOCKED_APPS), style = SolTheme.typography.labelMedium, color = G.ink)
                GaliaisTextField(
                    value = blockedPkgsText,
                    onValueChange = { blockedPkgsText = it },
                    label = { Text("应用包名，逗号分隔，所有模式均禁止访问") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("敏感应用确认名单", modifier = Modifier.settingsAnchor(SettingsTarget.SENSITIVE_APPS), style = SolTheme.typography.labelMedium, color = G.ink)
                GaliaisTextField(
                    value = sensitivePkgsText,
                    onValueChange = { sensitivePkgsText = it },
                    label = { Text("应用包名，逗号分隔，进入时需弹窗确认") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                CompactActionButton(
                    text = "保存名单",
                    tonal = true,
                    onClick = {
                        fun splitList(s: String) = s.split(',', '，', '\n', ';').map(String::trim).filter(String::isNotEmpty)
                        val next = cfg.copy(
                            allowedSmsRecipients = if (whitelistText.isBlank()) emptyList()
                                else whitelistText.split(',', '，', '\n', ';').map(String::trim),
                            blockedPackages = splitList(blockedPkgsText),
                            customSensitivePackages = splitList(sensitivePkgsText),
                        )
                        if (cfg.allowedSmsRecipients.isNotEmpty() && next.allowedSmsRecipients.isEmpty()) {
                            pendingClear = next
                        } else updateCfg(next, "已保存安全名单")
                    },
                )
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                    Text(
                        if (cfg.bypassBuiltinGuards) {
                            "已解除内置硬限制：密码框、内置应用列表、危险命令与外发频控已放开，仅保留自定义黑名单与急停"
                        } else {
                            "默认拦截：密码器、验证器、锁屏与生物识别；高危刷机命令；短信与拨号限频"
                        },
                        style = SolTheme.typography.labelSmall,
                        color = G.inkMuted,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                Hairline()
                Text("截屏最大宽度", style = SolTheme.typography.labelMedium, color = G.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(540 to "540px · 省流", 720 to "720px · 均衡", 1080 to "1080px · 高清").forEach { (w, lbl) ->
                        SelectableChip(
                            text = lbl,
                            selected = cfg.screenshotMaxWidth == w,
                            onClick = { updateCfg(cfg.copy(screenshotMaxWidth = w)) },
                        )
                    }
                }
            }
        }
        SkydiveSettingsSection(
            app = app,
            cfg = cfg,
            providers = settings.providers,
            onUpdateConfig = { next, toast -> updateCfg(next, toast) },
        )
    }, third = {
        SectionLabel("连接检查", Modifier.settingsAnchor(SettingsTarget.CHECK))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = if (!cfg.allowForeground && status.displayId == null) "等待副屏应用启动" else "检查截屏与控件",
                        enabled = ready && busyLabel == null && (cfg.allowForeground || status.displayId != null),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            scope.launch {
                                busyLabel = "正在检查截屏与界面树…"
                                try {
                                    val shot = app.mobileUse.execute("screenshot", JSONObject().put("includeImage", false).put("displayId", status.displayId))
                                    val tree = app.mobileUse.execute("ui_tree", JSONObject().put("maxNodes", 80).put("displayId", status.displayId))
                                    testSummary = buildString {
                                        appendLine("驱动：${shot.optString("backend")} · 运行模式：${settings.effectiveRuntimeMode}")
                                        appendLine("画面：${shot.optInt("screenWidth")}×${shot.optInt("screenHeight")} → ${shot.optInt("width")}×${shot.optInt("height")} · ${shot.optInt("bytes") / 1024} KB")
                                        appendLine("路径：${shot.optString("guestPath")}")
                                        append("前景：${tree.optString("packageName").ifBlank { "未知" }} · ${tree.optInt("nodeCount")} 个节点")
                                    }
                                    app.conversations.notify("检查通过")
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    testSummary = "检查失败：${e.message}"
                                    app.conversations.notify("检查失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        },
                    )
                    if (status.hasPrivilegedChannel) {
                        SecondaryPillButton(
                            text = "检查常驻通道",
                            enabled = cfg.enabled && !status.emergencyStopped && busyLabel == null,
                            onClick = {
                                scope.launch {
                                    busyLabel = "正在检测常驻控制通道…"
                                    try {
                                        val t0 = System.currentTimeMillis()
                                        val daemonOk = app.mobileUse.warmControlDaemon()
                                        val hostProbe = app.mobileUse.execute(
                                            "host",
                                            JSONObject().put("operation", "shell").put("command", "id -u").put("timeoutSec", 8),
                                        )
                                        val elapsed = System.currentTimeMillis() - t0
                                        val latest = app.mobileUse.refreshStatus()
                                        testSummary = buildString {
                                            appendLine("常驻 Binder 引擎：${if (daemonOk) "已连接（${latest.controlDaemonSummary.ifBlank { "直连" }}）" else "未连接（将自动降级）"}")
                                            appendLine("宿主命令探测：${if (hostProbe.optBoolean("ok")) "通过（UID=${hostProbe.optString("output").trim()}）" else "失败（${hostProbe.optString("error")}）"}")
                                            appendLine("通知监听：${if (latest.notificationListenerConnected) "已连接" else if (latest.notificationListenerEnabled) "已授权待重连" else "未开启"}")
                                            append("总耗时：$elapsed ms")
                                        }
                                        app.conversations.notify("通道检查完成")
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        testSummary = "通道检查失败：${e.message}"
                                        app.conversations.notify("通道检查失败：${e.message}")
                                    } finally {
                                        busyLabel = null
                                    }
                                }
                            },
                        )
                    }
                }
                if (!testSummary.isNullOrBlank()) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Text(
                            testSummary!!,
                            style = SolTheme.typography.labelSmall,
                            fontFamily = Mono,
                            color = G.inkMuted,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }

        SectionLabel("操作记录", Modifier.settingsAnchor(SettingsTarget.AUDIT))
        CrispCard {
            if (status.recentAudit.isEmpty()) {
                Text("暂无手机操控记录。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("最近 ${status.recentAudit.size} 条", style = SolTheme.typography.labelMedium, color = G.inkMuted)
                        CompactActionButton(text = "清空", onClick = { app.mobileUse.clearAudit() })
                    }
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            status.recentAudit.take(15).forEach { entry ->
                                val tagColor = when (entry.outcome) {
                                    "denied" -> G.danger
                                    "failed" -> G.warning
                                    else -> G.success
                                }
                                val outcomeLabel = when (entry.outcome) {
                                    "denied" -> "拦截"
                                    "failed" -> "失败"
                                    else -> "允许"
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                                    Text(
                                        auditTimeFmt.format(Date(entry.timestampMs)),
                                        style = SolTheme.typography.labelSmall,
                                        fontFamily = Mono,
                                        color = G.inkSubtle,
                                    )
                                    Text(
                                        "[$outcomeLabel] ${entry.action}${if (entry.operation.isNotEmpty()) ".${entry.operation}" else ""} · ${entry.summary}${if (entry.durationMs > 0) " · ${entry.durationMs} ms" else ""}",
                                        style = SolTheme.typography.labelSmall,
                                        color = tagColor,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    })
}
