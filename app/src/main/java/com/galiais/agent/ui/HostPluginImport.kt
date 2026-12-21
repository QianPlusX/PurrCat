package com.galiais.agent.ui

import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.HostPluginInfo
import com.galiais.agent.engine.HostPluginReview
import com.galiais.agent.engine.hostPluginBaseGrants
import com.galiais.agent.ui.ds.SolMotionTokens
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class PluginReviewHost(val environment: String, val generation: String, val ready: Boolean = true)

internal class PluginReviewGate(private val read: () -> PluginReviewHost) {
    private val environment = read().environment
    private var running = false

    fun available(host: PluginReviewHost = read()) = host.ready && host.environment == environment && host.generation.isNotBlank()

    fun verify(expected: PluginReviewHost, review: HostPluginReview? = null) {
        check(available(expected) && expected == read() && (review == null || expected.generation == review.generation)) {
            "插件环境已变化，请重新预检"
        }
    }

    fun begin(expected: PluginReviewHost): Boolean {
        if (running || !available(expected) || expected != read()) return false
        running = true
        return true
    }

    fun finish() { running = false }
}

@Composable
internal fun pluginReviewSession(app: GaliaisApplication, sample: (() -> PluginReviewHost)?): Pair<PluginReviewHost, PluginReviewGate> {
    val current = if (sample != null) sample() else {
        val runtime by app.runtime.snapshot.collectAsState()
        val settings by app.settings.state.collectAsState()
        val plugins by app.extensions.hostPlugins.collectAsState()
        PluginReviewHost("${runtime.mode}/${settings.defaultLinuxEnv().id}", plugins.generationId, runtime.ready)
    }
    val latest by rememberUpdatedState(sample)
    val gate = remember(app) {
        PluginReviewGate {
            latest?.invoke() ?: app.runtime.snapshot.value.let { state ->
                PluginReviewHost("${state.mode}/${app.settings.state.value.defaultLinuxEnv().id}",
                    app.extensions.hostPlugins.value.generationId, state.ready)
            }
        }
    }
    return current to gate
}

/** Keep the controls mounted when Back is pressed during signature checks or an installation. */
@Composable
internal fun PluginTaskSheet(
    title: String,
    subtitle: String?,
    busy: Boolean,
    back: () -> Unit,
    error: String? = null,
    footer: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val dialogOrder = remember { nextModalLayerOrder() }
    Dialog(onDismissRequest = back, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false, decorFitsSystemWindows = false,
    )) {
        InWindowModalHost(layerOrder = dialogOrder) {
            SyncFullscreenDialogWindow()
            Column(Modifier.fillMaxSize().galiaisCanvasBackground().statusBarsPadding()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
                horizontalAlignment = Alignment.CenterHorizontally) {
                GaliaisTopBar(title, subtitle = subtitle, loading = busy, onBack = back)
                val width = Modifier.widthIn(max = 720.dp).fillMaxWidth()
                key(title) {
                    val scroll = rememberScrollState()
                    LaunchedEffect(error) { if (!error.isNullOrEmpty()) scroll.scrollTo(0) }
                    val reduced = LocalReducedMotion.current
                    val reveal = remember { Animatable(if (reduced) 1f else 0.75f) }
                    LaunchedEffect(reduced) {
                        if (reduced) reveal.snapTo(1f)
                        else reveal.animateTo(1f, tween(SolMotionTokens.TAB_CONTENT_MS))
                    }
                    Column(width.weight(1f).graphicsLayer { alpha = reveal.value }
                        .verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
                        if (!error.isNullOrEmpty()) Text(error, style = SolTheme.typography.bodySmall, color = G.danger)
                        content()
                    }
                }
                Hairline()
                Row(width.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp), content = footer)
            }
        }
    }
}

private val capabilityLabels = mapOf(
    "host.info" to "读取宿主信息", "log" to "记录插件日志", "lifecycle" to "管理插件生命周期",
    "commands" to "注册快捷命令", "settings.schema" to "提供配置页面",
    "ui.panel" to "显示网页面板", "ui.composerAction" to "添加输入栏操作",
    "ui.sdui" to "渲染原生界面", "ui.slot" to "在应用页面挂载控件",
    "hooks.prompt" to "处理发送内容和回复", "workspace.read" to "读取工作区文件",
    "workspace.write" to "写入工作区文件", "storage.local" to "保存插件数据",
    "events.observe" to "读取会话事件", "rpc" to "注册远程调用方法",
    "services.provide" to "提供插件服务", "services.consume" to "调用插件服务",
    "agent.driver" to "注册 Agent 驱动", "provider.translator" to "转换服务商协议",
    "deps.npm" to "安装 npm 依赖",
    "events.publish" to "发布插件事件", "bot.observe" to "接收 Bot 运行状态",
    "bridge.call" to "调用其他插件的服务", "bridge.provide" to "与指定插件共享服务",
    "bot.driver" to "参与 Bot 房间对话",
    "secrets.local" to "读写插件专属加密密钥",
    "net.http" to "访问声明的外部 HTTPS 接口",
    "llm.invoke" to "通过宿主网关调用大模型推理",
)

