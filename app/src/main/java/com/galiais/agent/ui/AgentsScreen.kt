package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.ui.ds.solVerticalScrollFade
import com.galiais.agent.engine.AgentManifest
import com.galiais.agent.engine.AgentRuntimeStatus
import kotlinx.coroutines.launch

@Composable
fun AgentsScreen(
    app: GaliaisApplication,
    modifier: Modifier,
    snackbar: SnackbarHostState? = null,
    onOpenAgent: (String) -> Unit,
    onOpenDesktopConnect: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val statuses by app.conversations.hub.statuses.collectAsState()
    val cliStates = app.conversations.cliUpdates.states.collectAsState()
    // Byte updates belong to the active progress row. The list only needs version changes.
    val cliVersions by remember(cliStates) {
        derivedStateOf { cliStates.value.mapValues { it.value.currentVersion } }
    }
    val cliInstalledVersions by remember(cliStates) {
        derivedStateOf { cliStates.value.mapValues { it.value.installedVersion } }
    }
    val remoteState by app.remoteConnections.state.collectAsState()
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    var showAcceleration by remember { mutableStateOf(false) }
    var showWebSearch by remember { mutableStateOf(false) }

    LaunchedEffect(runtime.ready) {
        if (runtime.ready && (statuses.isEmpty() || cliVersions.isEmpty())) {
            refreshing = true
            try {
                if (cliVersions.isEmpty()) app.conversations.cliUpdates.refresh()
                if (statuses.isEmpty()) app.conversations.hub.configureAndProbe()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                app.conversations.notify("初始化 Agent 状态失败：${e.message}")
            } finally {
                refreshing = false
            }
        }
    }

    val agents = AgentCatalog.all()
    val headerActions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
        CompactActionButton(
            text = "检查更新",
            enabled = runtime.ready,
            onClick = { app.conversations.cliUpdates.check() },
        )
        IconButton(
            enabled = runtime.ready && !refreshing,
            modifier = Modifier.size(38.dp),
            onClick = {
                scope.launch {
                    refreshing = true
                    try {
                        app.conversations.cliUpdates.refresh()
                        app.conversations.hub.refreshStatuses()
                    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (e: Exception) { app.conversations.notify("刷新 Agent 状态失败：${e.message}") }
                    finally { refreshing = false }
                }
            },
        ) {
            SolIcon(GaliaisIcons.Refresh, contentDescription = "刷新 Agent 状态", tint = if (runtime.ready && !refreshing) G.inkMuted else G.inkSubtle, modifier = Modifier.size(19.dp))
        }
    }

    val bodyContent: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
        if (!runtime.ready) {
            CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("本地运行环境未就绪", style = SolTheme.typography.titleSmall, color = G.ink)
                        Text("启动环境后可选择安装 Agent。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    PrimaryPillButton("启动", onClick = app.runtime::start, enabled = runtime.bound && !runtime.busy)
                }
            }
        }

        if (onOpenDesktopConnect != null) {
            val activeCnt = remoteState.activeByEngine.size
            CrispCard(onClick = onOpenDesktopConnect, padding = PaddingValues(D.space(12.dp))) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(D.shape(10.dp))
                            .background(if (activeCnt > 0) G.successTint else G.accentContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        SolIcon(
                            GaliaisIcons.QrCode,
                            contentDescription = null,
                            tint = if (activeCnt > 0) G.success else G.accent,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("连接桌面 Agent", style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                            if (activeCnt > 0) {
                                TagPill("已选 $activeCnt 项", fg = G.success, bg = G.successTint)
                            }
                        }
                        Text("扫码或同账号直连电脑版 Codex / Claude / Antigravity", style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    SolIcon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(16.dp))
                }
            }
        }

        SectionHeader(
            title = "Agent · 已安装 ${agents.count { a ->
                val base = AgentCatalog.baseEngineOf(a.id)
                statuses[base]?.installed == true || (a.managedCli && !cliInstalledVersions[base].isNullOrBlank())
            }}/${agents.size}",
            trailing = {
                CompactActionButton("网页搜索", onClick = { showWebSearch = true })
                CompactActionButton("镜像与代理", onClick = { showAcceleration = true })
            },
        )
        CrispCard(padding = PaddingValues(0.dp)) {
            agents.forEachIndexed { idx, agent ->
                val base = AgentCatalog.baseEngineOf(agent.id)
                val status = statuses[base]
                val cliVer = cliVersions[agent.id]?.takeIf { it.isNotBlank() }
                val cliInstalledVer = cliInstalledVersions[base]?.takeIf { it.isNotBlank() }
                val provName = settings.provider(settings.defaultProviderIdFor(agent.engineKind))?.name
                val modelName = settings.defaultModelFor(agent.engineKind)
                InstalledAgentRow(
                    app = app,
                    manifest = agent,
                    status = status,
                    versionFallback = cliVer ?: cliInstalledVer,
                    managedCliInstalled = agent.managedCli && cliInstalledVer != null,
                    runtimeReady = runtime.ready,
                    providerSummary = buildString {
                        append(provName ?: when (AgentCatalog.baseEngineOf(agent.id)) {
                            "codex" -> "OpenAI 官方"
                            "claude" -> "Anthropic 官方"
                            "antigravity" -> "Google 官方"
                            "pi" -> "Pi 官方 / 多服务商"
                            "opencode2" -> "OpenCode 官方 / 多服务商"
                            "omp" -> "OMP 官方 / 多服务商"
                            else -> "Agent 自带配置"
                        })
                        if (!modelName.isNullOrBlank()) append(" · $modelName")
                    },
                    onOpenDetail = { onOpenAgent(agent.id) },
                )
                if (idx < agents.lastIndex) {
                    Hairline(Modifier.padding(start = 66.dp))
                }
            }
        }

        Spacer(Modifier.height(16.dp + LocalFloatingNavBottomInset.current))
    }

    if (onBack != null) {
        SubPageScaffold(
            title = "Agent 管理",
            onBack = onBack,
            snackbar = snackbar,
            loading = refreshing,
            actions = headerActions,
            content = bodyContent,
        )
    } else {
        Column(modifier.fillMaxSize().galiaisCanvasBackground()) {
            GaliaisTopBar(
                title = "Agent 管理",
                subtitle = "按需安装和管理 Agent",
                loading = refreshing,
                actions = headerActions,
            )
            val scrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .solVerticalScrollFade(scrollState)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
                content = bodyContent,
            )
        }
    }

    if (showAcceleration) {
        DownloadAccelerationSheet(app = app, onDismiss = { showAcceleration = false })
    }
    if (showWebSearch) {
        WebSearchProxySheet(app = app, onDismiss = { showWebSearch = false })
    }
}

