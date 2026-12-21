package com.galiais.agent.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolTextInput
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolWorkspaceFrame
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.Locale

private enum class WorkbenchPage(val title: String) { SOURCE("源码"), REVIEW("变更"), DEBUG("调试"), MONITOR("监控") }

private class Confirmation(val title: String, val detail: String, val action: String, val proceed: () -> Unit)
private class ConsoleResult(
    val generation: String,
    val title: String,
    val text: String,
    val preview: HostPluginSduiPayload? = null,
    val logs: List<HostPluginLog> = emptyList(),
    val failed: Boolean = false,
)

@Stable
private class Workbench(
    private val app: GaliaisApplication,
    private val scope: CoroutineScope,
    private val id: String,
) {
    private val mode = app.runtime.snapshot.value.mode
    private val environment = app.settings.state.value.defaultLinuxEnv().id
    fun sameHost(currentMode: String, currentEnvironment: String) = mode == currentMode && environment == currentEnvironment

    var page by mutableStateOf(WorkbenchPage.SOURCE)
    var draft by mutableStateOf<PluginSourceDraft?>(null)
        private set
    var selected by mutableStateOf(PLUGIN_MANIFEST)
    var authorization by mutableStateOf<HostPluginReview?>(null)
    var validation by mutableStateOf<CheckedPluginSource?>(null)
        private set
    var applyReport by mutableStateOf<PluginApplyReport?>(null)
    var console by mutableStateOf<ConsoleResult?>(null)
    private var consoleSession = Any()
    var snapshots by mutableStateOf<List<HostPluginSourceSnapshot>?>(null)
    var busy by mutableStateOf("")
    var error by mutableStateOf("")
    var confirmation by mutableStateOf<Confirmation?>(null)
    var writing by mutableStateOf(false)
    val idle get() = busy.isEmpty()
    val dirty get() = draft?.changed?.isNotEmpty() == true
    private val host get() = app.extensions.hostPlugins.value

    fun confirm(title: String, detail: String, action: String, proceed: () -> Unit) {
        if (idle) confirmation = Confirmation(title, detail, action, proceed)
    }

    fun close(onDismiss: () -> Unit) {
        if (writing) return
        if (!dirty) onDismiss()
        else confirmation = Confirmation("放弃草稿", "${draft?.changed?.size} 个文件的改动尚未应用。", "放弃并退出", onDismiss)
    }

    fun resetConsole() {
        consoleSession = Any()
        console = null
    }

    private fun launch(description: String, mutation: Boolean = false, action: suspend () -> Unit) {
        if (!idle) return
        busy = description
        writing = mutation
        error = ""
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "$description 失败" }
            finally {
                writing = false
                busy = ""
            }
        }
    }

    private fun checkGeneration(generation: String) {
        check(sameHost(app.runtime.snapshot.value.mode, app.settings.state.value.defaultLinuxEnv().id)) {
            "Linux 环境已变化，请切回原环境"
        }
        check(app.runtime.snapshot.value.ready && generation.isNotBlank() && generation == host.generationId &&
            host.plugins.any { it.id == id && !it.isCore }) { "插件环境已变化，请同步源码" }
    }

    private suspend fun request(method: String, payload: JSONObject, timeout: Long = 25_000) =
        app.hostOps.pluginWorkbenchRequest(method, payload, timeout)

    private suspend fun read(keepEdits: Boolean) {
        val generation = host.generationId
        checkGeneration(generation)
        val result = request("readSource", jsonOf("pluginId" to id, "expectedGenerationId" to generation))
        val previous = draft.takeIf { keepEdits && dirty }
        val next = withContext(Dispatchers.Default) {
            val incoming = PluginSourceDraft.read(id, generation, result)
            previous?.mergeOnto(incoming) ?: incoming
        }
        checkGeneration(generation)
        val entry = host.plugins.find { it.id == id }?.entrypoint?.removePrefix("./")
        if (draft == null || selected !in next.documents) selected = entry?.takeIf { it in next.documents } ?: PLUGIN_MANIFEST
        draft = next
        authorization = null
        validation = null
        snapshots = null
        console = null
    }

    fun load(merge: Boolean = true) = launch("读取源码") {
        app.extensions.refreshHostPlugins()
        read(merge)
    }

    fun replace(next: PluginSourceDraft, name: String = selected) {
        if (!idle) return
        draft = next
        selected = name.takeIf { it in next.documents } ?: PLUGIN_MANIFEST
        authorization = null
        validation = null
        console = null
        error = ""
    }

    fun revert(source: PluginSourceDraft, path: String) {
        if (draft !== source) return
        try { replace(source.revert(path)) }
        catch (e: IllegalArgumentException) { error = e.message ?: "无法撤销此文件" }
    }

    fun validate(revision: PluginSourceDraft) = launch("校验源码") {
        page = WorkbenchPage.REVIEW
        authorization = null
        validation = null
        checkGeneration(revision.generation)
        val payload = withContext(Dispatchers.Default) { revision.payload() }
        val result = request("validate", payload, 60_000)
        checkGeneration(revision.generation)
        if (draft !== revision) return@launch
        val checked = withContext(Dispatchers.Default) { CheckedPluginSource(revision, result) }
        checkGeneration(revision.generation)
        validation = checked
        if (checked.ok && checked.requiresImport(host.plugins.single { it.id == id })) {
            val bundle = jsonOf("manifest" to payload.getJSONObject("manifest"), "files" to payload.getJSONObject("files"))
            val review = app.extensions.reviewPlugin(bundle)
            checkGeneration(revision.generation)
            check(review.generation == revision.generation && draft === revision)
            authorization = review
        }
    }

    fun apply(source: CheckedPluginSource, optional: Set<String>) = launch("应用源码", mutation = true) {
        val revision = checkNotNull(draft)
        checkGeneration(revision.generation)
        val payload = withContext(Dispatchers.Default) { source.application(revision, host.generationId) }
        checkGeneration(revision.generation)
        if (source.requiresImport(host.plugins.single { it.id == id })) {
            val review = checkNotNull(authorization) { "请重新校验权限" }
            check(review.generation == revision.generation && review.manifest.id == id && source === validation)
            app.extensions.installReviewedPlugin(review, optional)
            applyReport = PluginApplyReport(jsonOf("ok" to true,
                "plugin" to jsonOf("status" to host.plugins.find { it.id == id }?.status)))
            read(keepEdits = false)
            return@launch
        }
        authorization = null
        validation = null
        applyReport = null
        try {
            applyReport = PluginApplyReport(request("applySource", payload, 90_000))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("未确认应用结果，请同步源码后核对\n" + e.message.orEmpty())
        }
        app.extensions.refreshHostPlugins()
        read(keepEdits = applyReport?.ok != true)
    }

    fun listSnapshots() = launch("读取快照") {
        val generation = host.generationId
        val result = app.extensions.listHostPluginSnapshots(id)
        checkGeneration(generation)
        snapshots = result
    }

    fun restore(snapshot: HostPluginSourceSnapshot, generation: String) = launch("恢复快照", mutation = true) {
        checkGeneration(generation)
        require(snapshot.pluginId == id && snapshot.id.isNotBlank()) { "快照与插件不匹配" }
        app.extensions.rollbackHostPluginSnapshot(id, snapshot.id, generation)
        applyReport = null
        read(keepEdits = false)
    }

    fun preview(revision: PluginSourceDraft, name: String) = launch("校验原生页面") {
        page = WorkbenchPage.DEBUG
        console = null
        val session = consoleSession
        val tree = withContext(Dispatchers.Default) { revision.previewTree(name) }
        val result = request("validateSdui", jsonOf("tree" to tree))
        check(result.optBoolean("ok")) { result.arr("errors").strings().joinToString("\n").ifBlank { "原生页面无效" } }
        if (tree.optJSONArray("nodes") == null) tree.put("nodes", tree.getJSONArray("children"))
        checkGeneration(revision.generation)
        if (session !== consoleSession) return@launch
        console = ConsoleResult(revision.generation, "草稿预览 · $name", result.arr("warnings").strings().joinToString("\n"),
            HostPluginSduiPayload.fromJson(tree))
    }

    fun test(plugin: HostPluginInfo, generation: String, cwd: String?, kind: PluginTestKind, name: String, args: String) =
        launch("测试已安装版本") {
            console = null
            val session = consoleSession
            checkGeneration(generation)
            val active = host.plugins.single { it.id == id }
            check(!host.safeMode && active.grantedCapabilities == plugin.grantedCapabilities) { "插件权限已变化" }
            val params = kind.request(active, generation, cwd, name, args)
            val surface = kind == PluginTestKind.SURFACE
            val slot = kind == PluginTestKind.SLOT
            val response = request(if (surface) "testSdui" else "test", params)
            val ok = response.optBoolean("ok")
            val slotResultObj = if (slot) response.optJSONObject("result") else null
            val output = withContext(Dispatchers.Default) {
                when {
                    !ok -> response.cleanStr("error") ?: "未收到测试结果"
                    surface -> "${response.optInt("nodeCount")} 个节点"
                    slot && slotResultObj != null -> "${slotResultObj.optJSONArray("nodes")?.length() ?: 0} 个节点"
                    else -> response.opt("result").pretty(16_000)
                }
            }
            checkGeneration(generation)
            check(!host.safeMode && host.plugins.single { it.id == id }.let {
                it.enabled && it.status == "active" && it.grantedCapabilities == active.grantedCapabilities
            }) { "插件状态已变化" }
            val status = if (ok) "通过" else "失败"
            if (session !== consoleSession) return@launch
            val previewPayload = when {
                ok && surface -> HostPluginSduiPayload.fromJson(response)
                ok && slot && slotResultObj != null -> HostPluginSduiPayload.fromJson(slotResultObj)
                else -> null
            }
            console = ConsoleResult(generation, "$name · $status · ${response.optLong("durationMs")} ms", output,
                previewPayload, response.workbenchLogs(), !ok)
        }
}

