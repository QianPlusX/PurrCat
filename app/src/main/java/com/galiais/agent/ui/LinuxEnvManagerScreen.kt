package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.LinuxEnvConfig
import com.galiais.agent.engine.LinuxEnvRuntimeState
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import kotlinx.coroutines.launch

@Composable
fun LinuxEnvManagerScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onOpenEnvTerminal: (String) -> Unit,
    onOpenAgentClones: (() -> Unit)? = null,
) {
    val settings by app.settings.state.collectAsStateWithLifecycle()
    val envStates by app.linuxEnvs.states.collectAsStateWithLifecycle()
    val activeTask by app.linuxEnvs.activeTask.collectAsStateWithLifecycle()
    var showCreate by remember { mutableStateOf(false) }

    ObserveLinuxEnvironments(app)

    SubPageScaffold(
        title = LINUX_MANAGEMENT_TITLE,
        onBack = onBack,
        snackbar = snackbar,
        loading = activeTask != null || envStates.values.any { it.measuring },
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            IconButton(onClick = { app.linuxEnvs.refreshAllStates() }) {
                SolIcon(GaliaisIcons.Refresh, contentDescription = "刷新状态", tint = G.ink, modifier = Modifier.size(19.dp))
            }
        },
    ) {
        val listState = rememberLazyListState()
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().solLazyListEdgeFade(listState),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
        ) {
            activeTask?.let { task ->
                item(key = "active-task") {
                    CrispCard(background = G.accentContainer.copy(alpha = 0.45f), borderColor = G.accent.copy(alpha = 0.5f)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(task, style = SolTheme.typography.titleSmall, color = G.ink)
                            GaliaisProgressBar(thin = false)
                        }
                    }
                }
            }

            item(key = "top-actions") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "新建环境",
                        icon = GaliaisIcons.Add,
                        onClick = { showCreate = true },
                        modifier = Modifier.weight(1f),
                    )
                    if (onOpenAgentClones != null) {
                        SecondaryPillButton(
                            text = "Agent 克隆",
                            icon = GaliaisIcons.Copy,
                            onClick = onOpenAgentClones,
                        )
                    }
                }
            }

            item(key = "list-header") {
                SectionHeader(title = "Linux 环境") {
                    TagPill("${settings.linuxEnvs.size} 个", fg = G.inkMuted, bg = G.surfaceSubtle)
                }
            }

            items(settings.linuxEnvs, key = { it.id }) { env ->
                LinuxEnvironmentCard(app, env, envStates[env.id] ?: LinuxEnvRuntimeState(env.id), onOpenDetail, onOpenEnvTerminal)
            }
        }
    }

    if (showCreate) {
        LinuxEnvCreateDialog(
            app = app,
            onDismiss = { showCreate = false },
            onCreated = { id ->
                showCreate = false
                onOpenDetail(id)
            },
        )
    }
}

internal const val LINUX_MANAGEMENT_TITLE = "Linux 管理"

@Composable
internal fun ObserveLinuxEnvironments(app: GaliaisApplication, id: String? = null) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, app, id) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { app.linuxEnvs.observeStates(id) }
    }
}

internal fun LinuxEnvRuntimeState.statusLabel(): String = when (phase) {
    "running" -> "运行中"
    "starting" -> "启动中"
    "installing" -> "准备中"
    "sleeping" -> "已休眠"
    "stopping" -> "停止中"
    "maintenance" -> "维护中"
    "backing-up" -> "备份中"
    "error" -> "异常"
    else -> when {
        !checked && storageError.isNotEmpty() -> "读取失败"
        !checked -> "检查中"
        !installed -> "未安装"
        phase == "connecting" -> "连接中"
        else -> "已停止"
    }
}

