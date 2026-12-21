package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.server.ALL_MCP_TOOLS
import com.galiais.agent.engine.server.DEFAULT_BASIC_TOOLS
import com.galiais.agent.engine.server.McpAuditEntry
import com.galiais.agent.engine.server.McpAuditStatus
import com.galiais.agent.engine.server.McpClientToken
import com.galiais.agent.engine.server.McpServerConfig
import com.galiais.agent.engine.server.McpToolPreset
import com.galiais.agent.engine.server.MobileServerSnapshot
import com.galiais.agent.engine.server.PathAccessMode
import com.galiais.agent.engine.server.PathAclRule
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MobileMcpTabSection(
    app: GaliaisApplication,
    snap: MobileServerSnapshot,
    cfg: McpServerConfig,
    tokens: List<McpClientToken>,
    auditLogs: List<McpAuditEntry>,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val store = app.mobileServers.aclStore
    var portInput by androidx.compose.runtime.saveable.rememberSaveable(cfg.port) { mutableStateOf(cfg.port.toString()) }
    var showAddRule by remember { mutableStateOf(false) }
    var showAddToken by remember { mutableStateOf(false) }
    var revealedToken by remember { mutableStateOf<Pair<String, String>?>(null) }

    fun copyText(label: String, text: String) {
        scope.launch {
            clipboard.setClipEntry(ClipData.newPlainText(label, text).toClipEntry())
            app.conversations.notify("已复制$label")
        }
    }

    if (store.configCorrupted) {
        CrispCard(background = G.dangerTint, borderColor = G.danger.copy(alpha = 0.5f)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("路径权限配置损坏，已拒绝外部路径访问", style = SolTheme.typography.titleSmall, color = G.danger, fontWeight = FontWeight.SemiBold)
                Text("为防止越权读写，目前仅允许访问 Home 工作区。重新保存一次当前配置即可恢复。", style = SolTheme.typography.bodySmall, color = G.ink)
                PrimaryPillButton("重新保存并恢复 ACL", onClick = {
                    runCatching { store.saveConfig(cfg) }
                        .onSuccess { app.conversations.notify("已重置并保存 MCP ACL 配置") }
                        .onFailure { app.conversations.notify("保存失败：${it.message}") }
                })
            }
        }
    }

    // 1. 服务状态与监听配置
    CrispCard(
        modifier = Modifier.settingsAnchor(SettingsTarget.MCP),
        background = if (snap.mcpRunning) G.accentContainer.copy(alpha = 0.22f) else G.surface,
        borderColor = if (snap.mcpRunning) G.accent.copy(alpha = 0.45f) else G.border,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TagPill(
                    text = if (snap.mcpRunning) "运行中 · 端口 ${snap.mcpPort}" else "未启动",
                    fg = if (snap.mcpRunning) G.success else G.inkMuted,
                    bg = if (snap.mcpRunning) G.successTint else G.surfaceSubtle,
                )
                TagPill(
                    text = if (cfg.authEnabled) "Bearer 认证 · ${tokens.size}/32" else "免认证",
                    fg = if (cfg.authEnabled) G.accent else G.warning,
                    bg = if (cfg.authEnabled) G.accentContainer else G.warningTint,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                CompactActionButton(
                    text = if (snap.mcpRunning) "停止" else "启动",
                    primary = !snap.mcpRunning,
                    danger = snap.mcpRunning,
                    onClick = {
                        if (snap.mcpRunning) app.mobileServers.stopMcp() else app.mobileServers.startMcp()
                    },
                )
            }
            if (snap.mcpUrls.isNotEmpty()) {
                val primaryUrl = snap.mcpUrls.first()
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Streamable HTTP MCP 端点：", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                        snap.mcpUrls.forEach { u ->
                            Text(u, style = SolTextRole.CodeCaption.style(), color = G.ink)
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            CompactActionButton("复制地址", onClick = { copyText(" MCP 地址", primaryUrl) })
                            CompactActionButton("复制客户端 JSON", tonal = true, onClick = {
                                val mcpJson = JSONObject().put(
                                    "mcpServers",
                                    JSONObject().put(
                                        "galiais-mobile",
                                        JSONObject()
                                            .put("type", "http")
                                            .put("url", primaryUrl)
                                            .apply {
                                                if (cfg.authEnabled) {
                                                    put("headers", JSONObject().put("Authorization", "Bearer <在此替换为签发的Token>"))
                                                }
                                            },
                                    ),
                                ).toString(2)
                                copyText(" MCP 客户端配置 JSON", mcpJson)
                            })
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = portInput,
                    onValueChange = { portInput = it.filter(Char::isDigit).take(5) },
                    label = { Text("监听端口") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.weight(1f),
                )
                SecondaryPillButton("应用端口", onClick = {
                    val p = portInput.toIntOrNull()
                    if (p == null || p !in 1024..65535) {
                        app.conversations.notify("端口需在 1024~65535 之间")
                    } else {
                        runCatching { store.saveConfig(cfg.copy(port = p)) }
                            .onSuccess { app.conversations.notify("MCP 端口已设为 $p，重启服务后生效") }
                            .onFailure { app.conversations.notify("保存失败：${it.message}") }
                    }
                })
            }
            SettingsToggleRow(
                title = "允许局域网设备访问",
                subtitle = "开启监听 0.0.0.0；关闭仅监听 127.0.0.1（限本机与 ADB 转发）",
                checked = cfg.bindLan,
                onCheckedChange = { store.saveConfig(cfg.copy(bindLan = it)) },
            )
            SettingsToggleRow(
                modifier = Modifier.settingsAnchor(SettingsTarget.MCP_BALL),
                title = "后台保活悬浮球",
                subtitle = "服务运行时显示紧凑拖拽浮球防止系统冻结",
                checked = cfg.keepAliveBall,
                onCheckedChange = { enabled ->
                    if (enabled && !Settings.canDrawOverlays(context)) {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                        app.conversations.notify("请先授予悬浮窗权限")
                    }
                    store.saveConfig(cfg.copy(keepAliveBall = enabled))
                },
            )
        }
    }

    // 2. 首条命中路径 ACL 规则
    SectionLabel("路径规则按首条匹配项生效", Modifier.settingsAnchor(SettingsTarget.MCP_PATH))
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("默认读写 Home：${cfg.homeDir}", style = SolTextRole.CodeCaption.style(), color = G.accent)
            Text("不能通过规则开放 shared_prefs、令牌文件或 /proc 等敏感路径。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
            SolActionStrip(wrap = true) {
                Text(
                    "未命中规则默认：", style = SolTheme.typography.labelSmall, color = G.inkMuted,
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
                PathAccessMode.entries.forEach { m ->
                    SelectableChip(m.label, selected = cfg.defaultAllowOtherPaths == m, onClick = {
                        store.saveConfig(cfg.copy(defaultAllowOtherPaths = m))
                    })
                }
            }
            if (cfg.rules.isEmpty()) {
                Text("暂无自定义路径规则", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else {
                cfg.rules.forEachIndexed { idx, rule ->
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle, border = BorderStroke(D.hairline, G.border)) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("#${idx + 1}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Xxs))) {
                                Text(rule.path, style = SolTextRole.CodeCaption.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val (fg, bg) = when (rule.mode) {
                                    PathAccessMode.READ_WRITE -> G.success to G.successTint
                                    PathAccessMode.READ_ONLY -> G.accent to G.accentContainer
                                    PathAccessMode.DENY -> G.danger to G.dangerTint
                                }
                                TagPill(rule.mode.label, fg = fg, bg = bg, onClick = {
                                    val next = PathAccessMode.entries[(rule.mode.ordinal + 1) % PathAccessMode.entries.size]
                                    store.updateRuleMode(rule.id, next)
                                })
                            }
                            if (idx > 0) CompactActionButton("↑", onClick = { store.moveRule(idx, idx - 1) })
                            if (idx < cfg.rules.lastIndex) CompactActionButton("↓", onClick = { store.moveRule(idx, idx + 1) })
                            CompactActionButton("删", danger = true, onClick = { store.removeRule(rule.id) })
                        }
                    }
                }
            }
            SecondaryPillButton("新增路径规则", icon = GaliaisIcons.Add, onClick = { showAddRule = true })
        }
    }

    // 3. 多客户端 Bearer Token 认证
    McpTokensAndToolsCards(
        cfg = cfg,
        tokens = tokens,
        auditLogs = auditLogs,
        onToggleAuth = { store.saveConfig(cfg.copy(authEnabled = it)) },
        onAddTokenClick = { showAddToken = true },
        onRevokeToken = { store.revokeToken(it) },
        onSelectPreset = { preset ->
            val tools = when (preset) {
                McpToolPreset.ALL -> ALL_MCP_TOOLS
                McpToolPreset.BASIC_ONLY -> DEFAULT_BASIC_TOOLS
                McpToolPreset.CUSTOM -> cfg.enabledTools
            }
            store.saveConfig(cfg.copy(toolPreset = preset, enabledTools = tools))
        },
        onToggleTool = { toolName ->
            val next = if (toolName in cfg.enabledTools) cfg.enabledTools - toolName else cfg.enabledTools + toolName
            store.saveConfig(cfg.copy(toolPreset = McpToolPreset.CUSTOM, enabledTools = next))
        },
        onClearLogs = { store.clearFinishedLogs() },
    )

    if (showAddRule) {
        AddAclRuleDialog(
            onConfirm = { rawPath, mode ->
                runCatching { store.addRule(PathAclRule(UUID.randomUUID().toString(), rawPath.trim(), mode)) }
                    .onSuccess { showAddRule = false }
                    .onFailure { app.conversations.notify("路径规则无效：${it.message}") }
            },
            onDismiss = { showAddRule = false },
        )
    }
    if (showAddToken) {
        CreateTokenDialog(
            onConfirm = { name ->
                runCatching { store.createToken(name.trim()) }
                    .onSuccess { (tok, raw) ->
                        showAddToken = false
                        revealedToken = tok.name to raw
                    }
                    .onFailure { app.conversations.notify("签发失败：${it.message}") }
            },
            onDismiss = { showAddToken = false },
        )
    }
    revealedToken?.let { (name, raw) ->
        GaliaisAlertDialog(
            onDismissRequest = { revealedToken = null },
            title = "客户端令牌已生成，仅显示一次",
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("客户端：$name", style = SolTheme.typography.bodySmall, color = G.ink)
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Text(raw, style = SolTextRole.CodeCaption.style(), color = G.accent, modifier = Modifier.padding(10.dp))
                    }
                    Text("请立即复制保存，关闭后仅保留 SHA-256 摘要，不可再查明文。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                }
            },
            confirmButton = {
                CompactActionButton("复制 Token", primary = true, onClick = {
                    copyText(" Bearer Token", raw)
                    revealedToken = null
                })
            },
            dismissButton = { CompactActionButton("关闭", ghost = true, onClick = { revealedToken = null }) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpTokensAndToolsCards(
    cfg: McpServerConfig,
    tokens: List<McpClientToken>,
    auditLogs: List<McpAuditEntry>,
    onToggleAuth: (Boolean) -> Unit,
    onAddTokenClick: () -> Unit,
    onRevokeToken: (String) -> Unit,
    onSelectPreset: (McpToolPreset) -> Unit,
    onToggleTool: (String) -> Unit,
    onClearLogs: () -> Unit,
) {
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    SectionLabel("多客户端认证 Token", Modifier.settingsAnchor(SettingsTarget.MCP_AUTH))
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsToggleRow(
                title = "启用 Bearer Token 认证",
                subtitle = "按客户端独立签发，可随时吊销",
                checked = cfg.authEnabled,
                onCheckedChange = onToggleAuth,
            )
            tokens.forEach { tok ->
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(tok.name, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = G.ink)
                            val used = if (tok.lastUsedAtMs > 0L) "最近使用 ${fmt.format(Date(tok.lastUsedAtMs))}" else "尚未使用"
                            Text("${tok.preview} · $used", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                        }
                        CompactActionButton("吊销", danger = true, onClick = { onRevokeToken(tok.id) })
                    }
                }
            }
            SecondaryPillButton("签发客户端令牌 · ${tokens.size}/32", enabled = tokens.size < 32, onClick = onAddTokenClick)
        }
    }

    SectionLabel("MCP 工具开放范围", Modifier.settingsAnchor(SettingsTarget.MCP_TOOLS))
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                McpToolPreset.entries.forEach { preset ->
                    SelectableChip(preset.label, selected = cfg.toolPreset == preset, onClick = { onSelectPreset(preset) })
                }
            }
            if (cfg.toolPreset == McpToolPreset.CUSTOM) {
                Text("基础文件与传输工具 · ${DEFAULT_BASIC_TOOLS.size}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    DEFAULT_BASIC_TOOLS.sorted().forEach { tool ->
                        SelectableChip(tool, selected = tool in cfg.enabledTools, onClick = { onToggleTool(tool) })
                    }
                }
                val extTools = (ALL_MCP_TOOLS - DEFAULT_BASIC_TOOLS).sorted()
                Text("高级手机操控与 Shell 工具 · ${extTools.size}", style = SolTheme.typography.labelSmall, color = G.warning)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    extTools.forEach { tool ->
                        SelectableChip(tool, selected = tool in cfg.enabledTools, onClick = { onToggleTool(tool) })
                    }
                }
            } else {
                val activeCount = if (cfg.toolPreset == McpToolPreset.ALL) ALL_MCP_TOOLS.size else DEFAULT_BASIC_TOOLS.size
                Text("已开放 $activeCount 个工具，支持大文件传输和 SHA-256 校验。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
            }
        }
    }

    SectionLabel("实时调用审计日志 · ${auditLogs.size}", Modifier.settingsAnchor(SettingsTarget.MCP_AUDIT))
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("最多保留最近 200 条外部工具调用轨迹", style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                if (auditLogs.isNotEmpty()) CompactActionButton("清空", onClick = onClearLogs)
            }
            if (auditLogs.isEmpty()) {
                Text("暂无外部 MCP 工具调用记录。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else {
                auditLogs.take(30).forEach { entry ->
                    val (stLabel, fg, bg) = when (entry.status) {
                        McpAuditStatus.RUNNING -> Triple("运行中", G.accent, G.accentContainer)
                        McpAuditStatus.SUCCESS -> Triple("${entry.durationMs}ms", G.success, G.successTint)
                        McpAuditStatus.ERROR -> Triple("失败", G.danger, G.dangerTint)
                    }
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                TagPill(stLabel, fg = fg, bg = bg)
                                Text(entry.toolName, style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${entry.clientName} · ${fmt.format(Date(entry.startedAtMs))}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                            }
                            if (entry.argsSummary.isNotBlank()) {
                                Text(entry.argsSummary, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (entry.resultSummary.isNotBlank()) {
                                Text(entry.resultSummary, style = SolTextRole.CodeCaption.style(), color = if (entry.status == McpAuditStatus.ERROR) G.danger else G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddAclRuleDialog(onConfirm: (String, PathAccessMode) -> Unit, onDismiss: () -> Unit) {
    var path by remember { mutableStateOf("/storage/emulated/0") }
    var mode by remember { mutableStateOf(PathAccessMode.READ_ONLY) }
    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "新增路径 ACL 规则",
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(value = path, onValueChange = { path = it }, label = { Text("绝对路径前缀") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                SolActionStrip(wrap = true) {
                    PathAccessMode.entries.forEach { m ->
                        SelectableChip(m.label, selected = mode == m, onClick = { mode = m })
                    }
                }
            }
        },
        confirmButton = { CompactActionButton("添加", primary = true, enabled = path.startsWith("/"), onClick = { onConfirm(path, mode) }) },
        dismissButton = { CompactActionButton("取消", ghost = true, onClick = onDismiss) },
    )
}

@Composable
private fun CreateTokenDialog(onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("My-PC-IDE") }
    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "签发客户端 Token",
        text = {
            GaliaisTextField(value = name, onValueChange = { name = it }, label = { Text("客户端名称") }, singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
        },
        confirmButton = { CompactActionButton("签发", primary = true, enabled = name.isNotBlank(), onClick = { onConfirm(name) }) },
        dismissButton = { CompactActionButton("取消", ghost = true, onClick = onDismiss) },
    )
}
