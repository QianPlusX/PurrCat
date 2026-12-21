package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import kotlinx.coroutines.launch

/** PurrCat Host 插件微内核管理区（Generation 生命周期、安全模式、LKG 回滚、Schema 设置、WebView 面板与本地脚手架）。 */
@Composable
fun HostPluginsSection(
    app: GaliaisApplication,
    hostPlugins: HostPluginSnapshot,
    runtimeReady: Boolean,
    defaultCwd: String,
    searchQuery: String = "",
    onOpenSourceEditor: (FileRef, pluginId: String) -> Unit = { _, _ -> },
    onBusy: (String?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    var showCorePlugins by remember { mutableStateOf(false) }
    var editingSettings by remember { mutableStateOf<Pair<HostPluginInfo, String>?>(null) }
    var editingGrants by remember { mutableStateOf<Pair<HostPluginInfo, String>?>(null) }
    var viewingLogs by remember { mutableStateOf<HostPluginInfo?>(null) }
    var viewingSnapshots by remember { mutableStateOf<HostPluginInfo?>(null) }
    var market by remember { mutableStateOf(false) }
    var workbench by remember { mutableStateOf<HostPluginInfo?>(null) }
    var creatingLocal by remember { mutableStateOf(false) }
    var importingBundle by remember { mutableStateOf(false) }
    var openingPanel by remember { mutableStateOf<Pair<String, ChatArtifact>?>(null) }
    var openingSurface by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pendingConfirm by remember { mutableStateOf<Triple<String, String, () -> Unit>?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<ByteArray?>(null) }
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val bytes = pendingExport
        pendingExport = null
        if (uri != null && bytes != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "文件不可写" }.use { it.write(bytes) }
                }
                app.conversations.notify("已导出插件文件")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { app.conversations.notify("导出失败 · ${e.message}") }
        }
    }
    val q = searchQuery.trim().lowercase()
    var statusFilter by remember { mutableStateOf(HostPluginFilter.ALL) }
    val matches = remember(hostPlugins.extensionPlugins, q) { hostPlugins.extensionPlugins.filter { it.matchesPluginQuery(q) } }
    val filteredExt = remember(matches, statusFilter) { matches.filter(statusFilter::includes) }
    val filteredCore = remember(hostPlugins.corePlugins, q) {
        if (q.isEmpty()) hostPlugins.corePlugins
        else hostPlugins.corePlugins.filter { it.name.lowercase().contains(q) || it.id.lowercase().contains(q) || it.description.lowercase().contains(q) }
    }

    val driversByPlugin = remember(hostPlugins.drivers) { hostPlugins.drivers.groupBy { it.pluginId } }

    SectionHeader("本地插件") {
        CompactActionButton("导入", icon = GaliaisIcons.File, enabled = runtimeReady, onClick = { importingBundle = true })
        CompactActionButton("新建", icon = GaliaisIcons.Add, primary = true, enabled = runtimeReady, onClick = { creatingLocal = true })
    }

    CrispCard(padding = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    if (!runtimeReady) "环境未就绪" else if (hostPlugins.generationId.isBlank()) "等待同步" else "插件已加载",
                    style = SolTheme.typography.titleSmall,
                    color = G.ink,
                    fontWeight = FontWeight.SemiBold,
                )
                TagPill(
                    text = if (hostPlugins.safeMode) "安全模式" else "运行中 ${hostPlugins.activeCount}/${hostPlugins.plugins.size}",
                    fg = if (hostPlugins.safeMode) G.warning else G.success,
                    bg = if (hostPlugins.safeMode) G.warningTint else G.successTint,
                )
                if (hostPlugins.agentControlAvailable) {
                    TagPill("插件管理 MCP", fg = G.accent, bg = G.accentContainer)
                }
                if (hostPlugins.studioOverrides.isNotEmpty()) {
                    TagPill("自定义工作台文件 ${hostPlugins.studioOverrides.size} 项", fg = G.warning, bg = G.warningTint)
                }
            }
            if (hostPlugins.studioOverrides.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    hostPlugins.studioOverrides.forEach { fileName ->
                        TagPill(
                            text = "重置 $fileName",
                            fg = G.warning,
                            bg = G.warningTint,
                            onClick = {
                                scope.launch {
                                    onBusy("正在恢复原版 $fileName…")
                                    try { app.extensions.resetStudioOverride(fileName) }
                                    catch (e: Exception) { app.conversations.notify("重置失败：${e.message}") }
                                    finally { onBusy(null) }
                                }
                            },
                        )
                    }
                }
            }
            hostPlugins.stateError?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.warning) }
            SettingsToggleRow(
                title = "安全模式",
                subtitle = "仅加载核心插件，暂停扩展插件",
                checked = hostPlugins.safeMode,
                enabled = runtimeReady,
                onCheckedChange = { enable ->
                    scope.launch {
                        onBusy(if (enable) "正在切换至插件安全模式…" else "正在退出安全模式…")
                        try { app.extensions.setHostPluginSafeMode(enable) }
                        catch (e: Exception) { app.conversations.notify("安全模式切换失败：${e.message}") }
                        finally { onBusy(null) }
                    }
                },
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactActionButton("插件市场", icon = GaliaisIcons.Server, enabled = runtimeReady, onClick = { market = true })
                CompactActionButton("重新加载插件", enabled = runtimeReady, onClick = {
                    scope.launch {
                        onBusy("正在重新加载插件…")
                        try { app.extensions.reloadHostPlugins() }
                        catch (e: Exception) { app.conversations.notify("重载失败：${e.message}") }
                        finally { onBusy(null) }
                    }
                })
                if (hostPlugins.hasLastKnownGood) {
                    CompactActionButton("恢复上次正常状态", enabled = runtimeReady, onClick = {
                        pendingConfirm = Triple("恢复插件状态？", "将恢复上次正常运行时的启停状态和权限，重新加载插件。源码和配置不变。") {
                            scope.launch {
                                onBusy("正在回滚至上次正常快照…")
                                try { app.extensions.rollbackHostPlugins() }
                                catch (e: Exception) { app.conversations.notify("回滚失败：${e.message}") }
                                finally { onBusy(null) }
                            }
                        }
                    })
                }
            }
        }
    }

    if (matches.isNotEmpty() || statusFilter != HostPluginFilter.ALL) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            HostPluginFilter.entries.forEach { filter ->
                val count = matches.count(filter::includes)
                SelectableChip("${filter.label} $count", selected = statusFilter == filter, onClick = { statusFilter = filter })
            }
        }
    }
    if (filteredExt.isEmpty()) {
        CrispCard {
            Text(
                when {
                    statusFilter != HostPluginFilter.ALL -> "没有符合筛选条件的插件"
                    q.isNotEmpty() -> "未找到匹配「$searchQuery」的扩展插件。"
                    runtimeReady -> "暂无扩展插件。可创建本地插件或导入 JSON。"
                    else -> "运行环境就绪后将自动加载本地扩展插件。"
                },
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        }
    } else {
        CrispCard(padding = PaddingValues(0.dp)) {
            filteredExt.forEachIndexed { idx, plugin ->
                val (statusLabel, statusFg, statusBg) = hostPluginStatusStyle(plugin.status)
                val kindLabel = when (plugin.kind) {
                    "builtin" -> "内置"
                    "community" -> "社区"
                    else -> "本地"
                }
                var expandedCommands by remember(plugin.id) { mutableStateOf(false) }
                var menuOpen by remember(plugin.id) { mutableStateOf(false) }
                val pluginDrivers = driversByPlugin[plugin.id].orEmpty()
                val metaParts = buildList {
                    add("v${plugin.version}")
                    add(kindLabel)
                    if (plugin.overriddenBuiltin) add("已覆写内置")
                    if (plugin.isWorkerIsolated) add("独立线程")
                    if (plugin.executionTier == "process-isolated") add("受限进程")
                    if (plugin.commands.isNotEmpty()) add("命令 ${plugin.commands.size}")
                    if (plugin.composerActions.isNotEmpty()) add("输入栏+${plugin.composerActions.size}")
                    if (plugin.uiSlots.isNotEmpty()) add("槽位+${plugin.uiSlots.size}")
                    if (plugin.translators.isNotEmpty()) add("协议:${plugin.translators.joinToString(",") { it.name }}")
                    if (pluginDrivers.isNotEmpty()) add("驱动:${pluginDrivers.joinToString(",") { it.name }}")
                    if (plugin.requiredCapabilities.isNotEmpty() || plugin.optionalCapabilities.isNotEmpty()) {
                        add("权限 ${plugin.configuredCapabilities.count { it !in hostPluginBaseGrants }}")
                    }
                }
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                plugin.name,
                                style = SolTheme.typography.titleSmall,
                                color = G.ink,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            TagPill(statusLabel, fg = statusFg, bg = statusBg)
                        }
                        GaliaisSwitch(
                            checked = plugin.enabled,
                            enabled = runtimeReady && !hostPlugins.safeMode,
                            onCheckedChange = { want ->
                                scope.launch {
                                    try { app.extensions.toggleHostPlugin(plugin.id, want) }
                                    catch (e: Exception) { app.conversations.notify("切换失败：${e.message}") }
                                }
                            },
                        )
                        Box {
                            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(38.dp)) {
                                SolIcon(GaliaisIcons.MoreHoriz, contentDescription = "更多插件操作", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                            }
                            GaliaisDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    if (runtimeReady && !plugin.isCore) {
                                        GaliaisMenuRow("开发工作台", onClick = { menuOpen = false; workbench = plugin })
                                    }
                                    if (plugin.settingsFields.isNotEmpty()) {
                                        GaliaisMenuRow("插件配置", onClick = { menuOpen = false; editingSettings = plugin to hostPlugins.generationId })
                                    }
                                    if (plugin.requiredCapabilities.isNotEmpty() || plugin.optionalCapabilities.isNotEmpty()) {
                                        GaliaisMenuRow("管理权限", onClick = { menuOpen = false; editingGrants = plugin to hostPlugins.generationId })
                                    }
                                    if (runtimeReady && !hostPlugins.safeMode) {
                                        GaliaisMenuRow("热重载插件", onClick = {
                                            menuOpen = false
                                            scope.launch {
                                                onBusy("正在重载 ${plugin.name}…")
                                                try { app.extensions.reloadSingleHostPlugin(plugin.id) }
                                                catch (e: Exception) { app.conversations.notify("重载失败 · ${e.message}") }
                                                finally { onBusy(null) }
                                            }
                                        })
                                    }
                                    if (plugin.snapshotCount > 0) {
                                        GaliaisMenuRow("源码快照", onClick = {
                                            menuOpen = false
                                            viewingSnapshots = plugin
                                        })
                                    }
                                    GaliaisMenuRow("诊断日志", onClick = { menuOpen = false; viewingLogs = plugin })
                                    if (plugin.overriddenBuiltin) {
                                        GaliaisMenuRow("恢复内置版本", onClick = {
                                            menuOpen = false
                                            pendingConfirm = Triple("恢复原版内置插件？", "将移除本地覆写并恢复内置原版「${plugin.name}」。") {
                                                scope.launch {
                                                    onBusy("正在恢复原版内置插件…")
                                                    try { app.extensions.restoreBuiltinHostPlugin(plugin.id) }
                                                    catch (e: Exception) { app.conversations.notify("恢复失败：${e.message}") }
                                                    finally { onBusy(null) }
                                                }
                                            }
                                        })
                                    }
                                    if (plugin.dirPath.startsWith("/")) {
                                        val dirScope = if (plugin.dirPath.startsWith("/home/agent/")) FileScope.LINUX_WORKSPACE else FileScope.LINUX_ROOT
                                        plugin.entrypoint?.let { entry ->
                                            GaliaisMenuRow("编辑入口文件", onClick = {
                                                menuOpen = false
                                                onOpenSourceEditor(FileRef(dirScope, "${plugin.dirPath.trimEnd('/')}/$entry"), plugin.id)
                                            })
                                        }
                                        GaliaisMenuRow("编辑插件清单", onClick = {
                                            menuOpen = false
                                            onOpenSourceEditor(FileRef(dirScope, "${plugin.dirPath.trimEnd('/')}/galiais-plugin.json"), plugin.id)
                                        })
                                    }
                                    if (plugin.isRemovable) {
                                        GaliaisMenuRow("导出到文件", onClick = {
                                            menuOpen = false
                                            if (!exporting && pendingExport == null) scope.launch {
                                                exporting = true
                                                try {
                                                    val bundle = app.extensions.exportLocalHostPluginBundle(plugin.id)
                                                    pendingExport = withContext(Dispatchers.Default) { bundle.toString().toByteArray() }
                                                    exportFile.launch("${plugin.id}-${plugin.version}.json")
                                                } catch (e: CancellationException) { throw e }
                                                catch (e: Exception) {
                                                    pendingExport = null
                                                    app.conversations.notify("导出失败 · ${e.message}")
                                                } finally { exporting = false }
                                            }
                                        })
                                        GaliaisMenuRow("复制插件 JSON", onClick = {
                                            menuOpen = false
                                            scope.launch {
                                                try {
                                                    val bundle = app.extensions.exportLocalHostPluginBundle(plugin.id)
                                                    val text = withContext(Dispatchers.Default) {
                                                        val formatted = bundle.toString(2)
                                                        require(formatted.toByteArray().size <= 256 * 1024) { "内容较大，请导出到文件" }
                                                        formatted
                                                    }
                                                    clipboard.setClipEntry(ClipData.newPlainText("galiais-plugin", text).toClipEntry())
                                                    app.conversations.notify("已导出插件 JSON 到剪贴板：${plugin.name}")
                                                } catch (e: Exception) {
                                                    app.conversations.notify("导出失败：${e.message}")
                                                }
                                            }
                                        })
                                        GaliaisMenuRow("卸载插件", tintOverride = G.danger, onClick = {
                                            menuOpen = false
                                            pendingConfirm = Triple("卸载本地插件？", "将删除「${plugin.name}」的源码、配置、数据和所有快照。") {
                                                scope.launch {
                                                    try { app.extensions.removeLocalHostPlugin(plugin.id) }
                                                    catch (e: Exception) { app.conversations.notify("卸载失败：${e.message}") }
                                                }
                                            }
                                        })
                                    }
                                }
                            }
                        }
                    }
                    if (plugin.description.isNotBlank()) {
                        Text(plugin.description, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Text(
                        metaParts.joinToString(" · "),
                        style = SolTheme.typography.labelSmall,
                        color = G.inkSubtle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!plugin.error.isNullOrBlank()) {
                        Text(plugin.error, style = SolTheme.typography.labelSmall, color = G.danger)
                    }
                    val hasPrimaryActions = (plugin.status == "active" && (plugin.surfaces.isNotEmpty() || plugin.panels.isNotEmpty() || plugin.commands.isNotEmpty())) || plugin.settingsFields.isNotEmpty()
                    if (hasPrimaryActions) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (plugin.status == "active") {
                                (if (expandedCommands) plugin.commands else plugin.commands.take(3)).forEach { cmd ->
                                    CompactActionButton(
                                        text = "运行 /${cmd.name}",
                                        onClick = {
                                            scope.launch {
                                                onBusy("正在运行 /${cmd.name}…")
                                                try {
                                                    val res = app.extensions.runHostPluginCommand(plugin.id, cmd.name, cwd = defaultCwd)
                                                    when (res.kind) {
                                                        "artifact" -> openingPanel = plugin.id to ChatArtifact(
                                                            id = "hostcmd:${plugin.id}:${cmd.name}",
                                                            identifier = "cmd-${plugin.id}-${cmd.name}",
                                                            title = res.title.ifBlank { "/${cmd.name}" },
                                                            kind = com.galiais.agent.engine.ArtifactKind.fromMimeOrLang(res.artifactKind, res.artifactKind),
                                                            language = res.artifactKind,
                                                            content = res.content,
                                                        )
                                                        else -> app.conversations.notify(res.message.ifBlank { res.prompt.ifBlank { "命令已执行" } })
                                                    }
                                                } catch (e: Exception) {
                                                    app.conversations.notify("执行失败：${e.message}")
                                                } finally {
                                                    onBusy(null)
                                                }
                                            }
                                        },
                                    )
                                }
                                if (plugin.commands.size > 3) {
                                    CompactActionButton(if (expandedCommands) "收起命令" else "全部命令 ${plugin.commands.size}",
                                        { expandedCommands = !expandedCommands }, ghost = true)
                                }
                                plugin.surfaces.forEach { surface ->
                                    CompactActionButton(
                                        text = "打开 ${surface.title}",
                                        onClick = { openingSurface = plugin.id to surface.id },
                                    )
                                }
                                plugin.panels.forEach { panel ->
                                    CompactActionButton(
                                        text = "面板 ${panel.title}",
                                        onClick = {
                                            scope.launch {
                                                onBusy("正在渲染插件面板…")
                                                try {
                                                    val art = app.extensions.renderHostPluginPanel(plugin.id, panel.id, defaultCwd)
                                                    openingPanel = plugin.id to art
                                                } catch (e: Exception) {
                                                    app.conversations.notify("打开面板失败：${e.message}")
                                                } finally {
                                                    onBusy(null)
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                            if (plugin.settingsFields.isNotEmpty()) {
                                CompactActionButton("配置", onClick = { editingSettings = plugin to hostPlugins.generationId })
                            }
                        }
                    }
                }
                if (idx < filteredExt.lastIndex) Hairline()
            }
        }
    }

    if (filteredCore.isNotEmpty()) {
        CrispCard(padding = PaddingValues(0.dp)) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showCorePlugins = !showCorePlugins }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "核心内核插件",
                        style = SolTheme.typography.titleSmall,
                        color = G.ink,
                        fontWeight = FontWeight.Medium,
                    )
                    AnimatedChevron(expanded = showCorePlugins, tint = G.inkMuted)
                }
                AnimatedExpandable(expanded = showCorePlugins || q.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth()) {
                        Hairline()
                        filteredCore.forEachIndexed { idx, core ->
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(core.name, style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f, fill = false))
                                    TagPill("核心", fg = G.accent, bg = G.accentContainer)
                                    if (core.status == "active") TagPill("运行中", fg = G.success, bg = G.successTint)
                                }
                                Text(core.description, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                                if (core.services.isNotEmpty()) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        core.services.forEach { svc -> TagPill("service:$svc", fg = G.inkMuted, bg = G.surfaceSubtle) }
                                    }
                                }
                                val coreDrivers = driversByPlugin[core.id].orEmpty()
                                if (coreDrivers.isNotEmpty()) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        coreDrivers.forEach { d -> TagPill(d.name, fg = G.accent, bg = G.accentContainer) }
                                    }
                                }
                            }
                            if (idx < filteredCore.lastIndex) Hairline()
                        }
                    }
                }
            }
        }
    }

    editingSettings?.let { (plugin, generation) ->
        var saving by remember(plugin, generation) { mutableStateOf(false) }
        var error by remember(plugin, generation) { mutableStateOf<String?>(null) }
        val editorScope = rememberCoroutineScope()
        GaliaisSheetScaffold(
            title = "${plugin.name} · 插件配置",
            subtitle = if (saving) "正在保存配置" else "保存后应用配置",
            onDismiss = { if (!saving) editingSettings = null },
        ) {
            JsonSchemaForm(
                formKey = "${plugin.id}:$generation",
                fields = plugin.settingsFields,
                initialValues = plugin.settingsValues,
                submitLabel = if (saving) "保存中" else "保存配置",
                cancelLabel = "取消",
                onSubmit = { obj ->
                    if (!saving) {
                        saving = true
                        error = null
                        editorScope.launch {
                            try {
                                app.extensions.updateHostPluginSettings(plugin.id, obj, generation)
                                editingSettings = null
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { error = e.message ?: "保存配置失败" }
                            finally { saving = false }
                        }
                    }
                },
                onCancel = { if (!saving) editingSettings = null },
            )
            error?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
        }
    }

    if (creatingLocal) {
        LocalHostPluginCreateSheet(
            onDismiss = { creatingLocal = false },
            onCreate = { id, name, desc, tier, tpl ->
                app.extensions.createLocalHostPlugin(id, name, desc, executionTier = tier, template = tpl)
            },
        )
    }

    if (market) PluginMarketSheet(app) { market = false }
    workbench?.let { plugin -> PluginWorkbenchSheet(app, plugin, defaultCwd) { workbench = null } }

    if (importingBundle) {
        HostPluginImportSheet(app, dismiss = { importingBundle = false })
    }

    viewingLogs?.let { plugin ->
        val logDump = remember(plugin) {
            buildString {
                appendLine("ID: ${plugin.id} · 执行层: ${plugin.executionTier}")
                if (plugin.dirPath.isNotBlank()) appendLine("目录: ${plugin.dirPath}")
                if (plugin.grantedCapabilities.isNotEmpty()) appendLine("已授能力: ${plugin.grantedCapabilities.joinToString(", ")}")
                plugin.recentLogs.forEach { log ->
                    val ts = if (log.ts > 0L) UiTimeFormat.formatTimeSec(log.ts) else "--:--:--"
                    appendLine("[$ts ${log.level.uppercase()}] ${log.message}")
                }
            }.trim()
        }
        GaliaisAlertDialog(
            title = "${plugin.name} · 诊断与日志",
            onDismissRequest = { viewingLogs = null },
            confirmText = "复制日志",
            onConfirm = {
                scope.launch {
                    clipboard.setClipEntry(ClipData.newPlainText("plugin-logs", logDump).toClipEntry())
                    app.conversations.notify("已复制插件诊断日志")
                }
            },
            dismissText = "关闭",
        ) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("ID: ${plugin.id}  ·  执行层: ${plugin.executionTier}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                    if (plugin.dirPath.isNotBlank()) {
                        Text("目录: ${plugin.dirPath}", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (plugin.grantedCapabilities.isNotEmpty()) {
                        Text("已授能力: ${plugin.grantedCapabilities.joinToString(", ")}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                    }
                    Hairline()
                    if (plugin.recentLogs.isEmpty()) {
                        Text("暂无运行日志", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
                    } else {
                        plugin.recentLogs.forEach { log ->
                            val ts = if (log.ts > 0L) UiTimeFormat.formatTimeSec(log.ts) else "--:--:--"
                            val color = when (log.level) {
                                "error" -> G.danger
                                "warn" -> G.warning
                                else -> G.ink
                            }
                            Text("[$ts ${log.level.uppercase()}] ${log.message}", style = SolTextRole.CodeCaption.style(), color = color)
                        }
                    }
                }
            }
        }
    }

    editingGrants?.let { (plugin, generation) ->
        HostPluginGrantsSheet(plugin, { editingGrants = null }) { nextCaps ->
            app.extensions.updateHostPluginGrants(plugin.id, nextCaps, generation)
            editingGrants = null
        }
    }

    viewingSnapshots?.let { plugin ->
        var snapshotList by remember(plugin.id) { mutableStateOf<List<HostPluginSourceSnapshot>>(emptyList()) }
        var viewedGeneration by remember(plugin.id) { mutableStateOf(hostPlugins.generationId) }
        var loadingSnapshots by remember(plugin.id) { mutableStateOf(true) }
        var failure by remember(plugin.id) { mutableStateOf<String?>(null) }
        LaunchedEffect(plugin.id, hostPlugins.generationId) {
            loadingSnapshots = true
            failure = null
            val gen = hostPlugins.generationId
            try {
                snapshotList = app.extensions.listHostPluginSnapshots(plugin.id)
                viewedGeneration = gen
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure = e.message ?: "读取快照失败" }
            finally { loadingSnapshots = false }
        }
        GaliaisSheetScaffold(
            title = "${plugin.name} · 源码快照",
            subtitle = "每次由 Agent 升级或覆写前自动归档，可随时回滚",
            onDismiss = { viewingSnapshots = null },
        ) {
            if (loadingSnapshots) {
                Text("正在读取快照记录…", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
            } else if (failure != null) {
                Text(failure.orEmpty(), style = SolTheme.typography.bodySmall, color = G.danger)
            } else if (snapshotList.isEmpty()) {
                Text("暂无可回滚的历史快照", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
            } else {
                CrispCard(padding = PaddingValues(0.dp)) {
                    snapshotList.forEachIndexed { idx, snap ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("v${snap.version}", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (snap.createdAt > 0L) UiTimeFormat.formatMonthDayTimeSec(snap.createdAt) else snap.id,
                                        style = SolTextRole.CodeCaption.style(),
                                        color = G.inkMuted,
                                    )
                                    TagPill("${snap.fileCount} 文件", fg = G.inkMuted, bg = G.surfaceSubtle)
                                }
                                if (snap.note.isNotBlank()) {
                                    Text(snap.note, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                                }
                            }
                            CompactActionButton("回滚", enabled = runtimeReady, onClick = {
                                val expectedGen = viewedGeneration
                                viewingSnapshots = null
                                pendingConfirm = Triple("恢复源码快照", "将把「${plugin.name}」恢复到 ${snap.version} 并重新加载。") {
                                    scope.launch {
                                        onBusy("正在恢复源码快照…")
                                        try { app.extensions.rollbackHostPluginSnapshot(plugin.id, snap.id, expectedGen) }
                                        catch (e: Exception) { app.conversations.notify("恢复失败 · ${e.message}") }
                                        finally { onBusy(null) }
                                    }
                                }
                            })
                        }
                        if (idx < snapshotList.lastIndex) Hairline()
                    }
                }
            }
        }
    }

    pendingConfirm?.let { (title, message, action) ->
        GaliaisConfirmDialog(
            title = title,
            message = message,
            confirmText = "确认",
            danger = true,
            onConfirm = {
                pendingConfirm = null
                action()
            },
            onDismiss = { pendingConfirm = null },
        )
    }

    PluginSlotOverlayHost(app, defaultCwd, openingSurface, openingPanel, { openingSurface = it }, { openingPanel = it })
}

@Composable
private fun HostPluginGrantsSheet(
    plugin: HostPluginInfo,
    onDismiss: () -> Unit,
    onSave: suspend (List<String>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by remember(plugin) { mutableStateOf(plugin.configuredCapabilities.toSet()) }
    GaliaisSheetScaffold(
        title = "${plugin.name} · 权限",
        subtitle = "撤销必需权限会阻止插件运行。基础权限始终生效。",
        onDismiss = { if (!saving) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !saving, onClick = onDismiss)
            PrimaryPillButton("保存权限", enabled = !saving, modifier = Modifier.weight(1f), onClick = {
                if (!saving) {
                    saving = true
                    scope.launch {
                        try { onSave(selected.toList()) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.message ?: "保存失败" }
                        finally { saving = false }
                    }
                }
            })
        },
    ) {
        PluginPermissionChoices(plugin, selected, { selected = it }, enabled = !saving)
        error?.let { Text(it, color = G.danger, style = SolTheme.typography.bodySmall) }
    }
}

@Composable
private fun hostPluginStatusStyle(status: String) = when (status) {
    "active" -> Triple("运行中", G.success, G.successTint)
    "safe_mode_skipped" -> Triple("安全模式跳过", G.warning, G.warningTint)
    "failed" -> Triple("运行异常", G.danger, G.dangerTint)
    "incompatible" -> Triple("能力不兼容", G.danger, G.dangerTint)
    "invalid" -> Triple("清单无效", G.danger, G.dangerTint)
    else -> Triple("已停用", G.inkMuted, G.surfaceSubtle)
}

@Composable
private fun LocalHostPluginCreateSheet(
    onDismiss: () -> Unit,
    onCreate: suspend (id: String, name: String, description: String, executionTier: String, template: String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var id by remember { mutableStateOf("local.my-tool") }
    var name by remember { mutableStateOf("我的本地插件") }
    var description by remember { mutableStateOf("本地 $APP_NAME 扩展插件") }
    var executionTier by remember { mutableStateOf("process-isolated") }
    var template by remember { mutableStateOf("basic") }
    var error by remember { mutableStateOf<String?>(null) }

    GaliaisSheetScaffold(
        title = "新建本地插件",
        subtitle = "创建清单与入口文件，保存后按当前环境加载。",
        onDismiss = { if (!saving) onDismiss() },
        footer = {
            SecondaryPillButton("取消", enabled = !saving, onClick = onDismiss)
            PrimaryPillButton(if (saving) "创建中" else "创建插件", enabled = !saving, modifier = Modifier.weight(1f), onClick = {
                val cleanId = id.trim()
                val cleanName = name.trim()
                if (!Regex("^[a-z0-9][a-z0-9._-]{1,63}$").matches(cleanId)) {
                    error = "插件 ID 需 2~64 位小写字母、数字、点、短横线或下划线"
                    return@PrimaryPillButton
                }
                if (cleanName.isBlank()) {
                    error = "请填写插件名称"
                    return@PrimaryPillButton
                }
                if (!saving) {
                    saving = true
                    error = null
                    scope.launch {
                        try {
                            onCreate(cleanId, cleanName, description.trim(), executionTier, template)
                            onDismiss()
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.message ?: "创建插件失败" }
                        finally { saving = false }
                    }
                }
            })
        },
    ) {
        Text("运行方式", style = SolTheme.typography.labelMedium, color = G.inkMuted)
        SegmentedPillBar(
            options = listOf("process-isolated" to "受限进程", "worker-isolated" to "独立线程", "trusted-in-process" to "主线程"),
            selected = executionTier,
            onSelect = { if (!saving && template != "bot") executionTier = it },
        )
        Text("插件模板", style = SolTheme.typography.labelMedium, color = G.inkMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "basic" to "命令与网页面板",
                "sdui" to "原生界面",
                "hook" to "消息处理",
                "translator" to "协议转换",
                "flow" to "事件流程",
                "bot" to "Bot 驱动",
                "driver" to "AI 驱动",
            ).forEach { (key, label) ->
                SelectableChip(label, selected = template == key, onClick = {
                    if (!saving) {
                        template = key
                        if (key == "bot" || key == "driver") executionTier = "process-isolated"
                    }
                })
            }
        }
        when (template) {
            "bot" -> PluginNote("在受限进程中统计文本、提取待办或通过 llm.invoke 生成回复。创建后可在 Bot 编辑器选择此驱动。")
            "driver" -> PluginNote("在受限进程中通过宿主网关 llm.invoke 提供自定义 Agent 驱动。")
            "flow" -> PluginNote("订阅会话完成事件，调用本地计数服务。执行插件命令可查看本次启动后的回合数。")
        }
        GaliaisTextField(
            enabled = !saving,
            value = id,
            onValueChange = { id = it.lowercase(); error = null },
            label = { Text("插件 ID") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
            modifier = Modifier.fillMaxWidth(),
        )
        GaliaisTextField(
            enabled = !saving,
            value = name,
            onValueChange = { name = it; error = null },
            label = { Text("插件显示名称") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        GaliaisTextField(
            enabled = !saving,
            value = description,
            onValueChange = { description = it },
            label = { Text("功能简介") },
            minLines = 2,
            maxLines = 4,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        error?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
    }
}
