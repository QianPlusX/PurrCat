package com.galiais.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.jsonOf
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolControlSpec
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.resolveSolSegmentedTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AgentControlCenterDialog(
    app: GaliaisApplication,
    agentId: String,
    onClose: () -> Unit,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val scope = rememberCoroutineScope()
    val baseEngine = remember(agentId) { resolveControlBaseEngine(agentId) }
    var activeTab by remember { mutableStateOf(ControlCenterTab.Prompts) }
    var draft by remember(agentId) { mutableStateOf(AgentControlDraft()) }
    var savedBaseline by remember(agentId) { mutableStateOf(AgentControlDraft()) }
    var capture by remember(agentId) { mutableStateOf<WireCaptureSnapshot?>(null) }
    var defaultArtifactsPrompt by remember(agentId) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf("") }
    var showResetConfirm by remember { mutableStateOf(false) }
    var inheritOnReset by remember { mutableStateOf(false) }
    var showDiscardConfirm by remember { mutableStateOf(false) }

    val dirty = draft != savedBaseline
    val requestClose = {
        if (dirty && !busy) showDiscardConfirm = true else onClose()
    }
    BackHandler { requestClose() }

    fun loadFromHub() {
        if (!runtime.ready) return
        scope.launch {
            busy = true
            errorMessage = ""
            try {
                val res = app.hostOps.readAgentControl(agentId)
                val (parsed, parsedCapture, defArt) = withContext(Dispatchers.Default) {
                    Triple(
                        parseAgentControlDraft(res.optJSONObject("profile")),
                        parseWireCaptureSnapshot(res.optJSONObject("capture")),
                        res.optString("defaultArtifactsPrompt", ""),
                    )
                }
                AgentControlBadgeCache.put(agentId, parsed.enabled)
                draft = parsed
                savedBaseline = parsed
                capture = parsedCapture
                defaultArtifactsPrompt = defArt
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorMessage = e.message ?: "读取高级设置失败"
            } finally {
                busy = false
            }
        }
    }

    fun refreshCapture(clear: Boolean = false) {
        if (!runtime.ready) return
        scope.launch {
            try {
                val res = app.hostOps.readAgentControlCapture(agentId, clear = clear)
                capture = withContext(Dispatchers.Default) { parseWireCaptureSnapshot(res.optJSONObject("capture")) }
                statusMessage = if (clear) "已清除本地快照" else if (capture != null) "已刷新快照" else "暂无快照"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorMessage = e.message ?: "刷新抓包失败"
            }
        }
    }

    fun saveOverrides() {
        if (!runtime.ready || busy) return
        scope.launch {
            busy = true
            errorMessage = ""
            statusMessage = ""
            try {
                val payload = withContext(Dispatchers.Default) { serializeAgentControlDraft(draft) }
                val res = app.hostOps.writeAgentControl(agentId, payload)
                val (parsed, parsedCapture) = withContext(Dispatchers.Default) {
                    parseAgentControlDraft(res.optJSONObject("profile")) to parseWireCaptureSnapshot(res.optJSONObject("capture"))
                }
                AgentControlBadgeCache.put(agentId, parsed.enabled)
                draft = parsed
                savedBaseline = parsed
                capture = parsedCapture
                statusMessage = if (parsed.enabled) {
                    "已保存。启动参数变更后请重启 Agent。"
                } else {
                    "已保存。总开关已关闭，继续使用默认设置"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorMessage = e.message ?: "保存覆写失败"
            } finally {
                busy = false
            }
        }
    }

    val reloads by app.conversations.cliUpdates.reloads.collectAsState()
    val reload = reloads[agentId]
    val queued = reload?.phase == com.galiais.agent.engine.ReloadPhase.Waiting

    LaunchedEffect(agentId, runtime.ready) {
        if (runtime.ready) loadFromHub()
    }

    val engineTitle = when (baseEngine) {
        "codex" -> "Codex"
        "claude" -> "Claude Code"
        "antigravity" -> "Antigravity"
        "pi" -> "Pi"
        else -> agentId
    }
    val tabOptions = remember { ControlCenterTab.entries.map { it to it.label } }

    SubPageScaffold(
        title = "高级设置 · $engineTitle",
        onBack = requestClose,
        loading = busy,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
    ) {
        Column(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CrispCard {
                    SettingsToggleRow(
                        title = "启用自定义设置",
                        subtitle = if (draft.enabled) {
                            "可调整 $agentId 的内置提示词、工具列表和请求参数"
                        } else {
                            "已停用覆写和抓包"
                        },
                        checked = draft.enabled,
                        onCheckedChange = { draft = draft.copy(enabled = it) },
                    )
                }
                if (errorMessage.isNotBlank()) {
                    Text(errorMessage, style = SolTheme.typography.bodySmall, color = G.danger)
                } else if (statusMessage.isNotBlank()) {
                    Text(statusMessage, style = SolTheme.typography.bodySmall, color = G.accent)
                }
                GaliaisScrollableTabBar(
                    options = tabOptions,
                    selected = activeTab,
                    onSelect = { activeTab = it },
                )
            }
            Hairline()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                KeepAliveTabHost(
                    activeTab = activeTab.ordinal,
                    tabCount = ControlCenterTab.entries.size,
                    modifier = Modifier.fillMaxSize(),
                ) { tabIdx ->
                    val tab = ControlCenterTab.entries[tabIdx]
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (tab == ControlCenterTab.Prompts) {
                            item(key = "capture-consent") {
                                Column(verticalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Xs))) {
                                    SettingsToggleRow(
                                        title = "保存最近一次请求快照",
                                        subtitle = "包含系统提示词和工具名称，仅在启用覆写时记录到本机",
                                        checked = draft.captureEnabled,
                                        onCheckedChange = { draft = draft.copy(captureEnabled = it) },
                                    )
                                    if (capture != null) CompactActionButton("清除本地快照", enabled = !busy, onClick = { refreshCapture(true) })
                                    if (agentId != baseEngine) CompactActionButton("继承主配置", enabled = !busy, onClick = {
                                        inheritOnReset = true
                                        showResetConfirm = true
                                    })
                                }
                            }
                        }
                        when (tab) {
                            ControlCenterTab.Prompts -> promptControlTabItems(
                                baseEngine = baseEngine,
                                draft = draft.prompt,
                                capture = capture,
                                defaultArtifactsPrompt = defaultArtifactsPrompt,
                                onChange = { draft = draft.copy(prompt = it) },
                                onRefreshCapture = { refreshCapture() },
                                onBlockTool = { toolName ->
                                    val existing = parseControlLines(draft.tools.disallowedToolsText)
                                    if (toolName !in existing) {
                                        val nextList = (existing + toolName).joinToString("\n")
                                        draft = draft.copy(
                                            enabled = true,
                                            tools = draft.tools.copy(
                                                mode = if (draft.tools.mode == "default") "blocklist" else draft.tools.mode,
                                                disallowedToolsText = nextList,
                                            ),
                                        )
                                        statusMessage = "已将工具「$toolName」加入黑名单，请点击下方保存生效"
                                    }
                                },
                            )
                            ControlCenterTab.Injections -> injectionsControlTabItems(
                                baseEngine = baseEngine,
                                draft = draft.injections,
                                onChange = { draft = draft.copy(injections = it) },
                            )
                            ControlCenterTab.Tools -> toolsControlTabItems(
                                baseEngine = baseEngine,
                                draft = draft.tools,
                                capturedTools = capture?.originalToolNames.orEmpty(),
                                onChange = { draft = draft.copy(tools = it) },
                            )
                            ControlCenterTab.Wire -> wireControlTabItems(
                                baseEngine = baseEngine,
                                draft = draft.wire,
                                onChange = { draft = draft.copy(wire = it) },
                            )
                            ControlCenterTab.Runtime -> runtimeControlTabItems(
                                baseEngine = baseEngine,
                                draft = draft.runtime,
                                onChange = { draft = draft.copy(runtime = it) },
                            )
                        }
                        item(key = "bottom-spacer") { Spacer(Modifier.height(12.dp)) }
                    }
                }
            }
            Hairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SolButton(
                    text = if (dirty) "保存覆写 *" else "保存覆写",
                    enabled = runtime.ready && !busy,
                    onClick = { saveOverrides() },
                    variant = SolButtonVariant.Solid,
                    size = SolSize.Sm,
                    modifier = Modifier.weight(1f),
                )
                SolButton(
                    text = if (queued) "取消排队" else if (reload?.pending == true) "重启中" else "重启 Agent",
                    enabled = queued || runtime.ready && !busy && !dirty && reload?.pending != true,
                    onClick = {
                        if (queued) app.conversations.cliUpdates.cancelReload(agentId)
                        else app.conversations.cliUpdates.reloadEngine(agentId)
                    },
                    variant = SolButtonVariant.Tonal,
                    size = SolSize.Sm,
                )
                SolButton(
                    text = "恢复默认",
                    enabled = runtime.ready && !busy,
                    onClick = { inheritOnReset = false; showResetConfirm = true },
                    variant = SolButtonVariant.Tonal,
                    tone = SolTone.Warning,
                    size = SolSize.Sm,
                )
            }
        }
    }

    if (showResetConfirm) {
        GaliaisConfirmDialog(
            title = if (inheritOnReset) "继承主配置？" else "恢复默认设置？",
            message = if (inheritOnReset) "将删除 $agentId 的独立配置，跟随 $baseEngine。抓包保持关闭。" else "将清空 $agentId 的覆写并停用抓包。",
            confirmText = if (inheritOnReset) "继承主配置" else "恢复默认",
            danger = true,
            onConfirm = {
                showResetConfirm = false
                scope.launch {
                    busy = true
                    errorMessage = ""
                    try {
                        val res = app.hostOps.resetAgentControl(agentId, inherit = inheritOnReset)
                        val parsed = withContext(Dispatchers.Default) { parseAgentControlDraft(res.optJSONObject("profile")) }
                        AgentControlBadgeCache.put(agentId, parsed.enabled)
                        draft = parsed
                        savedBaseline = parsed
                        statusMessage = if (inheritOnReset) "已继承主配置" else "已恢复出厂默认配置"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errorMessage = e.message ?: "重置失败"
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = { showResetConfirm = false },
        )
    }

    if (showDiscardConfirm) {
        GaliaisConfirmDialog(
            title = "放弃未保存的覆写修改？",
            message = "当前更改尚未保存到磁盘。",
            confirmText = "放弃并退出",
            danger = true,
            dismissText = "继续编辑",
            onConfirm = { showDiscardConfirm = false; onClose() },
            onDismiss = { showDiscardConfirm = false },
        )
    }
}

@Composable
internal fun TriStateControlRow(
    title: String,
    subtitle: String,
    value: Boolean?,
    onChange: (Boolean?) -> Unit,
) {
    val g = G
    val d = D
    val seg = remember(g, d) { resolveSolSegmentedTokens(g, d) }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(title, style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
        if (subtitle.isNotBlank()) {
            Text(subtitle, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(D.segmentedShape)
                .background(seg.trackBg)
                .border(D.hairline, seg.trackBorder, D.segmentedShape)
                .padding(SolControlSpec.SegmentedTrackPadding),
            horizontalArrangement = Arrangement.spacedBy(SolControlSpec.SegmentedItemGap),
        ) {
            listOf(null to "默认", true to "强制开启", false to "强制关闭").forEach { (opt, label) ->
                val active = value == opt
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = SolControlSpec.SegmentedCompactHeight)
                        .clip(D.segmentedInnerShape)
                        .background(if (active) seg.activeBg else androidx.compose.ui.graphics.Color.Transparent)
                        .then(
                            if (active && seg.activeBorder.alpha > 0f) Modifier.border(D.hairline, seg.activeBorder, D.segmentedInnerShape)
                            else Modifier,
                        )
                        .clickable(role = Role.Tab) { if (!active) onChange(opt) }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = SolTheme.typography.labelMedium,
                        color = if (active) seg.activeFg else seg.inactiveFg,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ControlField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    supportingText: String = "",
    minLines: Int = 1,
    singleLine: Boolean = minLines == 1,
    mono: Boolean = false,
) {
    GaliaisTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = singleLine,
        minLines = minLines,
        maxLines = if (singleLine) 1 else 10,
        textStyle = if (mono) SolTheme.typography.bodySmall.copy(fontFamily = Mono) else SolTheme.typography.bodyMedium,
        label = { Text(label) },
        placeholder = if (placeholder.isNotBlank()) ({ Text(placeholder) }) else null,
        supportingText = if (supportingText.isNotBlank()) ({ Text(supportingText) }) else null,
    )
}