@Composable
private fun InstalledAgentRow(
    app: GaliaisApplication,
    manifest: AgentManifest,
    status: AgentRuntimeStatus?,
    versionFallback: String?,
    managedCliInstalled: Boolean = false,
    runtimeReady: Boolean,
    providerSummary: String,
    onOpenDetail: () -> Unit,
) {
    val accent = agentAccent(manifest.engineKind)
    val tint = agentTint(manifest.engineKind)
    val isReady = status?.installed == true
    val disconnectedManaged = runtimeReady && managedCliInstalled && !isReady && status?.installing != true && status?.error == null
    val stateLabel = when {
        !runtimeReady -> "待启动"
        status?.installing == true -> "安装中"
        status?.error != null -> "启动失败"
        disconnectedManaged -> "未连接"
        !isReady -> "未安装"
        manifest.protocol.isNative || manifest.engineKind.isAntigravityFamily -> if (status.running) "运行中" else "已连接"
        status.running == true -> "运行中"
        else -> "就绪"
    }
    val stateFg = when {
        status?.error != null || disconnectedManaged -> G.danger
        status?.installing == true -> G.warning
        runtimeReady && isReady -> G.success
        else -> G.inkMuted
    }
    val stateBg = when {
        status?.error != null || disconnectedManaged -> G.dangerTint
        status?.installing == true -> G.warningTint
        runtimeReady && isReady -> G.successTint
        else -> G.surfaceSubtle
    }
    val versionStr = (status?.version?.takeIf { it.isNotBlank() } ?: versionFallback)?.take(28)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenDetail)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AgentAppIcon(engine = manifest.engineKind, size = 40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        manifest.name,
                        style = SolTheme.typography.titleSmall,
                        color = G.ink,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TagPill(
                        stateLabel,
                        fg = stateFg,
                        bg = stateBg,
                    )
                }
                Text(providerSummary, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            SolIcon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(16.dp))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            TagPill(if (manifest.id == "antigravity") "Antigravity 原生" else manifest.protocol.badge, fg = accent, bg = tint)
            versionStr?.let { TagPill(it, fg = G.inkMuted, bg = G.surfaceSubtle) }
        }
        status?.let { AgentInstallProgressView(manifest, it) }
        (status?.installError ?: status?.error)?.let {
            Text(it.lineSequence().first(), style = SolTheme.typography.bodySmall, color = G.danger)
        }
        if (manifest.managedCli && !AgentCatalog.isClonedProfile(manifest.id)) {
            // 内置 CLI 由 APK 提供，用「更新 / 恢复内置版本」管理，不提供卸载。
            CliUpdateControls(app, manifest.id, showCheck = false, showVersionLine = false, onlyWhenActionable = true)
        } else if (manifest.id in setOf("pi", "opencode2", "omp")) {
            if (status?.installing == true) {
                if (status.installation?.phase != com.galiais.agent.engine.AgentInstallPhase.CANCELLING) {
                    CompactActionButton("取消", danger = true, enabled = runtimeReady, onClick = {
                        app.conversations.launchOperation("取消安装失败") { app.conversations.hub.cancelInstall(manifest.id) }
                    })
                }
            } else if (!isReady) {
                InstallPiButton(app, manifest, runtimeReady)
            } else {
                // 装完后按钮不能整行消失：显示卸载入口。
                AgentUninstallButton(app, manifest, runtimeReady)
            }
        } else if (!manifest.managedCli && isReady && status.installing != true) {
            AgentUninstallButton(app, manifest, runtimeReady)
        }
    }
}

