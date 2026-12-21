package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ReloadAction
import com.galiais.agent.engine.ReloadPhase
import com.galiais.agent.engine.ReloadRequest
import kotlinx.coroutines.delay

@Composable
internal fun ChatAgentReloadNotice(
    app: GaliaisApplication, key: ConversationKey, cwd: String?, ready: Boolean, running: Boolean,
    onDetails: () -> Unit,
) {
    val id = key.engine.id
    if (!ready || AgentCatalog.find(id) == null) return
    val updater = app.conversations.cliUpdates
    val changes by updater.changes.collectAsStateWithLifecycle()
    val reloads by updater.reloads.collectAsStateWithLifecycle()
    val status = reloads[id]
    val hint = changes[id to cwd]?.hint
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val watch = LocalPageAnimationsActive.current && !running && status?.pending != true
    LaunchedEffect(key, cwd, lifecycle, watch) {
        if (!watch || !app.runtime.isServiceReady) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(450)
            while (true) {
                updater.observeConfiguration(id, cwd)
                delay(30_000)
            }
        }
    }
    val pending = status?.pending == true
    val failure = status?.phase == ReloadPhase.Failed
    val showHint = !running && hint?.changed == true
    AnimatedExpandable(expanded = pending || failure || showHint) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val text = when {
                pending -> status.message
                failure -> "${status.request.action.label}未通过核对"
                hint?.configuration == true -> "Agent 配置已更新"
                else -> "MCP 或技能已更新"
            }
            Text(text, style = SolTheme.typography.bodySmall, color = if (failure) G.danger else G.inkMuted,
                modifier = Modifier.weight(1f))
            when {
                status?.phase == ReloadPhase.Waiting -> CompactActionButton("取消排队", { updater.cancelReload(id) })
                pending -> StatusProgressArc(color = G.accent, size = 16.dp, strokeWidth = 2.dp)
                failure -> {
                    CompactActionButton("详情", onDetails, tonal = true)
                    CompactActionButton("关闭", { updater.cancelReload(id) }, ghost = true)
                }
                showHint -> {
                    val tools = !hint.configuration && (key.engine.isCodexFamily || key.engine.isClaudeFamily)
                    CompactActionButton(if (tools) "重载" else "查看", {
                        if (tools) updater.schedule(ReloadRequest(id, ReloadAction.Tools, key, cwd)) else onDetails()
                    }, tonal = true)
                    CompactActionButton("忽略", { updater.dismissHint(id, cwd) }, ghost = true)
                }
            }
        }
    }
}

@Composable
internal fun ChatAgentReloadActions(app: GaliaisApplication, key: ConversationKey, cwd: String?) {
    val id = key.engine.id
    val agent = AgentCatalog.find(id) ?: return
    val updater = app.conversations.cliUpdates
    val reloads by updater.reloads.collectAsStateWithLifecycle()
    val runtime by app.runtime.snapshot.collectAsStateWithLifecycle()
    val status = reloads[id]
    val native = key.engine.isCodexFamily || key.engine.isClaudeFamily
    var confirm by remember(key) { mutableStateOf(false) }
    if (status?.pending == true) {
        val waiting = status.phase == ReloadPhase.Waiting
        SheetActionRow(GaliaisIcons.Refresh, status.message, if (waiting) "取消排队" else agent.name, enabled = waiting) {
            updater.cancelReload(id)
        }
        return
    }
    SheetActionRow(
        GaliaisIcons.Refresh, "重启当前 Agent",
        if (native) "仅重启 ${agent.name}，有任务时等待空闲" else "释放 ${agent.name} 进程，下次发送时启动",
        enabled = runtime.ready,
    ) { confirm = true }
    if (native) {
        SheetActionRow(
            GaliaisIcons.Plug, "重载 MCP 与技能",
            if (key.engine.isClaudeFamily) "刷新当前会话的 MCP、插件和技能" else "重新读取配置并核对工具列表",
            enabled = runtime.ready,
        ) { updater.schedule(ReloadRequest(id, ReloadAction.Tools, key, cwd)) }
    }
    if (status != null) {
        Text(status.message, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = SolTheme.typography.bodySmall, color = if (status.phase == ReloadPhase.Failed) G.danger else G.inkMuted)
    }
    if (confirm) {
        GaliaisConfirmDialog(
            title = "重启 ${agent.name}？",
            message = "使用此实例的会话会等待任务和审批结束。其他 Agent、终端和 SSH 保持连接。" +
                if (native) "" else "下次发送消息时启动新进程。",
            confirmText = "确认重启",
            onConfirm = {
                confirm = false
                updater.schedule(ReloadRequest(id, key = key, cwd = cwd))
            },
            onDismiss = { confirm = false },
        )
    }
}