internal fun pluginCapabilityRiskTier(cap: String): String = when (cap) {
    "services.consume", "workspace.write", "deps.npm", "net.http", "llm.invoke", "hooks.prompt" -> "高危"
    "workspace.read", "ui.slot", "agent.driver", "bot.driver", "provider.translator", "secrets.local", "bridge.call" -> "中危"
    else -> "常规"
}

@Composable
internal fun PluginPermissionChoices(
    plugin: HostPluginInfo, selected: Set<String>, change: (Set<String>) -> Unit,
    review: HostPluginReview? = null, enabled: Boolean = true,
) {
    val declared = (plugin.requiredCapabilities + plugin.optionalCapabilities).distinct()
    for (cap in declared) {
        val base = cap in hostPluginBaseGrants
        val unsupported = cap in plugin.unsupportedCapabilities
        val required = cap in plugin.requiredCapabilities
        val fixed = base || required && review != null
        val label = when {
            base -> "基础权限"
            unsupported -> "当前环境不支持"
            review?.previousVersion != null && cap !in review.previousGrants ->
                if (required) "需新增授权" else "新增可选"
            required -> "必需"
            else -> "可选"
        }
        val risk = pluginCapabilityRiskTier(cap)
        val riskPrefix = if (risk == "常规") "" else "[$risk] "
        SettingsToggleRow(
            title = capabilityLabels[cap] ?: cap,
            subtitle = "$riskPrefix$label · $cap",
            checked = !unsupported && (fixed || cap in selected),
            enabled = enabled && !fixed && !unsupported,
            onCheckedChange = { want -> change(if (want) selected + cap else selected - cap) },
        )
    }
    if (declared.isEmpty()) PluginNote("未申请额外权限")
}

@Composable
internal fun PluginNote(text: String, warning: Boolean = false) {
    Text(text, style = SolTheme.typography.bodySmall, color = if (warning) G.warning else G.inkMuted)
}

@Composable
internal fun HostPluginImportSheet(
    app: GaliaisApplication,
    dismiss: () -> Unit,
    preview: suspend (String) -> HostPluginReview = app.extensions::reviewLocalHostPlugin,
    install: suspend (HostPluginReview, Set<String>) -> Unit = app.extensions::installReviewedPlugin,
    trust: suspend (HostPluginReview) -> HostPluginReview = app.extensions::trustLocalPlugin,
    host: (() -> PluginReviewHost)? = null,
) {
    val (current, gate) = pluginReviewSession(app, host)
    var raw by remember { mutableStateOf("") }
    var fileName by remember { mutableStateOf<String?>(null) }
    var review by remember { mutableStateOf<HostPluginReview?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val available = gate.available(current)
    LaunchedEffect(current) {
        if (!available || review?.generation?.let { it != current.generation } == true) {
            review = null
            selected = emptySet()
            if (failure.isNullOrEmpty()) failure = "插件环境已变化，请重新预检"
        }
    }
    fun execute(label: String, work: suspend () -> Unit) {
        if (busy != null || !gate.begin(current)) return
        busy = label
        failure = null
        scope.launch {
            try {
                gate.verify(current)
                work()
                withFrameNanos { }
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure = e.message?.take(600) ?: "操作失败，请重试" }
            finally {
                gate.finish()
                busy = null
            }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) execute("读取中") {
            val text = readPluginDocument(app, uri)
            gate.verify(current)
            raw = text
            fileName = uri.lastPathSegment?.substringAfterLast('/') ?: "插件文件"
        }
    }
    val checked = review?.takeIf { available && it.generation == current.generation }
    val idle = busy == null && available
    fun back() {
        if (busy != null) return
        if (checked == null) dismiss() else {
            review = null
            selected = emptySet()
            failure = null
        }
    }
    PluginTaskSheet(
        title = when {
            checked == null -> "导入插件"
            checked.needsTrust -> "核对来源"
            checked.downgrade -> "核对降级"
            checked.previousVersion == null -> "核对安装"
            else -> "核对更新"
        },
        subtitle = busy ?: checked?.manifest?.id ?: "选择文件或粘贴 JSON。预检不会运行插件。",
        busy = busy != null,
        back = ::back,
        error = failure.takeIf { available },
        footer = {
            SecondaryPillButton(if (checked == null) "取消" else "返回", enabled = busy == null, onClick = ::back)
            val action = when {
                checked == null -> "预检"
                checked.needsTrust -> "信任此来源"
                checked.downgrade -> "确认降级"
                checked.previousVersion == null -> "确认安装"
                else -> "确认更新"
            }
            PrimaryPillButton(busy ?: action, enabled = idle && raw.isNotBlank() && checked?.blockedReason.isNullOrBlank(),
                modifier = Modifier.weight(1f).testTag("plugin-import-submit"), onClick = {
                    if (checked == null) execute("预检中") {
                        val next = preview(raw)
                        gate.verify(current, next)
                        selected = next.initialSelection
                        review = next
                    } else if (checked.needsTrust) execute("验证中") {
                        gate.verify(current, checked)
                        val next = trust(checked)
                        gate.verify(current, next)
                        check(next.trusted && checked.fingerprint == next.fingerprint &&
                            checked.manifest.id == next.manifest.id && checked.manifest.version == next.manifest.version) {
                            "插件来源或版本已变化，请重新预检"
                        }
                        selected = selected.intersect(next.manifest.optionalCapabilities.toSet())
                        review = next
                    } else execute("安装中") {
                        gate.verify(current, checked)
                        install(checked, selected)
                        dismiss()
                    }
                })
        },
    ) {
        if (!available) PluginNote("运行环境已变化，请切回原环境。", true)
        if (checked == null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CompactActionButton("选择文件", enabled = idle, icon = GaliaisIcons.File,
                    onClick = { pick.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) })
                CompactActionButton("粘贴", enabled = idle, icon = GaliaisIcons.Copy, onClick = {
                    execute("读取中") {
                        val clip = app.getSystemService(ClipboardManager::class.java)?.primaryClip
                        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
                        require(text.isNotBlank()) { "剪贴板没有文本" }
                        raw = text
                        fileName = null
                    }
                })
            }
            if (fileName == null && raw.length <= 64 * 1024) {
                GaliaisTextField(raw, { raw = it; failure = null },
                    modifier = Modifier.fillMaxWidth().testTag("plugin-import-json"),
                    label = { Text("插件 JSON") }, minLines = 5, maxLines = 10, enabled = idle)
            } else {
                PluginNote("${fileName ?: "剪贴板"} · ${raw.length} 字符")
                CompactActionButton("清空", { raw = ""; fileName = null; failure = null }, enabled = idle)
            }
        } else {
            PluginReviewDetails(checked, selected, { selected = it }, idle)
        }
    }
}