/** 已安装 agent 的卸载入口：确认后移除本地 CLI 程序，会话历史与配置目录保留。 */
@Composable
private fun AgentUninstallButton(app: GaliaisApplication, manifest: AgentManifest, ready: Boolean) {
    var confirm by remember { mutableStateOf(false) }
    CompactActionButton("卸载", danger = true, enabled = ready, onClick = { confirm = true })
    if (confirm) GaliaisConfirmDialog(
        title = "卸载 ${manifest.name}？",
        message = "将卸载 ${manifest.name} 的本地 CLI 程序，已保存的会话历史与配置目录不会删除。",
        confirmText = "确认卸载",
        onConfirm = {
            confirm = false
            app.conversations.launchOperation("卸载 ${manifest.name} 失败") {
                app.conversations.hub.uninstall(manifest)
                app.conversations.notify("已卸载 ${manifest.name}")
            }
        },
        onDismiss = { confirm = false },
    )
}


@Composable
internal fun InstallPiButton(app: GaliaisApplication, manifest: AgentManifest, ready: Boolean) =
    InstallManagedExternalAgentButton(app, manifest, ready)

@Composable
internal fun InstallManagedExternalAgentButton(app: GaliaisApplication, manifest: AgentManifest, ready: Boolean) {
    var confirm by remember { mutableStateOf(false) }
    CompactActionButton("安装 ${manifest.name}", primary = true, enabled = ready, onClick = { confirm = true })
    if (confirm) GaliaisConfirmDialog(
        title = "安装 ${manifest.name}？",
        message = "将从上游安装 ${manifest.name} CLI 与运行依赖到当前环境。",
        confirmText = "安装",
        onConfirm = {
            confirm = false
            app.conversations.launchOperation("安装 ${manifest.name} 失败") { app.conversations.hub.install(manifest) }
        },
        onDismiss = { confirm = false },
    )
}