@Composable
internal fun PluginWorkbenchSheet(app: GaliaisApplication, plugin: HostPluginInfo, cwd: String?, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val state = remember(app, plugin.id) { Workbench(app, scope, plugin.id) }
    val host by app.extensions.hostPlugins.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val live = host.plugins.find { it.id == plugin.id }
    val sameHost = state.sameHost(runtime.mode, settings.defaultLinuxEnv().id)
    val online = sameHost && runtime.ready && live != null && !live.isCore && host.generationId.isNotBlank()
    val current = online && state.draft?.generation == host.generationId
    val close = { state.close(onDismiss) }
    LaunchedEffect(online, state) { if (online && state.draft == null) state.load() }
    LaunchedEffect(host.generationId, live?.status, live?.grantedCapabilities, host.safeMode, online, cwd) {
        state.resetConsole()
        state.snapshots = null
    }
    val dialogOrder = remember { nextModalLayerOrder() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
        dismissOnClickOutside = false, decorFitsSystemWindows = false)) {
        InWindowModalHost(layerOrder = dialogOrder) {
            SyncFullscreenDialogWindow()
            SolWorkspaceFrame(
                Modifier.fillMaxSize().galiaisCanvasBackground().statusBarsPadding()
                    .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
                header = {
                    GaliaisTopBar("插件工作台", subtitle = state.busy.ifBlank { "${plugin.id} · ${live?.version ?: plugin.version}" },
                        onBack = close, loading = !state.idle) {
                        CompactActionButton("校验", { state.draft?.let(state::validate) }, enabled = current && state.idle,
                            primary = state.dirty, icon = GaliaisIcons.CheckCircle)
                    }
                    SegmentedPillBar(WorkbenchPage.entries.map { it to it.title }, state.page, { state.page = it },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                    if (!online || state.draft != null && !current) {
                        val reason = when {
                            !sameHost -> "Linux 环境已变化，请切回原环境"
                            !online -> "插件暂不可用"
                            else -> "运行版本已变化，请同步源码"
                        }
                        Text(reason,
                            color = G.warning, style = SolTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
                    }
                    if (state.error.isNotBlank()) {
                        SelectionContainer {
                            Text(state.error, style = SolTheme.typography.bodySmall, color = G.danger,
                                modifier = Modifier.padding(horizontal = 16.dp).heightIn(max = 88.dp).verticalScroll(rememberScrollState()))
                        }
                    }
                },
            ) {
                AnimatedTabContent(state.page, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp),
                    tabOrder = WorkbenchPage.entries, animateSize = false, label = "pluginWorkbench") { page ->
                    when (page) {
                        WorkbenchPage.SOURCE -> WorkbenchEditor(state, online, current)
                        WorkbenchPage.REVIEW -> WorkbenchChanges(state, live ?: plugin, current, online, host.generationId)
                        WorkbenchPage.DEBUG -> WorkbenchConsole(app, state, live ?: plugin, host.generationId, cwd,
                            online && !host.safeMode && live.status == "active" && live.enabled)
                        WorkbenchPage.MONITOR -> WorkbenchMonitor(app, live ?: plugin, host.generationId, online && state.page == page)
                    }
                }
            }
            state.confirmation?.let { prompt ->
                GaliaisConfirmDialog(prompt.title, prompt.detail, prompt.action, danger = true, confirmEnabled = !state.writing,
                    onConfirm = { state.confirmation = null; prompt.proceed() }, onDismiss = { state.confirmation = null })
            }
        }
    }
}