@Composable
internal fun PluginReviewDetails(
    checked: HostPluginReview, selected: Set<String>, change: (Set<String>) -> Unit, idle: Boolean,
) {
    val plugin = checked.manifest
    Text(plugin.name, style = SolTheme.typography.titleMedium, color = G.ink)
    val version = checked.previousVersion?.let { "$it → ${plugin.version}" } ?: plugin.version
    PluginNote(listOf(version, plugin.author, "${checked.fileCount} 个文件").filter(String::isNotBlank).joinToString(" · "))
    if (plugin.description.isNotBlank()) PluginNote(plugin.description)
    if (checked.previousVersion != null) PluginNote("将替换当前插件，更新前自动保存源码快照。", true)
    if (!checked.enabled) PluginNote("更新后仍保持停用。")
    else if (checked.safeMode) PluginNote("安全模式下暂不运行。")
    PluginNote(when (plugin.executionTier) {
        "process-isolated" -> "受限进程 · 禁止直接访问文件、网络和系统命令。"
        "worker-isolated" -> "在独立线程运行。线程隔离不能限制系统权限，请核实来源。"
        else -> "与宿主在同一进程运行。仅安装来源可信的插件。"
    }, plugin.executionTier != "process-isolated")
    if (checked.downgrade) PluginNote("即将降级，请确认旧版本与现有数据兼容。", true)
    if (checked.replacesLocal) PluginNote("将替换本地版本及尚未发布的修改。", true)
    if (checked.fingerprint.isBlank()) PluginNote("未签名 · 无法验证发布者", true)
    else {
        PluginNote(if (checked.trusted) "已验证来源 · ${checked.sourceId}" else "签名有效，请从独立渠道核对发布者指纹。", !checked.trusted)
        androidx.compose.foundation.text.selection.SelectionContainer { PluginNote(checked.fingerprint) }
    }
    if (checked.dependencies.isNotEmpty()) SectionLabel("版本依赖")
    checked.dependencies.forEach { PluginNote(it) }
    if (plugin.allowedDomains.isNotEmpty()) {
        SectionLabel("声明的网络域名白名单")
        PluginNote(plugin.allowedDomains.joinToString("、"), warning = true)
    }
    val takeoverSlots = plugin.uiSlots.filter { it.slot.endsWith(".replace") || it.slot == "global.overlay" }
    if (takeoverSlots.isNotEmpty()) {
        SectionLabel("界面接管 / 悬浮窗声明")
        PluginNote("此插件声明了 ${takeoverSlots.joinToString("、") { it.slot }} 槽位，可能覆盖主界面或显示全局浮窗。", warning = true)
    }
    if (checked.connections.isNotEmpty()) SectionLabel("服务与事件")
    checked.connections.forEach { PluginNote(it) }
    if (checked.blockedReason.isNotBlank()) PluginNote(checked.blockedReason, true)
    checked.warnings.forEach { PluginNote(it, true) }
    SectionLabel("申请权限")
    PluginPermissionChoices(plugin, selected, change, checked, idle)
}


internal suspend fun readPluginDocument(app: GaliaisApplication, uri: android.net.Uri): String =
    withContext(Dispatchers.IO) {
        val out = ByteArrayOutputStream()
        checkNotNull(app.contentResolver.openInputStream(uri)) { "无法读取文件" }.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(out.size() + count <= 8 * 1024 * 1024) { "JSON 文件超过 8 MB" }
                out.write(buffer, 0, count)
            }
        }
        out.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }
