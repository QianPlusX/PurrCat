package com.galiais.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.BuildConfig
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.mobile.MobileUseStatus
import com.galiais.agent.ui.ds.SolLayoutSpec
import com.galiais.agent.ui.ds.solVerticalScrollFade

internal fun mobileControlSummary(enabled: Boolean, status: MobileUseStatus): String = when {
    status.emergencyStopped -> "已急停"
    !enabled -> "已关闭"
    !status.enabled -> "正在启用"
    status.ready -> if (status.foreground) "主屏" else "独立副屏"
    !status.foreground && !status.displaySupported -> "副屏不可用"
    else -> "待授权"
}

internal fun desktopSelectionSummary(selected: Int, saved: Int): String = when {
    selected > 0 -> "$selected 个引擎已选用"
    saved > 0 -> "已保存 $saved 个"
    else -> "未配置"
}

private val SettingsSearchEntry.icon
    get() = when (route) {
        "settings/runtime" -> GaliaisIcons.Gauge
        "settings/agents" -> GaliaisIcons.Sparkles
        "settings/providers" -> GaliaisIcons.Server
        "settings/clones" -> GaliaisIcons.Copy
        "settings/extensions" -> GaliaisIcons.PuzzlePiece
        "settings/usage" -> GaliaisIcons.Activity
        "settings/general" -> GaliaisIcons.Comments
        "settings/theme" -> GaliaisIcons.Palette
        "settings/island" -> GaliaisIcons.Bell
        "settings/workspace" -> GaliaisIcons.Folders
        "settings/bots" -> GaliaisIcons.Bot
        "settings/superagent" -> GaliaisIcons.GitBranch
        "settings/mobileuse" -> GaliaisIcons.Smartphone
        "settings/computeruse" -> GaliaisIcons.Monitor
        "settings/remote" -> GaliaisIcons.QrCode
        "settings/mobile-server" -> GaliaisIcons.Globe
        "settings/linux-envs" -> GaliaisIcons.Cubes
        "settings/env" -> GaliaisIcons.Terminal
        "settings/toolchains" -> GaliaisIcons.Wrench
        "settings/selfbuild" -> GaliaisIcons.Hammer
        "settings/magpie" -> GaliaisIcons.Globe
        "settings/debug" -> GaliaisIcons.Bug
        else -> GaliaisIcons.Info
    }