@Composable
private fun WorkbenchEditor(state: Workbench, online: Boolean, current: Boolean) {
    val draft = state.draft
    val selected = state.selected
    var newFile by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompactActionButton(if (draft == null) "读取源码" else "同步", { state.load() },
                icon = GaliaisIcons.Refresh, enabled = online && state.idle)
            if (draft != null) {
                CompactActionButton("新文件", { newFile = "" }, icon = GaliaisIcons.Add, enabled = state.idle)
                if (selected.endsWith(".json", true) && selected != PLUGIN_MANIFEST) {
                    CompactActionButton("预览原生页", { state.preview(draft, selected) }, enabled = current && state.idle)
                }
                if (draft.canRemove(selected)) {
                    CompactActionButton("移除文件", {
                        state.confirm("移除 $selected", "应用后会从插件中移除此文件。", "移除") {
                            state.replace(draft.remove(selected))
                        }
                    }, enabled = state.idle, danger = true)
                }
                if (state.dirty) CompactActionButton("放弃全部", {
                    state.confirm("放弃全部改动", "将重新读取已安装版本，未应用的改动会丢失。", "放弃并读取") {
                        state.load(merge = false)
                    }
                }, enabled = online && state.idle, danger = true)
            }
        }
        if (draft == null) {
            if (state.idle) Hint("尚未读取源码。恢复连接后可重新读取。")
            return@Column
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            draft.documents.keys.forEach { path ->
                SelectableChip(if (path in draft.changed) "$path •" else path, selected == path, { state.selected = path })
            }
        }
        if (draft.documents.size == 1 && draft.base.size == 1) Hint("没有可读取的源码文件。覆盖内置版本需提供入口文件。")
        val content = draft.documents.getValue(selected)
        key(selected) {
            GaliaisTextField(content, { state.replace(draft.edit(selected, it)) },
                modifier = Modifier.fillMaxWidth().weight(1f), readOnly = !state.idle,
                textStyle = SolTextRole.Code.style(), keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false, keyboardType = KeyboardType.Text,
                ), label = { Text(selected) })
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${content.length} 字符 · 已改 ${draft.changed.size} 个文件", style = SolTheme.typography.labelSmall,
                color = G.inkMuted, modifier = Modifier.weight(1f))
            CompactActionButton("查看变更", { state.page = WorkbenchPage.REVIEW }, enabled = state.dirty,
                icon = GaliaisIcons.FileDiff)
        }
        newFile?.let { name ->
            val issue = draft.pathError(name)
            GaliaisAlertDialog("新建源码文件", { newFile = null }, "新建", onConfirm = {
                if (state.idle && issue == null) {
                    state.replace(draft.edit(name, ""), name)
                    newFile = null
                }
            }, confirmEnabled = issue == null && state.idle) {
                SolTextInput(name, { newFile = it }, placeholder = "相对路径，例如 src/view.mjs", monospace = true)
                if (name.isNotEmpty() && issue != null) Hint(issue, failed = true)
            }
        }
    }
}

