package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.DEFAULT_WORKSPACE
import com.galiais.agent.engine.SessionCopyMode
import com.galiais.agent.engine.SessionCopyRequest
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SessionCopyDialog(
    app: GaliaisApplication,
    source: ConversationSummary,
    onDismiss: () -> Unit,
    onCopied: (ConversationKey) -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    val allTargets = remember(settings.agentProfiles) {
        AgentCatalog.all().filter { AgentCatalog.baseEngineOf(it.id) in setOf("codex", "claude", "antigravity", "pi") }
    }
    val sourceBase = remember(source.key.engine.id) { AgentCatalog.baseEngineOf(source.key.engine.id) }
    val sourceEnvId = app.settings.conversationLinuxEnvId(source.key.route)
    val sourceEnvName = remember(sourceEnvId, settings.linuxEnvs) {
        settings.linuxEnvs.firstOrNull { it.id == sourceEnvId }?.name ?: sourceEnvId
    }

    var targetAgentId by remember {
        mutableStateOf(allTargets.firstOrNull { it.id != source.key.engine.id }?.id ?: source.key.engine.id)
    }
    val targetBase = remember(targetAgentId, settings.agentProfiles) { AgentCatalog.baseEngineOf(targetAgentId) }
    val supportsNative = sourceBase == targetBase && sourceBase in setOf("codex", "claude", "antigravity", "pi", "opencode2", "omp")

    // 按目标 Agent 重置：切回同引擎时恢复原生忠实复制，避免残留跨引擎的上下文桥接模式。
    var selectedMode by remember(supportsNative) {
        mutableStateOf(if (supportsNative) SessionCopyMode.NATIVE_FIDELITY else SessionCopyMode.CONTEXT_BRIDGE)
    }
    var targetLinuxEnvId by remember(targetAgentId, settings.linuxEnvs, settings.agentProfiles) {
        val prof = settings.agentProfiles.firstOrNull { it.id == targetAgentId }
        mutableStateOf(prof?.defaultLinuxEnvId ?: settings.defaultLinuxEnv().id)
    }
    var targetCwd by remember { mutableStateOf(source.cwd ?: DEFAULT_WORKSPACE) }
    var targetTitle by remember { mutableStateOf("${source.title.take(40)} 副本") }
    var includeImages by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    GaliaisSheetScaffold(
        title = "复制会话到其他环境",
        subtitle = "复制不会修改原会话",
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !busy, onClick = onDismiss)
            PrimaryPillButton(
                text = if (busy) "正在复制…" else "复制并打开",
                enabled = !busy && allTargets.any { it.id == targetAgentId },
                modifier = Modifier.weight(1f),
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        runCatching {
                            val prof = settings.agentProfiles.firstOrNull { it.id == targetAgentId }
                            app.agentProfiles.copySession(
                                SessionCopyRequest(
                                    sourceEngineId = source.key.engine.id,
                                    sourceSessionId = source.key.id,
                                    sourceLinuxEnvId = sourceEnvId,
                                    targetProfileId = targetAgentId,
                                    targetBaseEngineId = targetBase,
                                    targetLinuxEnvId = targetLinuxEnvId,
                                    targetCwd = targetCwd.ifBlank { DEFAULT_WORKSPACE },
                                    mode = selectedMode,
                                    includeImages = includeImages,
                                    targetTitle = targetTitle.trim(),
                                    targetProviderId = prof?.providerId,
                                    targetModel = prof?.model,
                                ),
                            )
                        }.onSuccess { key ->
                            busy = false
                            onCopied(key)
                        }.onFailure { err ->
                            busy = false
                            errorText = err.message ?: "会话复制失败"
                        }
                    }
                },
            )
        },
    ) {
        CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AgentAppIcon(engine = source.key.engine, size = 20.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(source.title, style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${source.key.engine.label} · $sourceEnvName", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
        }

        SectionLabel("目标 Agent")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            allTargets.forEach { m ->
                SelectableChip(
                    text = m.name,
                    selected = targetAgentId == m.id,
                    onClick = {
                        targetAgentId = m.id
                        selectedMode = if (AgentCatalog.baseEngineOf(m.id) != sourceBase) {
                            SessionCopyMode.CONTEXT_BRIDGE
                        } else {
                            SessionCopyMode.NATIVE_FIDELITY
                        }
                    },
                )
            }
        }

        if (settings.linuxEnvs.size > 1) {
            SectionLabel("目标 Linux 环境")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                settings.linuxEnvs.forEach { env ->
                    SelectableChip(
                        text = env.name,
                        selected = targetLinuxEnvId == env.id,
                        onClick = { targetLinuxEnvId = env.id },
                    )
                }
            }
        }

        SectionLabel("复制方式")
        CrispCard(padding = PaddingValues(0.dp)) {
            SessionCopyMode.entries.forEachIndexed { idx, mode ->
                val enabled = mode != SessionCopyMode.NATIVE_FIDELITY || supportsNative
                val active = selectedMode == mode
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (active) G.accentContainer.copy(alpha = 0.42f) else G.surface)
                        .then(if (enabled) Modifier.clickable { selectedMode = mode } else Modifier)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            mode.label,
                            style = SolTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (enabled) G.ink else G.inkSubtle,
                        )
                        if (!enabled) {
                            TagPill("当前组合不可用", fg = G.inkSubtle, bg = G.surfaceSubtle)
                        } else if (active) {
                            TagPill("已选择", fg = G.accent, bg = G.accentContainer)
                        }
                    }
                    Text(mode.description, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                if (idx < SessionCopyMode.entries.lastIndex) Hairline()
            }
        }

        GaliaisTextField(
            value = targetCwd,
            onValueChange = { targetCwd = it },
            label = { Text("目标工作目录") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
            modifier = Modifier.fillMaxWidth(),
        )
        GaliaisTextField(
            value = targetTitle,
            onValueChange = { targetTitle = it },
            label = { Text("新会话标题") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )

        CrispCard(padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
            SettingsToggleRow(
                title = "同步对话图片附件",
                subtitle = "将图片附件复制到目标会话，删除源会话后仍可使用",
                checked = includeImages,
                onCheckedChange = { includeImages = it },
            )
        }

        if (!errorText.isNullOrBlank()) {
            Text(errorText!!, style = SolTheme.typography.bodySmall, color = G.danger)
        }
    }
}