/** Collect changing values next to the row that displays them. Searching needs no device probes. */
@Composable
private fun SettingsHomeRow(
    app: GaliaisApplication,
    settings: SettingsState,
    entry: SettingsSearchEntry,
    onNavigate: (String) -> Unit,
) {
    var detail = ""
    var critical = false
    val badge = when (entry.route) {
        "settings/agents" -> {
            val statuses by app.conversations.hub.statuses.collectAsStateWithLifecycle()
            val count = AgentCatalog.baseOnly().count { it.preinstalled || statuses[it.id]?.installed == true }
            if (count > 0) "已安装 $count 个" else "按需安装"
        }
        "settings/providers" -> {
            val count = settings.providers.count { it.enabled }
            if (count > 0) "已启用 $count 个" else if (settings.providers.isNotEmpty()) "未启用" else "未配置"
        }
        "settings/clones" -> settings.agentProfiles.size.takeIf { it > 0 }?.let { "$it 个" }
        "settings/extensions" -> {
            val registry by app.extensions.registry.collectAsStateWithLifecycle()
            detail = "技能、指令、插件与 MCP"
            registry.totalCount.takeIf { it > 0 }?.let { "$it 项" }
        }
        "settings/theme" -> {
            detail = themeSummary(settings.theme)
            null
        }
        "settings/island" -> if (settings.dynamicIsland.enabled) "已开启" else "已关闭"
        "settings/workspace" -> {
            detail = "默认目录、文件编辑、委派与推理摘要"
            null
        }
        "settings/superagent" -> {
            val tickets by app.superAgent.tickets.collectAsStateWithLifecycle()
            tickets.count { it.active }.takeIf { it > 0 }?.let { "$it 项运行中" }
        }
        "settings/mobileuse" -> {
            val status by app.mobileUse.status.collectAsStateWithLifecycle()
            critical = status.emergencyStopped
            mobileControlSummary(settings.mobileUse.enabled, status)
        }
        "settings/computeruse" -> {
            val hosts by app.computerUse.hosts.collectAsStateWithLifecycle()
            val stopped by app.computerUse.emergencyStop.collectAsStateWithLifecycle()
            critical = stopped
            detail = "远程操作鼠标、键盘与屏幕"
            if (stopped) "已急停" else if (hosts.isEmpty()) "未配对" else "已配对 ${hosts.size} 台"
        }
        "settings/remote" -> {
            val remote by app.remoteConnections.state.collectAsStateWithLifecycle()
            detail = "用电脑上的 Agent 处理会话"
            when {
                remote.tampered || remote.loadError.isNotBlank() -> "配置异常"
                remote.loading && remote.endpoints.isEmpty() -> "读取中"
                else -> desktopSelectionSummary(remote.activeByEngine.size, remote.endpoints.size)
            }
        }
        "settings/mobile-server" -> {
            val server by app.mobileServers.snapshot.collectAsStateWithLifecycle()
            detail = "网页工作台、文件分享与投递箱"
            when {
                server.webRunning && server.mcpRunning -> "Web 与 MCP"
                server.webRunning -> "Web 运行中"
                server.mcpRunning -> "MCP 运行中"
                else -> "未启动"
            }
        }
        "settings/linux-envs" -> "${settings.linuxEnvs.size} 个环境"
        "settings/toolchains" -> {
            val snapshot by app.toolchains.snapshot.collectAsStateWithLifecycle()
            snapshot.toolchains.count { it.installed }.takeIf { it > 0 }?.let { "已安装 $it 个" }
        }
        "settings/selfbuild" -> if (settings.selfBuild.enabled) "已开启" else "已关闭"
        "settings/magpie" -> {
            val magpieState by app.magpie.state.collectAsStateWithLifecycle()
            detail = "本地聚合网关与网页控制台"
            when (magpieState.phase) {
                com.galiais.agent.engine.magpie.MagpiePhase.RUNNING -> "运行中 · 3425 / 3430"
                com.galiais.agent.engine.magpie.MagpiePhase.ERROR -> "启动异常"
                else -> null
            }
        }
        "settings/debug" -> {
            val wiretap by com.galiais.agent.engine.debug.DebugWiretap.enabledFlow.collectAsStateWithLifecycle()
            when {
                wiretap -> "抓包中"
                settings.debugHudEnabled -> "HUD"
                else -> null
            }
        }
        "settings/about" -> "v${BuildConfig.VERSION_NAME}"
        else -> null
    }
    SettingsNavRow(
        icon = entry.icon, title = entry.title, subtitle = detail, badge = badge,
        iconTint = when {
            critical -> G.danger
            entry.section == "模型与 Agent" -> G.codex
            entry.section == "设备与连接" -> G.artifact
            else -> G.accent
        },
        iconBg = when {
            critical -> G.dangerTint
            entry.section == "模型与 Agent" -> G.codexTint
            entry.section == "设备与连接" -> G.artifactTint
            else -> G.accentContainer
        },
        onClick = { onNavigate(entry.route) },
    )
}

@Composable
fun SettingsScreen(
    app: GaliaisApplication,
    modifier: Modifier,
    onNavigate: (String) -> Unit,
    onOpenSsh: () -> Unit,
) {
    val runtime by app.runtime.snapshot.collectAsStateWithLifecycle()
    val settings by app.settings.state.collectAsStateWithLifecycle()
    var openingPluginSurface by remember { mutableStateOf<Pair<String, String>?>(null) }
    var openingPluginPanel by remember { mutableStateOf<Pair<String, com.galiais.agent.engine.ChatArtifact>?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val results = remember(query) { searchSettingsDestinations(query) }
    val homeScroll = rememberScrollState()
    val searchScroll = key(query) { rememberScrollState() }
    val active = LocalPageAnimationsActive.current
    val focusManager = LocalFocusManager.current
    BackHandler(enabled = active && query.isNotEmpty() && openingPluginSurface == null && openingPluginPanel == null) {
        focusManager.clearFocus()
        query = ""
    }
    LaunchedEffect(app, active, runtime.ready, runtime.mode) {
        if (active && runtime.ready) {
            app.computerUse.refreshHostsAsync()
            app.toolchains.refreshToolchainsAsync()
            app.remoteConnections.refresh()
        }
    }
    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = SolLayoutSpec.DetailMaxWidth).fillMaxSize()) {
            Text(
                "设置", style = SolTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = G.ink,
                modifier = Modifier.padding(horizontal = SolLayoutSpec.PageGutter, vertical = 10.dp),
            )
            SearchBar(
                value = query, onValueChange = { query = it }, placeholder = "搜索设置",
                modifier = Modifier.padding(horizontal = SolLayoutSpec.PageGutter, vertical = 4.dp),
            )
            val scroll = if (query.isBlank()) homeScroll else searchScroll
            Column(
                modifier = Modifier.fillMaxSize().imePadding()
                    .solVerticalScrollFade(scroll, topFadeHeight = 0.dp, bottomFadeHeight = 0.dp)
                    .verticalScroll(scroll).padding(horizontal = SolLayoutSpec.PageGutter, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(SolLayoutSpec.RowGap)),
            ) {
                if (query.isNotBlank()) {
                    SettingsResults(
                        results, settingsSshHint(query),
                        onNavigate = { route ->
                            focusManager.clearFocus()
                            onNavigate(route)
                        },
                        onOpenSsh = {
                            focusManager.clearFocus()
                            onOpenSsh()
                        },
                    )
                } else {
                    RuntimeOverview(app, runtime, onOpen = { onNavigate("settings/runtime") })
                    settingsHomeGroups.forEach { (section, entries) ->
                        SectionLabel(section)
                        CrispCard(padding = PaddingValues(0.dp)) {
                            entries.forEachIndexed { index, entry ->
                                SettingsHomeRow(app, settings, entry, onNavigate)
                                if (index != entries.lastIndex) Hairline(Modifier.padding(start = 58.dp))
                            }
                        }
                    }
                    PluginSlotBannerColumn(
                        app = app, slotName = "settings.section", cwd = settings.defaultCwd,
                        onOpenSurface = { pid, sid -> openingPluginSurface = pid to sid },
                        onOpenPanel = { pid, art -> openingPluginPanel = pid to art },
                    )
                    CrispCard(padding = PaddingValues(0.dp)) {
                        SettingsHomeRow(app, settings, settingsSearchCatalog.single { it.route == "settings/about" }, onNavigate)
                    }
                }
                Spacer(Modifier.height(20.dp + LocalFloatingNavBottomInset.current))
            }
        }
    }
    PluginSlotOverlayHost(
        app = app, cwd = settings.defaultCwd,
        openingSurface = openingPluginSurface, openingPanel = openingPluginPanel,
        onOpenSurface = { openingPluginSurface = it }, onOpenPanel = { openingPluginPanel = it },
    )
}