@Composable
private fun WorkbenchChanges(state: Workbench, plugin: HostPluginInfo, current: Boolean, online: Boolean, generation: String) {
    val draft = state.draft
    val check = state.validation
    val requiresImport = check?.requiresImport(plugin) == true
    val review = state.authorization?.takeIf { current && it.generation == generation && requiresImport }
    var grants by remember(review) { mutableStateOf(review?.initialSelection.orEmpty()) }
    val canApply = !requiresImport || review != null && review.blockedReason.isBlank() && !review.needsTrust
    val report = state.applyReport
    var chosen by remember(draft) { mutableStateOf(draft?.changed?.firstOrNull()) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (report != null) item {
            CrispCard(verticalSpacing = 6.dp) {
                Hint(report.message, failed = !report.ok)
                if (report.snapshotId != null) Hint("更新前快照 · ${report.snapshotId}")
                report.logs.takeLast(8).forEach { LogLine(it) }
            }
        }
        if (draft != null) {
            item {
                CrispCard(verticalSpacing = 8.dp) {
                    Text("${draft.changed.size} 个文件有改动", color = G.ink, style = SolTheme.typography.titleSmall)
                    if (!current) Hint("同步源码后可重新校验。")
                    else if (check == null) Hint("校验清单、文件路径、静态规则和脚本语法，不运行草稿。")
                    if (check != null) {
                        Hint(if (check.ok) "静态校验通过 · ${check.scripts.size} 个脚本" else "校验失败", failed = !check.ok)
                        check.errors.forEach { Hint(it, failed = true) }
                        check.warnings.forEach { Hint("警告 · $it") }
                        check.info?.let { info ->
                            val tier = when (info.executionTier) {
                                "worker-isolated" -> "独立线程"
                                "process-isolated" -> "受限进程"
                                "trusted-in-process" -> "宿主主线程"
                                else -> info.executionTier
                            }
                            Hint("${info.name} · ${info.version} · $tier")
                            if (info.requiredCapabilities.isNotEmpty()) Hint("必需 · ${info.requiredCapabilities.joinToString()}")
                            if (info.optionalCapabilities.isNotEmpty()) Hint("可选 · ${info.optionalCapabilities.joinToString()}")
                        }
                    }
                    if (review != null) {
                        SectionLabel("重新授权")
                        PluginReviewDetails(review, grants, { grants = it }, state.idle)
                    } else if (requiresImport) Hint("运行方式、权限或依赖已变化，请重新校验并确认授权。", failed = true)
                    if (state.dirty) PrimaryPillButton(if (requiresImport) "确认授权并更新" else "应用改动", {
                        if (check != null) {
                            val files = draft.changed.joinToString("\n") { "${draft.changeLabel(it)} · $it" }
                            state.confirm("更新 ${draft.id}", "将替换以下文件。启用中的插件会重新加载并运行新代码。\n$files", "应用") {
                                state.apply(check, grants)
                            }
                        }
                    }, enabled = current && state.idle && check?.ok == true && canApply, modifier = Modifier.fillMaxWidth())
                }
            }
            if (draft.changed.isNotEmpty()) item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    draft.changed.forEach { path ->
                        SelectableChip("${draft.changeLabel(path)} · $path", chosen == path, { chosen = path })
                    }
                }
            }
            chosen?.let { path ->
                item(key = "diff:$path") {
                    val diff by produceState<FileDiff?>(null, draft, path) {
                        value = withContext(Dispatchers.Default) {
                            val text = unifiedDiff(path, draft.base[path].orEmpty(), draft.documents[path].orEmpty())
                            FileDiff(path, draft.changeLabel(path), text)
                        }
                    }
                    diff?.let { DiffView(it, initiallyExpanded = true) } ?: Hint("正在比较文件")
                    SolActionStrip(wrap = true) {
                        if (path in draft.documents) CompactActionButton("编辑", {
                            state.selected = path
                            state.page = WorkbenchPage.SOURCE
                        }, icon = GaliaisIcons.FilePen)
                        CompactActionButton("撤销此文件", {
                            state.confirm("撤销 $path", "只放弃此文件的改动。", "撤销") {
                                state.revert(draft, path)
                            }
                        }, enabled = state.idle, icon = GaliaisIcons.Undo)
                    }
                }
            }
        }
        item {
            SectionHeader("源码快照") {
                CompactActionButton("读取快照", state::listSnapshots, enabled = online && state.idle, icon = GaliaisIcons.History)
            }
        }
        val snapshots = state.snapshots
        if (snapshots != null) {
            if (snapshots.isEmpty()) item { Hint("尚无可恢复的快照") }
            items(snapshots, key = { "snapshot:${it.id}" }) { snap ->
                CrispCard(verticalSpacing = 6.dp) {
                    Hint("${snap.version} · ${UiTimeFormat.formatFullDateTime(snap.createdAt)} · ${snap.fileCount} 个文件")
                    if (snap.note.isNotBlank()) Hint(snap.note)
                    CompactActionButton("恢复快照", {
                        val discard = if (state.dirty) "未应用的草稿会丢失。" else ""
                        state.confirm("恢复 ${snap.version}", "恢复 ${snap.id} 中的源码，保留当前配置与授权。$discard", "恢复") {
                            state.restore(snap, generation)
                        }
                    }, enabled = online && state.idle, danger = true)
                }
            }
        }
    }
}

