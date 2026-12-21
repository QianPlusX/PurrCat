package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.server.MobileServerSnapshot
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 移动服务器控制台（LAN Web 工作台 · 文件分享与投递箱 · Mobile MCP Server）。 */
@Composable
fun MobileServerConsoleScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    val servers = app.mobileServers
    val snap by servers.snapshot.collectAsState()
    val cfg by servers.aclStore.configFlow.collectAsState()
    val tokens by servers.aclStore.tokens.collectAsState()
    val auditLogs by servers.aclStore.auditLog.collectAsState()
    val pageScope = rememberCoroutineScope()
    val target = LocalSettingsTarget.current
    val draft = remember { QuickTransferDraft(openInbox = target == SettingsTarget.INBOX) }
    SettingsTabs(
        "Web 与 MCP 服务", listOf("Web 工作台", "分享与投递", "MCP 服务"), onBack, snackbar,
        actions = {
            if (snap.mcpRunning || snap.webRunning) {
                CompactActionButton("全部停止", danger = true, onClick = { servers.stopAll() })
            }
        },
        first = { LanWebWorkbenchTabSection(app, snap) },
        second = { draft.QuickTransferTabSection(app, snap, pageScope) },
        third = { MobileMcpTabSection(app, snap, cfg, tokens, auditLogs) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanWebWorkbenchTabSection(app: GaliaisApplication, snap: MobileServerSnapshot) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var webPortInput by rememberSaveable(snap.webPort) { mutableStateOf((if (snap.webPort > 0) snap.webPort else 18766).toString()) }
    var bindLan by rememberSaveable { mutableStateOf(snap.webBindLan) }
    var qrAutoPair by rememberSaveable { mutableStateOf(false) }
    var showPinDialog by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    CrispCard(
        modifier = Modifier.settingsAnchor(SettingsTarget.WEB),
        background = if (snap.webRunning) G.accentContainer.copy(alpha = 0.22f) else G.surface,
        borderColor = if (snap.webRunning) G.accent.copy(alpha = 0.45f) else G.border,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TagPill(
                    text = if (snap.webRunning) "运行中 · :${snap.webPort}" else "未启动",
                    fg = if (snap.webRunning) G.success else G.inkMuted,
                    bg = if (snap.webRunning) G.successTint else G.surfaceSubtle,
                )
                if (snap.webRunning) {
                    TagPill("${snap.devices.size} 台设备", fg = G.accent, bg = G.accentContainer)
                    if (snap.quickTransfers.isNotEmpty()) {
                        TagPill("${snap.quickTransfers.size} 分享", fg = G.success, bg = G.successTint)
                    }
                }
                Spacer(Modifier.weight(1f))
                CompactActionButton(
                    text = if (snap.webRunning) "停止" else "启动",
                    primary = !snap.webRunning,
                    danger = snap.webRunning,
                    onClick = {
                        if (snap.webRunning) {
                            app.mobileServers.stopWeb()
                        } else {
                            val p = webPortInput.toIntOrNull()?.takeIf { it in 1024..65535 } ?: 18766
                            app.mobileServers.startWeb(port = p, bindLan = bindLan)
                        }
                    },
                )
            }
            if (!snap.webRunning) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(
                        value = webPortInput,
                        onValueChange = { webPortInput = it.filter(Char::isDigit).take(5) },
                        label = { Text("Web 端口") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1f),
                    )
                    SelectableChip(if (bindLan) "局域网 0.0.0.0" else "仅本机", selected = bindLan, onClick = { bindLan = !bindLan })
                }
            }
            SettingsToggleRow(
                modifier = Modifier.settingsAnchor(SettingsTarget.READ_ONLY),
                title = "只读保护模式",
                subtitle = "仅允许浏览、下载与分享，禁止修改和删除",
                checked = snap.webReadOnly,
                onCheckedChange = { app.mobileServers.webServer.setReadOnly(it) },
            )
            if (snap.webRunning && snap.webUrls.isNotEmpty()) {
                val primaryUrl = snap.webUrls.first()
                val qrTarget = if (qrAutoPair && snap.pairingCode.isNotBlank()) {
                    "${primaryUrl.trimEnd('/')}/?code=${snap.pairingCode}"
                } else primaryUrl
                Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                    Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("在电脑或其他设备浏览器打开", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                            SelectableChip(
                                text = if (qrAutoPair) "扫码免输配对码" else "手动输配对码",
                                selected = qrAutoPair,
                                onClick = { qrAutoPair = !qrAutoPair },
                            )
                        }
                        QrCodeImageCard(
                            content = qrTarget,
                            caption = if (qrAutoPair) "扫码直接登录工作台，仅限可信局域网" else primaryUrl,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("配对码", style = SolTheme.typography.labelMedium, color = G.inkMuted)
                            Text(snap.pairingCode.ifBlank { "------" }, style = SolTextRole.CodeDisplay.style(), fontWeight = FontWeight.Bold, color = G.accent)
                            CompactActionButton("刷新", onClick = {
                                app.mobileServers.webServer.refreshPairingCode(null)
                                app.conversations.notify("配对码已更新")
                            })
                            CompactActionButton("自定义", tonal = true, onClick = { showPinDialog = true })
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            snap.webUrls.forEach { u ->
                                CompactActionButton("复制 $u", onClick = {
                                    scope.launch {
                                        clipboard.setClipEntry(ClipData.newPlainText("web-url", u).toClipEntry())
                                        app.conversations.notify("已复制 $u")
                                    }
                                })
                            }
                            CompactActionButton("本机预览", tonal = true, onClick = {
                                openExternalBrowserUrl(context, primaryUrl)
                            })
                        }
                    }
                }
            }
            Text("支持拖拽上传、批量 ZIP、在线编辑、音视频预览、分享管理与剪贴板。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
    }

    SectionHeader("已配对浏览器设备 · ${snap.devices.size}") {
        if (snap.devices.size > 1) {
            CompactActionButton("全部断开", danger = true, onClick = {
                app.mobileServers.webServer.revokeAllDevices()
                app.conversations.notify("已断开全部浏览器会话")
            })
        }
    }
    CrispCard {
        if (snap.devices.isEmpty()) {
            Text("暂无已配对的电脑或浏览器会话。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                snap.devices.forEach { dev ->
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(dev.name, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = G.ink)
                                Text("${dev.remoteIp} · 活跃 ${fmt.format(Date(dev.lastSeenAtMs))}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                            }
                            CompactActionButton("踢出", danger = true, onClick = { app.mobileServers.webServer.revokeDevice(dev.id) })
                        }
                    }
                }
            }
        }
    }

    if (showPinDialog) {
        CustomPairingCodeDialog(
            currentPin = snap.pairingCode,
            onConfirm = { pin ->
                runCatching { app.mobileServers.webServer.refreshPairingCode(pin.ifBlank { null }) }
                    .onSuccess {
                        showPinDialog = false
                        app.conversations.notify(if (pin.isBlank()) "已恢复随机 6 位配对码" else "已设置自定义配对码")
                    }
                    .onFailure { app.conversations.notify("配对码需为 4 至 12 位数字") }
            },
            onDismiss = { showPinDialog = false },
        )
    }
}

@Composable
private fun CustomPairingCodeDialog(
    currentPin: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var pin by remember(currentPin) { mutableStateOf(currentPin) }
    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "自定义 Web 配对码",
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(12) },
                    label = { Text("4 至 12 位数字，留空恢复随机") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            CompactActionButton(
                text = "保存",
                primary = true,
                enabled = pin.isEmpty() || pin.length in 4..12,
                onClick = { onConfirm(pin) },
            )
        },
        dismissButton = { CompactActionButton("取消", ghost = true, onClick = onDismiss) },
    )
}