@Composable
private fun RuntimeOverview(app: GaliaisApplication, runtime: RuntimeSnapshot, onOpen: () -> Unit) {
    val conversations = app.conversations.conversations.collectAsStateWithLifecycle()
    val running by remember(conversations) { derivedStateOf { conversations.value.values.count { it.running } } }
    val degraded = runtime.ready && !app.runtime.hubAvailable
    val status = when {
        degraded -> "服务异常"
        runtime.ready -> if (running > 0) "运行中 · $running 个任务" else "运行中"
        runtime.standby -> "待命"
        runtime.busy -> runtime.message
        runtime.state == "error" -> "启动失败"
        else -> "未启动"
    }
    CrispCard(onClick = onOpen, padding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val color = when {
                degraded || runtime.state == "error" -> G.danger
                runtime.ready -> G.success
                else -> G.inkMuted
            }
            SolIcon(GaliaisIcons.Activity, null, tint = color, modifier = Modifier.size(19.dp))
            Text("运行环境", style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 1, softWrap = false)
            if (!runtime.ready && !runtime.busy && !runtime.maintenance && runtime.bound) {
                Spacer(Modifier.weight(1f))
                CompactActionButton(if (runtime.state == "error") "重试" else "启动", primary = true, onClick = app.runtime::start)
            } else {
                Text(status, style = SolTheme.typography.bodySmall, color = color, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
            }
            SolIcon(GaliaisIcons.ChevronRight, null, tint = G.inkSubtle, modifier = Modifier.size(17.dp))
        }
        if (runtime.busy) GaliaisProgressBar(thin = true, progress = runtime.progress)
    }
}

@Composable
private fun SettingsResults(
    results: List<SettingsSearchEntry>,
    sshHint: Boolean,
    onNavigate: (String) -> Unit,
    onOpenSsh: () -> Unit,
) {
    CrispCard(padding = PaddingValues(0.dp)) {
        if (sshHint) {
            SettingsNavRow(GaliaisIcons.Terminal, "前往 SSH 工作台", "主导航 · SSH", onOpenSsh)
            if (results.isNotEmpty()) Hairline(Modifier.padding(start = 58.dp))
        }
        if (!sshHint && results.isEmpty()) {
            Text("未找到匹配的设置", style = SolTheme.typography.bodyMedium, color = G.inkMuted, modifier = Modifier.padding(16.dp))
        }
        results.forEachIndexed { index, entry ->
            SettingsNavRow(
                icon = entry.icon, title = entry.target?.label ?: entry.title,
                subtitle = if (entry.target == null) entry.section else "${entry.section} · ${entry.title}",
                onClick = { onNavigate(entry.destination) },
            )
            if (index != results.lastIndex) Hairline(Modifier.padding(start = 58.dp))
        }
    }
}