@Composable
private fun WorkbenchConsole(
    app: GaliaisApplication, state: Workbench, plugin: HostPluginInfo, generation: String, cwd: String?, active: Boolean,
) {
    val kinds = PluginTestKind.entries.filter {
        if (it == PluginTestKind.RPC) "rpc" in plugin.grantedCapabilities else it.targets(plugin).isNotEmpty()
    }
    var preferred by remember(plugin.id) { mutableStateOf<PluginTestKind?>(null) }
    val kind = preferred?.takeIf { it in kinds } ?: kinds.firstOrNull()
    val console = state.console?.takeIf { it.generation == generation }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (console != null) {
            CrispCard(verticalSpacing = 8.dp) {
                Text(console.title, style = SolTheme.typography.titleSmall, color = if (console.failed) G.danger else G.ink)
                if (console.text.isNotBlank()) SelectionContainer {
                    Text(console.text, style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                }
                console.preview?.let { preview ->
                    val form = remember(console) { mutableStateMapOf<String, Any>() }
                    Hint("仅预览，操作不会提交")
                    if (preview.title.isNotBlank()) Text(preview.title, style = SolTheme.typography.titleMedium, color = G.ink)
                    if (preview.subtitle.isNotBlank()) Hint(preview.subtitle)
                    preview.nodes.forEach { PluginSduiNode(it, form, onAction = {}) }
                }
                console.logs.takeLast(6).forEach { LogLine(it) }
                CompactActionButton("清空输出", { state.console = null }, ghost = true)
            }
        }
        SectionHeader("测试已安装版本")
        when {
            !active -> Hint("插件未运行。启用后可测试已注册的功能。")
            kind == null -> Hint("当前插件没有可用的命令、面板、原生页或 RPC。")
            else -> {
                val targets = kind.targets(plugin)
                var target by remember(generation, kind, targets) { mutableStateOf(targets.firstOrNull().orEmpty()) }
                var args by remember(generation, kind, target, cwd) { mutableStateOf("") }
                if (kinds.size > 1) SegmentedPillBar(kinds.map { it to it.label }, kind, { preferred = it })
                if (kind == PluginTestKind.RPC) {
                    val methods by produceState(emptyList<String>(), generation, plugin.id) {
                        try { value = pluginMetrics(app, plugin.id, generation).rpcMethods }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* The manual field remains available. */ }
                    }
                    if (methods.isNotEmpty()) SolActionStrip(wrap = true) {
                        methods.forEach { name -> SelectableChip(name, target == name, { target = name }) }
                    }
                    SolTextInput(target, { target = it }, placeholder = "插件内的方法名", monospace = true)
                } else {
                    SolActionStrip(wrap = true) {
                        targets.forEach { name -> SelectableChip(name, target == name, { target = name }) }
                    }
                }
                if (kind != PluginTestKind.PANEL) SolTextInput(args, { args = it },
                    placeholder = when (kind) {
                        PluginTestKind.COMMAND -> "命令参数"
                        PluginTestKind.HOOK -> "测试文本或 JSON，如 {\"text\":\"hello\"}"
                        else -> "JSON 参数，可留空"
                    },
                    singleLine = false, maxLines = 6, monospace = true)
                Hint("测试会运行已安装的插件代码，可能更改工作区或插件数据。草稿不会执行。")
                if (!cwd.isNullOrBlank()) Hint(cwd)
                PrimaryPillButton("运行测试", {
                    state.test(plugin, generation, cwd, kind, target, args)
                }, enabled = state.idle && target.isNotBlank(), icon = GaliaisIcons.Play)
            }
        }
        Hint("预览草稿时，在源码页打开含 nodes 或 children 数组的 JSON 文件，再选择预览原生页。")
    }
}

private suspend fun pluginMetrics(app: GaliaisApplication, id: String, generation: String): PluginMetrics {
    val result = app.hostOps.pluginWorkbenchRequest("metrics", jsonOf("pluginId" to id, "expectedGenerationId" to generation), 10_000)
    return PluginMetrics(id, generation, result)
}

@Composable
private fun WorkbenchMonitor(app: GaliaisApplication, plugin: HostPluginInfo, generation: String, online: Boolean) {
    var auto by remember { mutableStateOf(false) }
    var seq by remember { mutableIntStateOf(0) }
    var metrics by remember(plugin.id, generation, online) { mutableStateOf<PluginMetrics?>(null) }
    var failure by remember(generation) { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var errorsOnly by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(online, generation, plugin.id, auto, seq, lifecycle, focused) {
        if (!online || !focused) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            do {
                loading = true
                try {
                    metrics = pluginMetrics(app, plugin.id, generation)
                    failure = ""
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e.message ?: "读取监控数据失败"
                } finally {
                    loading = false
                }
                if (auto) delay(5_000)
            } while (auto && isActive)
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            SolActionStrip(wrap = true) {
                CompactActionButton(if (loading) "刷新中" else "刷新", { seq++ }, enabled = online && !loading,
                    icon = GaliaisIcons.Refresh)
                SelectableChip("每 5 秒刷新", auto, { auto = !auto }, enabled = online)
                SelectableChip("仅异常", errorsOnly, { errorsOnly = !errorsOnly })
            }
        }
        if (failure.isNotBlank()) item { Hint("监控未更新 · $failure", failed = true) }
        val data = metrics
        if (data != null) {
            item {
                CrispCard(verticalSpacing = 6.dp) {
                    Text("${data.calls} 次调用 · ${data.errors} 次失败", style = SolTheme.typography.titleMedium, color = G.ink)
                    Hint("启动 ${ms(data.activationMs)} · 最近 ${ms(data.lastMs)}")
                    Hint("平均 ${ms(data.averageMs)} · 最慢 ${ms(data.maxMs)}")
                    if (data.endpoints.isNotEmpty()) Hint("服务 · " + data.endpoints.joinToString("、"))
                }
            }
            item { SectionHeader("最近调用") }
            val recent = data.recent.filter { !errorsOnly || !it.ok }
            if (recent.isEmpty()) item { Hint("没有符合条件的调用") }
            items(recent) { call ->
                Hint("${UiTimeFormat.formatTimeSec(call.at)} · ${call.operation} · ${ms(call.ms)} · " +
                    if (call.ok) "成功" else "失败", failed = !call.ok)
            }
        }
        item { SectionHeader("运行日志") }
        val logs = (data?.logs ?: plugin.recentLogs.asReversed()).filter { !errorsOnly || it.isIssue() }
        if (logs.isEmpty()) item { Hint("暂无符合条件的日志") }
        items(logs) { LogLine(it) }
    }
}

private fun ms(value: Double?) = if (value == null) "暂无" else String.format(Locale.ROOT, "%.1f ms", value)

private fun HostPluginLog.isIssue() = level.lowercase() in setOf("warn", "warning", "error", "fatal")

@Composable
private fun LogLine(log: HostPluginLog) {
    SelectionContainer {
        Text("${UiTimeFormat.formatTimeSec(log.ts)} · ${log.level}\n${log.message}",
            style = SolTextRole.CodeCaption.style(), color = if (log.isIssue()) G.danger else G.inkMuted)
    }
}

@Composable
private fun Hint(text: String, failed: Boolean = false) {
    SelectionContainer {
        Text(text, style = SolTheme.typography.bodySmall, color = if (failed) G.danger else G.inkMuted)
    }
}