internal fun LinuxEnvRuntimeState.storageLabel(details: Boolean = false): String {
    if (measuredAt == null) return when {
        storageError.isNotEmpty() -> storageError
        measuring || installed -> "正在统计"
        else -> ""
    }
    val used = formatEnvSize(diskBytes)
    return buildString {
        if (partial) append("至少 ")
        append(used)
        if (details) append(" · 工作区 ${formatEnvSize(workspaceBytes)} · 缓存与临时文件 ${formatEnvSize(cacheBytes)}")
        if (measuring) append(" · 更新中")
        else if (storageError.isNotEmpty()) append(" · 上次统计")
    }
}

@Composable
internal fun LinuxStatusBadge(state: LinuxEnvRuntimeState) {
    val (color, background) = when {
        state.phase == "running" -> G.success to G.successTint
        state.phase == "error" || !state.checked && state.storageError.isNotEmpty() -> G.danger to G.dangerTint
        state.phase in listOf("starting", "installing", "stopping", "maintenance", "backing-up") -> G.accent to G.accentContainer
        else -> G.inkMuted to G.surfaceSubtle
    }
    TagPill(state.statusLabel(), fg = color, bg = background)
}

@Composable
internal fun LinuxPowerButton(app: GaliaisApplication, env: LinuxEnvConfig, state: LinuxEnvRuntimeState) {
    val scope = rememberCoroutineScope()
    var pending by remember(env.id) { mutableStateOf(false) }
    val running = state.phase == "running"
    val text = when {
        running -> "停止"
        state.phase == "sleeping" -> "唤醒"
        env.isPrimaryDefault && state.checked && !state.installed -> "安装并启动"
        else -> "启动"
    }
    CompactActionButton(
        text = text,
        icon = if (running) GaliaisIcons.Stop else GaliaisIcons.Play,
        enabled = !pending && (running || (state.checked && (state.installed || env.isPrimaryDefault) &&
            state.phase in listOf("stopped", "sleeping", "error", "connecting"))),
        onClick = {
            pending = true
            scope.launch {
                try {
                    if (running) app.linuxEnvs.stopEnv(env.id) else app.linuxEnvs.startEnv(env.id)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    app.conversations.notify(e.message ?: "操作失败")
                } finally { pending = false }
            }
        },
    )
}

@Composable
private fun LinuxEnvironmentCard(
    app: GaliaisApplication,
    env: LinuxEnvConfig,
    state: LinuxEnvRuntimeState,
    onOpenDetail: (String) -> Unit,
    onOpenEnvTerminal: (String) -> Unit,
) {
    val backend = if (env.backend == RUNTIME_MODE_PROOT) "PRoot" else "Root"
    CrispCard(
        onClick = { onOpenDetail(env.id) },
        borderColor = if (env.isDefault) G.accent.copy(alpha = 0.45f) else G.border,
        padding = PaddingValues(14.dp),
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                SolIcon(GaliaisIcons.Server, contentDescription = null, tint = if (env.isDefault) G.accent else G.inkMuted, modifier = Modifier.size(19.dp))
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(env.name, modifier = Modifier.weight(1f, fill = false), style = SolTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (env.isDefault) TagPill("默认", fg = G.accent, bg = G.accentContainer)
                }
                LinuxStatusBadge(state)
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${env.distroLabel} · $backend", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                val size = state.storageLabel()
                if (size.isNotEmpty()) Text(size, style = SolTheme.typography.bodySmall,
                    color = if (state.storageError.isNotBlank()) G.warning else G.inkMuted)
            }
            state.progressMessage.takeIf { it.isNotBlank() }?.let {
                Text(it, style = SolTheme.typography.bodySmall, color = G.accent)
            }
            state.lastError.takeIf { it.isNotBlank() }?.let {
                Text(it, style = SolTheme.typography.bodySmall, color = G.danger, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinuxPowerButton(app, env, state)
                CompactActionButton("终端", icon = GaliaisIcons.Terminal, enabled = state.installed || state.phase == "running",
                    onClick = { onOpenEnvTerminal(env.id) })
                CompactActionButton("详情", icon = GaliaisIcons.Gear, tonal = true, onClick = { onOpenDetail(env.id) })
            }
        }
    }
}
