package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.PcHostDraft
import com.galiais.agent.engine.PcHostInfo
import com.galiais.agent.engine.PcWindowItem
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PcHostEditorSheet(
    app: GaliaisApplication,
    initial: PcHostInfo?,
    prefillDraft: PcHostDraft? = null,
    sshAliases: List<String>,
    onDismiss: () -> Unit,
    onSave: suspend (PcHostDraft, Boolean) -> Unit,
) {
    val initDraft = remember(initial, prefillDraft) {
        when {
            initial != null -> PcHostDraft.fromHost(initial)
            prefillDraft != null -> prefillDraft
            else -> PcHostDraft()
        }
    }
    var name by remember(initDraft) { mutableStateOf(initDraft.name) }
    var idDraft by remember(initDraft) { mutableStateOf(initDraft.id) }
    var osVal by remember(initDraft) { mutableStateOf(initDraft.os) }
    var transport by remember(initDraft) { mutableStateOf(initDraft.transport) }
    var address by remember(initDraft) { mutableStateOf(initDraft.address) }
    var sshPort by remember(initDraft) { mutableStateOf(initDraft.sshPort.toString()) }
    var portText by remember(initDraft) { mutableStateOf(initDraft.port.toString()) }
    var url by remember(initDraft) { mutableStateOf(initDraft.url) }
    var relayUrl by remember(initDraft) { mutableStateOf(initDraft.relayUrl) }
    var relaySecret by remember(initDraft) { mutableStateOf(initDraft.relaySecret) }
    var pairId by remember(initDraft) { mutableStateOf(initDraft.pairId) }
    var sshAlias by remember(initDraft) { mutableStateOf(initDraft.sshAlias) }
    var tls by remember(initDraft) { mutableStateOf(initDraft.tls) }
    var tlsFingerprint by remember(initDraft) { mutableStateOf(initDraft.tlsFingerprint) }
    var mac by remember(initDraft) { mutableStateOf(initDraft.mac) }
    var permissionLevel by remember(initDraft) { mutableStateOf(initDraft.permissionLevel) }
    var allowForeground by remember(initDraft) { mutableStateOf(initDraft.allowForeground) }
    var token by remember(initDraft) { mutableStateOf(initDraft.token) }
    var usbAutoFilledToken by remember(initDraft) { mutableStateOf(false) }
    var usbFetchingToken by remember { mutableStateOf(false) }
    var usbAutoFillStatus by remember { mutableStateOf<String?>(null) }
    var usbAutoFillError by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }

    suspend fun autoFillUsbToken(silentFailure: Boolean) {
        if (transport != "usb" || usbFetchingToken) return
        val targetPort = portText.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: 29840
        usbFetchingToken = true
        usbAutoFillError = null
        try {
            val res = app.computerUse.fetchUsbPairingDraft(port = targetPort, pairId = pairId)
            if (transport != "usb") return
            val d = res.draft
            token = d.token
            usbAutoFilledToken = true
            if (name.isBlank()) name = d.name
            if (initial == null && idDraft.isBlank()) idDraft = d.id
            if (osVal == "auto" && d.os.isNotBlank()) osVal = d.os
            if (pairId.isBlank() && d.pairId.isNotBlank()) pairId = d.pairId
            if (mac.isBlank() && d.mac.isNotBlank()) mac = d.mac
            tls = d.tls
            if (d.tls && d.tlsFingerprint.isNotBlank()) tlsFingerprint = d.tlsFingerprint
            usbAutoFillStatus = "已通过 USB 直连自动填入配对令牌 · ${res.latencyMs} ms"
            error = null
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (e: Exception) {
            usbAutoFillStatus = null
            if (!silentFailure) {
                usbAutoFillError = e.message ?: "未检测到 USB 直连电脑"
            }
        } finally {
            usbFetchingToken = false
        }
    }

    LaunchedEffect(initial, transport, initDraft) {
        if (initial == null && transport == "usb" && token.isBlank() && app.runtime.hubAvailable) {
            autoFillUsbToken(silentFailure = true)
        }
    }

    GaliaisSheetScaffold(
        title = if (initial == null) "添加远程电脑" else "编辑电脑 · ${initial.name}",
        subtitle = if (transport == "usb") "USB 直连会自动获取并填入配对令牌。" else "局域网与远程连接需手动输入电脑端配对令牌。",
        onDismiss = { if (!saving) onDismiss() },
        footer = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                error?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger, maxLines = 3) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryPillButton("取消", enabled = !saving, onClick = onDismiss)
                    PrimaryPillButton(if (saving) "保存中" else "保存", enabled = !saving, modifier = Modifier.weight(1f), onClick = {
                        val n = name.trim()
                        if (n.isBlank()) { error = "请填写主机名称"; return@PrimaryPillButton }
                        if (initial == null && token.isBlank()) { error = "请输入电脑端生成的配对令牌"; return@PrimaryPillButton }
                        if (transport == "ssh" && sshAlias.isBlank()) { error = "SSH 隧道模式需填写 SSH 主机别名"; return@PrimaryPillButton }
                        if (transport == "relay" && relayUrl.isBlank()) { error = "公网中继模式需填写中继服务器地址"; return@PrimaryPillButton }
                        if (transport == "relay" && relaySecret.isBlank() && initial?.hasRelaySecret != true) {
                            error = "请输入与中继服务器一致的密钥"
                            return@PrimaryPillButton
                        }
                        if (transport == "lan" && address.isBlank()) { error = "局域网模式需填写电脑 IP"; return@PrimaryPillButton }
                        val port = if (transport == "relay" || transport == "public") initDraft.port else portText.trim().toIntOrNull()
                        if (port == null || port !in 1..65535) { error = "电脑代理端口应在 1 到 65535 之间"; return@PrimaryPillButton }
                        val ssh = sshPort.trim().toIntOrNull()
                        if (transport == "ssh" && (ssh == null || ssh !in 1..65535)) { error = "SSH 端口应在 1 到 65535 之间"; return@PrimaryPillButton }
                        if (transport == "public" && !url.startsWith("https://") && !url.startsWith("http://")) {
                            error = "请填写完整的公网地址"
                            return@PrimaryPillButton
                        }
                        val effectiveTls = when (transport) {
                            "public" -> url.trim().startsWith("https://", ignoreCase = true)
                            "relay" -> relayUrl.trim().startsWith("https://", ignoreCase = true)
                            "ssh" -> false
                            else -> tls
                        }
                        val draft = PcHostDraft(
                            id = (initial?.id ?: idDraft).trim(),
                            name = n,
                            os = osVal,
                            transport = transport,
                            address = if (transport == "usb") "127.0.0.1" else address.trim(),
                            port = port,
                            sshPort = if (transport == "ssh") checkNotNull(ssh) else initDraft.sshPort,
                            broadcast = initDraft.broadcast,
                            url = if (transport == "public") url.trim() else "",
                            relayUrl = relayUrl.trim(),
                            relaySecret = relaySecret.trim(),
                            pairId = pairId.trim(),
                            sshAlias = sshAlias.trim(),
                            tls = effectiveTls,
                            tlsFingerprint = if (effectiveTls) tlsFingerprint.trim() else "",
                            mac = mac.trim(),
                            permissionLevel = permissionLevel,
                            allowForeground = allowForeground,
                            token = token.trim(),
                            setDefault = initial?.isDefault ?: true,
                        )
                        saving = true
                        error = null
                        scope.launch {
                            try {
                                onSave(draft, initial != null)
                                onDismiss()
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (failure: Exception) {
                                error = failure.message ?: "保存失败"
                            } finally { saving = false }
                        }
                    })
                }
            }
        },
    ) {
        Text("连接模式", style = SolTheme.typography.labelMedium, color = G.inkMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "usb" to "USB 直连",
                "lan" to "局域网",
                "ssh" to "SSH 隧道",
                "public" to "公网直连",
                "relay" to "公网中继",
            ).forEach { (id, label) ->
                SelectableChip(label, enabled = !saving, selected = transport == id, onClick = {
                    val prevTransport = transport
                    transport = id
                    if (id == "lan" && address == "127.0.0.1") address = ""
                    if (prevTransport == "usb" && id != "usb") {
                        if (usbAutoFilledToken) {
                            token = ""
                            usbAutoFilledToken = false
                        }
                        usbAutoFillStatus = null
                        usbAutoFillError = null
                    }
                })
            }
        }
        GaliaisTextField(
            enabled = !saving,
            value = name, onValueChange = { name = it },
            label = { Text("电脑名称") }, singleLine = true,
            shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth(),
        )
        if (initial == null) {
            GaliaisTextField(
                enabled = !saving,
                value = idDraft, onValueChange = { idDraft = it.trim() },
                label = { Text("主机 ID，留空自动生成") }, singleLine = true,
                shape = D.fieldShape, colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
            )
        }
        AnimatedTabContent(
            transport, Modifier.fillMaxWidth(),
            tabOrder = listOf("usb", "lan", "ssh", "public", "relay"), label = "pcTransport",
        ) { method ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
                when (method) {
                    "usb" -> {
                        CrispCard(
                            background = if (usbAutoFilledToken) G.successTint else G.surfaceSubtle,
                            borderColor = if (usbAutoFilledToken) G.success.copy(alpha = 0.45f) else G.border,
                            padding = PaddingValues(10.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        when {
                                            usbFetchingToken -> "正在通过 USB 直连获取配对令牌…"
                                            usbAutoFilledToken -> usbAutoFillStatus ?: "已通过 USB 直连自动填入配对令牌"
                                            else -> "USB 插线连接后可自动读取配对令牌，无需手动抄写。"
                                        },
                                        style = SolTheme.typography.bodySmall,
                                        color = if (usbAutoFilledToken) G.success else G.inkMuted,
                                        modifier = Modifier.weight(1f),
                                    )
                                    CompactActionButton(
                                        text = if (usbFetchingToken) "获取中…" else if (usbAutoFilledToken) "重新获取" else "自动填入",
                                        tonal = true,
                                        enabled = !saving && !usbFetchingToken && app.runtime.hubAvailable,
                                        onClick = { scope.launch { autoFillUsbToken(silentFailure = false) } },
                                    )
                                }
                                if (usbAutoFillError != null) {
                                    Text(usbAutoFillError!!, style = SolTheme.typography.labelSmall, color = G.danger)
                                }
                                if (!usbAutoFilledToken) {
                                    Text(
                                        "如未自动建立通道，可在电脑运行 adb reverse tcp:${portText.ifBlank { "29840" }} tcp:${portText.ifBlank { "29840" }}。",
                                        style = SolTheme.typography.labelSmall,
                                        color = G.inkSubtle,
                                    )
                                }
                            }
                        }
                    }
                    "ssh" -> {
                        if (sshAliases.isNotEmpty()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                sshAliases.take(6).forEach { alias ->
                                    SelectableChip(alias, enabled = !saving, selected = sshAlias == alias, onClick = { sshAlias = alias })
                                }
                            }
                        }
                        GaliaisTextField(
                            enabled = !saving,
                            value = sshAlias, onValueChange = { sshAlias = it.trim() },
                            label = { Text("SSH 别名或 user@host") }, singleLine = true,
                            shape = D.fieldShape, colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            enabled = !saving,
                            value = sshPort, onValueChange = { sshPort = it },
                            label = { Text("SSH 端口") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    "relay" -> {
                        GaliaisTextField(
                            enabled = !saving,
                            value = relayUrl, onValueChange = { relayUrl = it.trim() },
                            label = { Text("公网中继地址") }, singleLine = true,
                            shape = D.fieldShape, colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            enabled = !saving,
                            value = pairId, onValueChange = { pairId = it.trim() },
                            label = { Text("中继配对 ID，须与电脑端一致") }, singleLine = true,
                            shape = D.fieldShape, colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            enabled = !saving,
                            value = relaySecret, onValueChange = { relaySecret = it.trim() },
                            label = { Text(if (initial?.hasRelaySecret == true) "中继密钥，留空保留原值" else "中继密钥") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    "public" -> {
                        GaliaisTextField(
                            enabled = !saving,
                            value = url, onValueChange = { url = it.trim() },
                            label = { Text("公网代理完整地址") }, singleLine = true,
                            shape = D.fieldShape, colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    else -> {
                        GaliaisTextField(
                            enabled = !saving,
                            value = address, onValueChange = { address = it.trim() },
                            label = { Text("局域网 IP 或主机名") }, singleLine = true,
                            shape = D.fieldShape, colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (method != "relay" && method != "public") {
                    GaliaisTextField(
                        enabled = !saving,
                        value = portText, onValueChange = { portText = it },
                        label = { Text("电脑代理端口，默认 29840") }, singleLine = true,
                        shape = D.fieldShape, colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        GaliaisTextField(
            enabled = !saving,
            value = token,
            onValueChange = {
                token = it.trim()
                usbAutoFilledToken = false
                usbAutoFillStatus = null
            },
            label = {
                Text(
                    when {
                        initial != null -> "配对令牌，留空不变"
                        transport == "usb" && usbAutoFilledToken -> "配对令牌 · USB 自动填入"
                        transport == "usb" -> "配对令牌 · USB 自动填入或手填"
                        else -> "电脑端配对令牌"
                    },
                )
            },
            singleLine = true, visualTransformation = PasswordVisualTransformation(),
            shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth(),
        )
        Text("安全权限档位", style = SolTheme.typography.labelMedium, color = G.inkMuted)
        SegmentedPillBar(
            options = listOf("observe" to "只读观察", "operate" to "常规操控", "admin" to "完全管理"),
            selected = permissionLevel, enabled = !saving,
            onSelect = { permissionLevel = it },
        )
        SettingsToggleRow(
            title = "允许 Agent 控制当前桌面", subtitle = "关闭后使用后台浏览器；独立桌面需 --dedicated-desktop",
            enabled = !saving, checked = allowForeground, onCheckedChange = { allowForeground = it },
        )
        Text("目标操作系统", style = SolTheme.typography.labelMedium, color = G.inkMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("auto" to "自动", "windows" to "Windows", "macos" to "macOS", "linux" to "Linux").forEach { (id, label) ->
                SelectableChip(label, enabled = !saving, selected = osVal == id, onClick = { osVal = id })
            }
        }
        GaliaisTextField(
            enabled = !saving,
            value = mac, onValueChange = { mac = it.trim() },
            label = { Text("唤醒用 MAC 地址") }, singleLine = true,
            shape = D.fieldShape, colors = galiaisTextFieldColors(),
            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
        )
        AnimatedExpandable(transport == "lan" || transport == "public" || transport == "usb") {
            SettingsToggleRow(
                title = "启用 HTTPS / TLS 加密",
                subtitle = "开启 --auto-tls 或公网连接时建议固定证书指纹",
                checked = tls, enabled = !saving,
                onCheckedChange = { tls = it },
            )
            AnimatedExpandable(tls || (transport == "public" && url.trim().startsWith("https://", ignoreCase = true))) {
                GaliaisTextField(
                    enabled = !saving,
                    value = tlsFingerprint, onValueChange = { tlsFingerprint = it.trim() },
                    label = { Text("自签名证书 SHA-256 指纹") }, singleLine = true,
                    shape = D.fieldShape, colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        AnimatedExpandable(transport == "relay" && relayUrl.trim().startsWith("https://", ignoreCase = true)) {
            GaliaisTextField(
                enabled = !saving,
                value = tlsFingerprint, onValueChange = { tlsFingerprint = it.trim() },
                label = { Text("中继证书 SHA-256 指纹") }, singleLine = true,
                shape = D.fieldShape, colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono), modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun PcPastePairSheet(
    app: GaliaisApplication,
    onDismiss: () -> Unit,
    onParsed: (PcHostDraft) -> Unit,
) {
    PasteImportSheet(
        app = app,
        title = "粘贴电脑配对 JSON",
        subtitle = "粘贴电脑端代理输出的配对 JSON",
        placeholder = "{\"id\":\"my-pc\",\"transport\":\"usb\",\"address\":\"127.0.0.1\",\"port\":29840,\"token\":\"...\"}",
        confirmLabel = "下一步",
        onDismiss = onDismiss,
        onImport = { raw ->
            try {
                val draft = PcHostDraft.parsePairingJson(raw)
                onParsed(draft)
                null
            } catch (e: Exception) {
                e.message ?: "无法解析配对 JSON"
            }
        },
    )
}

@Composable
internal fun PcAgentSetupGuideDialog(app: GaliaisApplication, onDismiss: () -> Unit) {
    fun copyCmd(label: String, cmd: String) {
        app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, cmd))
        app.conversations.notify("已复制：$label")
    }
    val blocks = listOf(
        Triple(
            "启用原生版自启动和系统托盘",
            "开机后台驻留托盘；USB 自动配对，局域网或远程请复制令牌",
            "galiais-desktop.exe --host 0.0.0.0 --port 29840 --auto-tls --permission operate --install",
        ),
        Triple(
            "Windows 安装脚本",
            "配置登录自启、托盘驻留与 USB 自动识别",
            "powershell -ExecutionPolicy Bypass -File pc-agent/install-windows.ps1 -BindHost 0.0.0.0 -Port 29840",
        ),
        Triple(
            "macOS / Linux 安装后台自启守护",
            "注册登录自启与 USB 识别；卸载请加 --uninstall-service",
            "./galiais-desktop --host 0.0.0.0 --port 29840 --auto-tls --install",
        ),
        Triple(
            "公网中继",
            "公网服务器、电脑代理与手机需使用同一中继密钥",
            "node pc-agent/galiais-relay.mjs --port 29845 --secret YOUR_RELAY_SECRET\ngaliais-desktop --relay https://your-relay --pair-id my-pc --relay-secret YOUR_RELAY_SECRET --install",
        ),
    )
    GaliaisSheetScaffold(
        title = "电脑代理启动指南",
        subtitle = "选择与电脑系统和连接方式对应的命令。",
        onDismiss = onDismiss,
        footer = { SecondaryPillButton("关闭", modifier = Modifier.fillMaxWidth(), onClick = onDismiss) },
    ) {
        blocks.forEach { (title, desc, cmd) ->
            CrispCard(padding = PaddingValues(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(title, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                            Text(desc, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                        }
                        CompactActionButton(text = "复制", tonal = true, onClick = { copyCmd(title, cmd) })
                    }
                    CrispCard(background = G.surfaceSubtle, padding = PaddingValues(10.dp)) {
                        SelectionContainer {
                            Text(cmd, style = SolTextRole.CodeCaption.style(), color = G.ink, lineHeight = 16.sp)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PcWindowsListSheet(
    hostName: String,
    windows: List<PcWindowItem>,
    loading: Boolean,
    onAction: (action: String, win: PcWindowItem) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    GaliaisSheetScaffold(
        title = "$hostName · 桌面窗口 · ${windows.size}",
        subtitle = "管理远程桌面窗口",
        onDismiss = onDismiss,
        footer = {
            SecondaryPillButton("刷新列表", onClick = onRefresh)
            Spacer(Modifier.weight(1f))
            PrimaryPillButton("关闭", onClick = onDismiss)
        },
    ) {
        if (loading) {
            Text("正在读取窗口列表…", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
        } else if (windows.isEmpty()) {
            CrispCard { Text("未检测到可见窗口，请确认电脑已解锁。", style = SolTheme.typography.bodySmall, color = G.inkMuted) }
        } else {
            CrispCard(padding = PaddingValues(0.dp)) {
                windows.forEachIndexed { idx, w ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(w.title.ifBlank { "无标题" }, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            if (w.active) TagPill("当前焦点", fg = G.success, bg = G.successTint)
                        }
                        Text("${w.process} · PID ${w.pid} · ${w.width}×${w.height}", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            CompactActionButton(text = "聚焦", tonal = true, onClick = { scope.launch { onAction("focus", w) } })
                            CompactActionButton(text = "最大化", onClick = { scope.launch { onAction("maximize", w) } })
                            CompactActionButton(text = "最小化", onClick = { scope.launch { onAction("minimize", w) } })
                            CompactActionButton(text = "关闭", danger = true, onClick = { scope.launch { onAction("close", w) } })
                        }
                    }
                    if (idx < windows.lastIndex) Hairline()
                }
            }
        }
    }
}
