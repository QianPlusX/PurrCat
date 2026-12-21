package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolText
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.Role
import com.galiais.agent.ui.ds.SolChip
import com.galiais.agent.ui.ds.SolBadge
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolField
import com.galiais.agent.ui.ds.SolTextInput
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.SolSurface
import com.galiais.agent.ui.ds.SolCard
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.HostPluginSduiPayload
import com.galiais.agent.engine.HostPluginUiSlot
import com.galiais.agent.engine.HostPluginSnapshot
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.arr
import com.galiais.agent.engine.objects
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import org.json.JSONObject

internal val SAFE_RPC_METHOD_RE = Regex("^[a-zA-Z0-9._-]{1,64}$")
internal val SAFE_PLUGIN_SEG_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")

/** 全局原生插件全屏路由导航器（支持任意页面内按钮一键跳转 `plugin://<pluginId>/<surfaceId>`）。 */
val LocalPluginNavigator = compositionLocalOf<((pluginId: String, surfaceId: String) -> Unit)?> { null }

internal sealed interface SduiFormAction {
    data class Set(val key: String, val value: Any) : SduiFormAction
    object Reset : SduiFormAction
    data class Notify(val message: String) : SduiFormAction
    data class Copy(val text: String) : SduiFormAction
}

internal fun resolveSduiFormAction(action: JSONObject, form: Map<String, Any>): SduiFormAction {
    val type = action.optString("type")
    val text = action.optString("text")
    return when (type) {
        "set" -> {
            val key = action.optString("key")
            val value = action.opt("value")
            if (key.isNotBlank() && value != null) SduiFormAction.Set(key, value)
            else SduiFormAction.Notify("插件 set 动作缺少 key 或 value")
        }
        "reset" -> SduiFormAction.Reset
        "notify" -> SduiFormAction.Notify(interpolateSduiTemplate(action.optString("message").ifBlank { text }, form))
        "copy" -> SduiFormAction.Copy(interpolateSduiTemplate(text, form))
        else -> SduiFormAction.Notify("当前页面不支持插件动作「$type」")
    }
}

internal suspend fun applySduiFormAction(
    action: JSONObject,
    form: MutableMap<String, Any>,
    clipboard: Clipboard,
    notify: (String) -> Unit,
) {
    when (val result = resolveSduiFormAction(action, form)) {
        is SduiFormAction.Set -> form[result.key] = result.value
        SduiFormAction.Reset -> form.clear()
        is SduiFormAction.Notify -> if (result.message.isNotBlank()) notify(result.message)
        is SduiFormAction.Copy -> if (result.text.isNotBlank()) {
            clipboard.setClipEntry(ClipData.newPlainText("sdui", result.text).toClipEntry())
            notify("已复制到剪贴板")
        }
    }
}

internal fun parsePluginNavigateTarget(action: JSONObject, fallbackPluginId: String): Pair<String, String>? {
    val rawRoute = action.optString("route").trim()
    if (rawRoute.startsWith("plugin://", ignoreCase = true)) {
        val parts = rawRoute.substring(9).split("/", limit = 2)
        if (parts.size == 2 && SAFE_PLUGIN_SEG_RE.matches(parts[0]) && SAFE_PLUGIN_SEG_RE.matches(parts[1])) {
            return parts[0] to parts[1]
        }
    }
    val pid = action.optString("pluginId").trim().ifBlank { fallbackPluginId }
    val sid = action.optString("surfaceId").trim()
    return if (SAFE_PLUGIN_SEG_RE.matches(pid) && SAFE_PLUGIN_SEG_RE.matches(sid)) pid to sid else null
}

/** Refreshes keep the form. A change of owner discards the form and cancels its work. */
internal data class PluginSurfaceKey(
    val pluginId: String,
    val surfaceId: String,
    val cwd: String?,
    val slotId: String?,
    val slot: HostPluginUiSlot?,
    val generation: String,
    val mode: String,
    val grants: List<String>,
    val unavailable: String?,
) {
    fun canInvokeRpc(openedGeneration: String, openedCwd: String?): Boolean =
        unavailable == null && generation == openedGeneration && cwd == openedCwd && "rpc" in grants

    suspend fun invokeRpc(app: GaliaisApplication, method: String, params: JSONObject): JSONObject {
        require(SAFE_RPC_METHOD_RE.matches(method)) { "插件 RPC 方法名无效" }
        check("rpc" in grants) { "插件没有 RPC 权限" }
        return request(app) {
            app.hostOps.invokeHostPluginRpc(pluginId, method, params, generation)
        }
    }

    suspend fun <T> request(current: () -> PluginSurfaceKey, block: suspend () -> T): T {
        suspend fun checkCurrent() {
            currentCoroutineContext().ensureActive()
            if (unavailable != null || current() != this) throw CancellationException("插件页面已变化")
        }
        checkCurrent()
        return try {
            block().also { checkCurrent() }
        } catch (error: Exception) {
            checkCurrent()
            throw error
        }
    }

    suspend fun <T> request(app: GaliaisApplication, block: suspend () -> T) = request({
        app.extensions.hostPlugins.value.pluginSurfaceKey(app.runtime.snapshot.value, pluginId, surfaceId, cwd, slotId)
    }, block)
}

internal fun HostPluginSnapshot.pluginSurfaceKey(
    runtime: RuntimeSnapshot, pluginId: String, surfaceId: String, cwd: String?, slotId: String? = null,
): PluginSurfaceKey {
    val plugin = plugins.firstOrNull { it.id == pluginId }
    val slot = slotId?.let { id -> plugin?.uiSlots?.firstOrNull { it.id == id } }
    val unavailable = when {
        !runtime.ready -> "运行环境未就绪"
        safeMode -> "安全模式已暂停插件"
        generationId.isBlank() -> "正在等待插件加载"
        plugin == null -> "插件已移除"
        !plugin.enabled || plugin.status != "active" -> "插件未运行"
        slotId != null && slot == null -> "插件入口已移除"
        surfaceId.isNotBlank() && plugin.surfaces.none { it.id == surfaceId } -> "插件页面已移除"
        else -> null
    }
    return PluginSurfaceKey(pluginId, surfaceId, cwd, slotId, slot, generationId, runtime.mode,
        plugin?.grantedCapabilities.orEmpty(), unavailable)
}

@Composable
internal fun rememberPluginSurfaceKey(
    app: GaliaisApplication, pluginId: String, surfaceId: String, cwd: String?, slotId: String? = null,
): PluginSurfaceKey {
    val runtime by app.runtime.snapshot.collectAsState()
    val host by app.extensions.hostPlugins.collectAsState()
    return remember(runtime.ready, runtime.mode, host, pluginId, surfaceId, cwd, slotId) {
        host.pluginSurfaceKey(runtime, pluginId, surfaceId, cwd, slotId)
    }
}

internal fun sduiNodeKey(node: JSONObject, index: Int): String {
    val explicit = node.optString("id").trim()
    if (explicit.isNotEmpty()) return explicit
    val type = node.optString("type").trim().lowercase()
    return "$type:$index"
}

internal class PluginSurfaceState(val owner: PluginSurfaceKey) {
    val form = mutableStateMapOf<String, Any>()
    var payload by mutableStateOf<HostPluginSduiPayload?>(null)
    var loading by mutableStateOf(owner.unavailable == null)
    var error by mutableStateOf(owner.unavailable)
    var reload by mutableIntStateOf(0)
}

@Composable
internal fun rememberPluginSurface(
    app: GaliaisApplication, pluginId: String, surfaceId: String, cwd: String?, slotId: String? = null,
): PluginSurfaceState {
    val owner = rememberPluginSurfaceKey(app, pluginId, surfaceId, cwd, slotId)
    val state = remember(owner) { PluginSurfaceState(owner) }
    val pageVisible = LocalPageAnimationsActive.current
    val lifecycleOwner = LocalLifecycleOwner.current

    suspend fun fetchSurface(silent: Boolean): HostPluginSduiPayload? {
        val params = if (silent) JSONObject().put("silent", true) else JSONObject()
        return owner.request(app) {
            when {
                surfaceId.isNotBlank() -> app.extensions.renderHostPluginSurface(pluginId, surfaceId, cwd, params)
                owner.slot?.hasRender == true -> app.extensions.renderHostPluginSlot(pluginId, owner.slot.id, cwd, params)
                else -> null
            }
        }
    }

    LaunchedEffect(owner, state.reload) {
        if (owner.unavailable != null) return@LaunchedEffect
        val isInitialOrManual = state.payload == null || state.reload > 0
        if (isInitialOrManual) state.loading = true
        state.error = null
        try {
            val next = fetchSurface(silent = false)
            if (next != null && !next.hasSameContentAs(state.payload)) {
                state.payload = next
            } else if (next == null) {
                state.payload = null
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            state.error = e.message ?: "插件页面加载失败"
        } finally {
            state.loading = false
        }
    }

    // 服务端主动推送失效刷新（ctx.ui.invalidateSurface）：零闪烁静默拉取最新状态
    LaunchedEffect(owner, pageVisible) {
        if (owner.unavailable != null || !pageVisible) return@LaunchedEffect
        app.extensions.surfaceInvalidations.collect { ev ->
            if (ev.pluginId == owner.pluginId && (ev.surfaceId.isBlank() || ev.surfaceId == owner.surfaceId || ev.surfaceId == owner.slot?.id)) {
                if (!state.loading) {
                    runCatching {
                        val next = fetchSurface(silent = true)
                        if (next != null) {
                            state.error = null
                            if (!next.hasSameContentAs(state.payload)) state.payload = next
                        }
                    }
                }
            }
        }
    }

    // 静默增量实时数据轮询：仅当页面处于前台可见且插件声明 refreshIntervalMs >= 1000ms 时触发，
    // 全程不切 loading、不闪顶部进度条、不重置滚动与 Tab 状态，数据未变时零重组。
    val refreshIntervalMs = state.payload?.refreshIntervalMs ?: 0
    LaunchedEffect(owner, refreshIntervalMs, pageVisible) {
        if (owner.unavailable != null || refreshIntervalMs < 1_000 || !pageVisible) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(refreshIntervalMs.toLong())
                if (state.loading) continue
                try {
                    val next = fetchSurface(silent = true)
                    if (next != null) {
                        state.error = null
                        if (!next.hasSameContentAs(state.payload)) {
                            state.payload = next
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // 后台静默轮询偶发超时/抖动时保留当前已渲染数据，避免整页闪红报错
                }
            }
        }
    }
    return state
}

@Composable
internal fun pluginActionHandler(
    app: GaliaisApplication,
    owner: PluginSurfaceKey,
    form: MutableMap<String, Any>,
    refresh: () -> Unit,
    onOpenSurface: (String, String) -> Unit,
    onOpenPanel: (String, ChatArtifact) -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
    onDismiss: () -> Unit = {},
    sessionId: String? = null,
): (JSONObject) -> Unit {
    val scope = key(owner, sessionId) { rememberCoroutineScope() }
    val clipboard = LocalClipboard.current
    val navigate = LocalPluginNavigator.current
    val pluginId = owner.pluginId
    fun inject(text: String) {
        if (text.isBlank()) return
        if (onInjectPrompt == null) app.conversations.notify("请在聊天页使用此操作")
        else {
            onInjectPrompt(text)
            onDismiss()
        }
    }
    return remember(owner, sessionId, form, refresh, onOpenSurface, onOpenPanel, onInjectPrompt, onDismiss, navigate) {
        { action ->
            scope.launch {
                try {
                    owner.request(app) {
                        when (action.optString("type")) {
                            "refresh" -> refresh()
                            "rpc" -> {
                                val method = action.optString("method").trim()
                                val params = JSONObject(action.optJSONObject("params")?.toString() ?: "{}")
                                form.forEach { (k, v) -> if (!params.has(k)) params.put(k, v) }
                                val res = owner.invokeRpc(app, method, params)
                                val message = res.optString("notice").ifBlank { res.optString("message") }
                                if (message.isNotBlank()) app.conversations.notify(message)
                                refresh()
                            }
                            "command" -> {
                                val cmd = action.optString("command").trim()
                                require(cmd.isNotBlank()) { "缺少插件命令" }
                                val res = owner.request(app) {
                                    app.extensions.runHostPluginCommand(pluginId, cmd, action.optString("args"), owner.cwd, sessionId)
                                }
                                when {
                                    res.kind == "prompt" -> inject(res.prompt)
                                    res.kind == "artifact" && res.content.isNotBlank() -> {
                                        val kind = ArtifactKind.fromMimeOrLang(res.artifactKind, res.artifactKind)
                                        onOpenPanel(pluginId, ChatArtifact("hostcmd:$pluginId:$cmd", "hostcmd-$pluginId-$cmd",
                                            res.title.ifBlank { "/$cmd" }, kind, kind.extension, res.content))
                                    }
                                    else -> app.conversations.notify(res.message.ifBlank { "/$cmd 已执行" })
                                }
                                refresh()
                            }
                            "panel" -> {
                                val id = action.optString("panelId").trim()
                                require(id.isNotBlank()) { "缺少插件面板" }
                                val panel = owner.request(app) { app.extensions.renderHostPluginPanel(pluginId, id, owner.cwd) }
                                onOpenPanel(pluginId, panel)
                            }
                            "surface", "navigate" -> {
                                val route = action.optString("type") == "navigate"
                                val target = if (route) parsePluginNavigateTarget(action, pluginId)
                                    else action.optString("surfaceId").trim().takeIf(String::isNotBlank)?.let { pluginId to it }
                                requireNotNull(target) { "插件页面地址无效" }
                                if (navigate != null && (route || action.optBoolean("fullScreen", false))) {
                                    onDismiss()
                                    navigate(target.first, target.second)
                                } else onOpenSurface(target.first, target.second)
                            }
                            "prompt" -> inject(interpolateSduiTemplate(action.optString("text"), form))
                            "submit" -> {
                                val prefix = interpolateSduiTemplate(action.optString("prefix").ifBlank { "表单内容" }, form)
                                inject(prefix + "\n" + form.entries.joinToString("\n") { (k, v) -> "- $k: $v" })
                            }
                            else -> applySduiFormAction(action, form, clipboard, app.conversations::notify)
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    app.conversations.notify(e.message ?: "插件操作失败")
                }
            }
        }
    }
}

internal fun HostPluginUiSlot.launchAction(fullScreen: Boolean = false): JSONObject? = when {
    !surfaceId.isNullOrBlank() -> JSONObject().put("type", "surface").put("surfaceId", surfaceId).put("fullScreen", fullScreen)
    !panelId.isNullOrBlank() -> JSONObject().put("type", "panel").put("panelId", panelId)
    !command.isNullOrBlank() -> JSONObject().put("type", "command").put("command", command)
    else -> null
}

@Composable
internal fun rememberPluginCards(
    app: GaliaisApplication, slots: List<HostPluginUiSlot>, cwd: String?, refresh: Int,
): List<Triple<String, String, HostPluginSduiPayload>> {
    if (slots.isEmpty()) return emptyList()
    val runtime by app.runtime.snapshot.collectAsState()
    val host by app.extensions.hostPlugins.collectAsState()
    val pageVisible = LocalPageAnimationsActive.current
    val lifecycleOwner = LocalLifecycleOwner.current
    if (!runtime.ready || host.safeMode) return emptyList()
    val owners = remember(slots, host, runtime.mode, cwd) {
        slots.filter { it.hasRender }.map { host.pluginSurfaceKey(runtime, it.pluginId, "", cwd, it.id) }
            .filter { it.unavailable == null }
    }
    val limit = remember { Semaphore(3) }
    val cards = mutableListOf<Triple<String, String, HostPluginSduiPayload>>()
    for (owner in owners) key(owner) {
        var payload by remember { mutableStateOf<HostPluginSduiPayload?>(null) }
        val slot = checkNotNull(owner.slot)
        suspend fun fetchCard(): HostPluginSduiPayload? = try {
            limit.withPermit {
                owner.request(app) { app.extensions.renderHostPluginSlot(owner.pluginId, slot.id, cwd) }
            }.takeIf { !it.hidden && it.nodes.isNotEmpty() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        LaunchedEffect(refresh) {
            val next = fetchCard()
            if (next == null || !next.hasSameContentAs(payload)) payload = next
        }
        LaunchedEffect(owner, pageVisible) {
            if (!pageVisible) return@LaunchedEffect
            app.extensions.surfaceInvalidations.collect { ev ->
                if (ev.pluginId == owner.pluginId && (ev.surfaceId.isBlank() || ev.surfaceId == slot.id)) {
                    val next = fetchCard()
                    if (next == null || !next.hasSameContentAs(payload)) payload = next
                }
            }
        }
        val cardRefreshMs = payload?.refreshIntervalMs ?: 0
        LaunchedEffect(owner, cardRefreshMs, pageVisible) {
            if (cardRefreshMs < 1_000 || !pageVisible) return@LaunchedEffect
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(cardRefreshMs.toLong())
                    val next = fetchCard()
                    if (next != null && !next.hasSameContentAs(payload)) payload = next
                }
            }
        }
        payload?.let { cards += Triple(owner.pluginId, slot.id, it) }
    }
    return cards
}

/**
 * Galiais 声明式原生 Jetpack Compose SDUI 渲染器：
 * 直接将插件通过 `ctx.ui.registerSurface / registerSlot` 返回的安全 JSON AST 渲染为原生 Compose 界面，
 * 零 WebView 开销、完全跟随宿主配色与圆角规范，并支持 RPC/命令/面板/页面/剪贴板双向交互。
 */
@Composable
@UiComposable
fun PluginSduiSheet(
    app: GaliaisApplication,
    pluginId: String,
    surfaceId: String,
    cwd: String?,
    onOpenPanel: (pluginId: String, artifact: ChatArtifact) -> Unit = { _, _ -> },
    onOpenSurface: (pluginId: String, surfaceId: String) -> Unit = { _, _ -> },
    onInjectPrompt: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val state = rememberPluginSurface(app, pluginId, surfaceId, cwd)
    val payload = state.payload
    val error = state.error
    val loading = state.loading
    val dispatch = pluginActionHandler(
        app, state.owner, state.form, { state.reload++ }, onOpenSurface, onOpenPanel, onInjectPrompt, onDismiss,
    )
    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            payload?.title?.ifBlank { surfaceId } ?: surfaceId,
                            style = SolTheme.typography.titleLarge,
                            color = G.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TagPill("原生 SDUI", fg = G.accent, bg = G.accentContainer)
                    }
                    payload?.subtitle?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = { state.reload++ }, enabled = !loading && state.owner.unavailable == null, modifier = Modifier.size(38.dp)) {
                    SolIcon(GaliaisIcons.Refresh, contentDescription = "刷新", tint = if (loading) G.inkSubtle else G.inkMuted, modifier = Modifier.size(18.dp))
                }
            }
            when {
                loading && payload == null -> Text("正在渲染原生插件页面…", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
                error != null && payload == null -> Text(error, style = SolTheme.typography.bodySmall, color = G.danger)
                else -> {
                    if (error != null) Text(error, style = SolTheme.typography.bodySmall, color = G.danger)
                    payload?.nodes?.forEachIndexed { idx, node ->
                        key(sduiNodeKey(node, idx)) {
                            PluginSduiNode(node = node, formState = state.form, onAction = dispatch)
                        }
                    }
                }
            }
        }
    }
}

/** 直接渲染已预加载好的首页插件 SDUI 卡片（不占位、支持全量交互动作；embedded=true 时不套外层 CrispCard）。 */
@Composable
@UiComposable
fun PluginSduiBannerCard(
    app: GaliaisApplication,
    pluginId: String,
    slotId: String,
    payload: HostPluginSduiPayload,
    cwd: String?,
    onOpenSurface: (pluginId: String, surfaceId: String) -> Unit,
    onOpenPanel: (pluginId: String, artifact: ChatArtifact) -> Unit,
    onRefresh: () -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
    embedded: Boolean = false,
) {
    if (payload.hidden || payload.nodes.isEmpty()) return
    val owner = rememberPluginSurfaceKey(app, pluginId, "", cwd, slotId)
    if (owner.unavailable != null) return
    val form = remember(owner) { mutableStateMapOf<String, Any>() }
    val dispatch = pluginActionHandler(app, owner, form, onRefresh, onOpenSurface, onOpenPanel, onInjectPrompt)

    val innerContent: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (payload.title.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(payload.title, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    TagPill("插件", fg = G.accent, bg = G.accentContainer)
                }
            }
            payload.nodes.forEachIndexed { idx, node ->
                key(sduiNodeKey(node, idx)) {
                    PluginSduiNode(node = node, formState = form, onAction = dispatch)
                }
            }
        }
    }
    if (embedded) innerContent() else CrispCard(padding = PaddingValues(13.dp)) { innerContent() }
}

/** 通用工具栏/顶栏/快捷条插件槽位：无插件注册时零渲染、零占位。 */
@Composable
fun PluginSlotActionBar(
    app: GaliaisApplication,
    slotName: String,
    cwd: String?,
    sessionId: String? = null,
    scrollable: Boolean = false,
    darkStyle: Boolean = false,
    modifier: Modifier = Modifier,
    onOpenSurface: (pluginId: String, surfaceId: String) -> Unit,
    onOpenPanel: (pluginId: String, artifact: ChatArtifact) -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val slots = remember(hostPlugins, slotName) { app.extensions.activePluginUiSlots(slotName) }
    if (!runtime.ready || slots.isEmpty()) return
    val rowMod = if (scrollable) modifier.horizontalScroll(rememberScrollState()) else modifier
    Row(
        modifier = rowMod,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        slots.take(6).forEach { slot ->
            val owner = hostPlugins.pluginSurfaceKey(runtime, slot.pluginId, "", cwd, slot.id)
            if (owner.unavailable != null) return@forEach
            key(slot.pluginId, slot.id) {
                val dispatch = pluginActionHandler(
                    app, owner, remember(owner) { mutableStateMapOf() }, {}, onOpenSurface, onOpenPanel,
                    onInjectPrompt = onInjectPrompt, sessionId = sessionId,
                )
                val pillText = slot.badge.takeIf { it.isNotBlank() } ?: slot.label
                TagPill(
                    text = pillText,
                    fg = if (darkStyle) DarkOverlayTokens.accent else G.accent,
                    bg = if (darkStyle) DarkOverlayTokens.chrome else G.accentContainer,
                    border = if (darkStyle) DarkOverlayTokens.trackInactive else null,
                    onClick = {
                        slot.launchAction()?.let(dispatch) ?: app.conversations.notify("插件入口未绑定操作")
                    },
                )
            }
        }
    }
}

/** 通用卡片/横幅/区块插件槽位：预加载后仅对非隐藏且非空卡片渲染，无插件时完全不占位。 */
@Composable
fun PluginSlotBannerColumn(
    app: GaliaisApplication,
    slotName: String,
    cwd: String?,
    modifier: Modifier = Modifier,
    onOpenSurface: (pluginId: String, surfaceId: String) -> Unit,
    onOpenPanel: (pluginId: String, artifact: ChatArtifact) -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
) {
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val slots = remember(hostPlugins, slotName) { app.extensions.activePluginUiSlots(slotName) }
    var refreshSeq by remember(slotName) { mutableIntStateOf(0) }
    val visibleCards = rememberPluginCards(app, slots, cwd, refreshSeq)

    if (visibleCards.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
        visibleCards.forEach { (pid, sid, payload) ->
            key(pid, sid) {
                PluginSduiBannerCard(
                    app = app,
                    pluginId = pid,
                    slotId = sid,
                    payload = payload,
                    cwd = cwd,
                    onOpenSurface = onOpenSurface,
                    onOpenPanel = onOpenPanel,
                    onRefresh = { refreshSeq += 1 },
                    onInjectPrompt = onInjectPrompt,
                )
            }
        }
    }
}

/** 通用浮层宿主：统一承接任意页面触发的插件原生 SDUI 弹层与产物面板，减少样板代码。 */
@Composable
fun PluginSlotOverlayHost(
    app: GaliaisApplication,
    cwd: String?,
    openingSurface: Pair<String, String>?,
    openingPanel: Pair<String, ChatArtifact>?,
    onOpenSurface: (Pair<String, String>?) -> Unit,
    onOpenPanel: (Pair<String, ChatArtifact>?) -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
) {
    openingSurface?.let { (pid, sid) ->
        PluginSduiSheet(
            app = app,
            pluginId = pid,
            surfaceId = sid,
            cwd = cwd,
            onOpenPanel = { panelPid, art ->
                onOpenSurface(null)
                onOpenPanel(panelPid to art)
            },
            onOpenSurface = { nextPid, nextSid -> onOpenSurface(nextPid to nextSid) },
            onInjectPrompt = onInjectPrompt,
            onDismiss = { onOpenSurface(null) },
        )
    }
    openingPanel?.let { (pid, art) ->
        val owner = rememberPluginSurfaceKey(app, pid, "", cwd)
        val openedBy = remember(openingPanel) { owner }
        if (owner.unavailable != null || owner != openedBy) {
            LaunchedEffect(owner) { onOpenPanel(null) }
            return@let
        }
        ArtifactStudioSheet(
            app = app,
            artifacts = listOf(art),
            initialArtifactId = art.id,
            cwd = cwd,
            pluginId = pid,
            onDismiss = { onOpenPanel(null) },
        )
    }
}

/** `nav.tab` 动态底部导航独立整页：在应用主导航栏中整页渲染插件原生 SDUI 或快捷面板入口。 */
@Composable
@UiComposable
fun PluginFullTabScreen(
    app: GaliaisApplication,
    slot: HostPluginUiSlot,
    cwd: String?,
    modifier: Modifier = Modifier,
    showTopBar: Boolean = true,
) {
    val state = rememberPluginSurface(app, slot.pluginId, slot.surfaceId.orEmpty(), cwd, slot.id)
    val payload = state.payload
    val error = state.error
    val loading = state.loading
    var openingSurface by remember(state.owner) { mutableStateOf<Pair<String, String>?>(null) }
    var openingPanel by remember(state.owner) { mutableStateOf<Pair<String, ChatArtifact>?>(null) }
    val dispatch = pluginActionHandler(
        app, state.owner, state.form, { state.reload++ },
        onOpenSurface = { pid, sid -> openingSurface = pid to sid },
        onOpenPanel = { pid, panel -> openingPanel = pid to panel },
    )

    val bottomChrome = LocalBottomChromeInset.current
    Column(modifier.fillMaxSize()) {
        if (showTopBar) {
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            payload?.title?.ifBlank { slot.label } ?: slot.label,
                            style = SolTheme.typography.titleLarge,
                            color = G.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TagPill("插件", fg = G.accent, bg = G.accentContainer)
                    }
                    val sub = payload?.subtitle?.ifBlank { slot.description } ?: slot.description
                    if (sub.isNotBlank()) {
                        Text(sub, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = { state.reload++ }, enabled = !loading && state.owner.unavailable == null, modifier = Modifier.size(38.dp)) {
                    SolIcon(GaliaisIcons.Refresh, contentDescription = "刷新插件页", tint = if (loading) G.inkSubtle else G.inkMuted, modifier = Modifier.size(19.dp))
                }
            }
        }
        HeaderProgressSlot(loading)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when {
                error != null && payload == null -> Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.dangerTint) {
                    Text(error, style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.padding(12.dp))
                }
                payload != null && payload.nodes.isNotEmpty() -> {
                    if (error != null) {
                        Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.dangerTint) {
                            Text(error, style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.padding(10.dp))
                        }
                    }
                    payload.nodes.forEachIndexed { idx, node ->
                        key(sduiNodeKey(node, idx)) {
                            PluginSduiNode(node = node, formState = state.form, onAction = dispatch)
                        }
                    }
                }
                !slot.panelId.isNullOrBlank() -> CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(slot.label, style = SolTheme.typography.titleSmall, color = G.ink)
                        if (slot.description.isNotBlank()) Text(slot.description, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                        PrimaryPillButton("打开完整面板", onClick = {
                            dispatch(JSONObject().put("type", "panel").put("panelId", slot.panelId))
                        })
                    }
                }
                !loading -> Text("该插件暂未输出可展示节点。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            Spacer(Modifier.height(bottomChrome + 16.dp))
        }
    }

    PluginSlotOverlayHost(
        app = app,
        cwd = cwd,
        openingSurface = openingSurface,
        openingPanel = openingPanel,
        onOpenSurface = { openingSurface = it },
        onOpenPanel = { openingPanel = it },
    )
}

@Composable
private fun sduiToneColors(tone: String): Pair<Color, Color> = when (tone.lowercase()) {
    "accent" -> G.accent to G.accentContainer
    "success" -> G.success to G.successTint
    "warning" -> G.warning to G.warningTint
    "danger" -> G.danger to G.dangerTint
    "muted" -> G.inkMuted to G.surfaceSubtle
    else -> G.ink to G.surfaceSubtle
}

private val LocalSduiDepth = compositionLocalOf { 0 }

@Composable
@UiComposable
internal fun PluginSduiNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier = Modifier,
) {
    val depth = LocalSduiDepth.current
    if (depth >= 24) {
        SolBadge("内容嵌套过深", modifier = modifier, tone = SolTone.Warning)
        return
    }
    CompositionLocalProvider(LocalSduiDepth provides depth + 1) {
        RenderSduiNode(node, formState, onAction, modifier)
    }
}

@Composable
@UiComposable
private fun RenderSduiNode(node: JSONObject, formState: MutableMap<String, Any>, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val enabled = node.optBoolean("enabled", true) && !node.optBoolean("disabled")
    when (val type = node.optString("type").trim().lowercase()) {
        "container" -> SolSurface(
            modifier = modifier.fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalSpacing = SolSpacing.Sm,
        ) {
            node.arr("children").objects().forEachIndexed { idx, child ->
                key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
            }
        }
        "field", "form_item" -> SolField(
            label = node.optString("label", node.optString("title")), required = node.optBoolean("required"),
            helperText = node.optString("helperText"), errorText = node.optString("errorText"), modifier = modifier,
        ) {
            node.arr("children").objects().forEachIndexed { idx, child ->
                key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
            }
        }
        "column", "section" -> Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            node.optString("title").takeIf { it.isNotBlank() }?.let { SectionLabel(it) }
            node.arr("children").objects().forEachIndexed { idx, child ->
                key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
            }
        }
        "row", "actions" -> {
            val kids = node.arr("children").objects()
            val equalWeight = kids.isNotEmpty() && kids.all { it.optString("type") == "metric" }
            val autoWeight = kids.size in 2..3 && kids.all { it.optString("type") in setOf("metric", "card", "column", "section", "text", "progress") }
            val hasButtonsOrBadges = type == "actions" || kids.any { it.optString("type") in setOf("button", "action", "badge", "tag") }
            if (hasButtonsOrBadges || (!autoWeight && !equalWeight)) {
                FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    kids.forEachIndexed { idx, child ->
                        key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
                    }
                }
            } else {
                Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    kids.forEachIndexed { idx, child ->
                        key(sduiNodeKey(child, idx)) {
                            PluginSduiNode(child, formState, onAction, modifier = if (equalWeight || autoWeight) Modifier.weight(1f) else Modifier)
                        }
                    }
                }
            }
        }
        "flow" -> FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            node.arr("children").objects().forEachIndexed { idx, child ->
                key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
            }
        }
        "card" -> SolCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                node.optString("title").takeIf { it.isNotBlank() }?.let {
                    Text(it, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                }
                node.arr("children").objects().forEachIndexed { idx, child ->
                    key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
                }
            }
        }
        "divider" -> Hairline()
        "spacer" -> Spacer(Modifier.height(node.optInt("height", 8).coerceIn(2, 32).dp))
        "text" -> {
            val (fg, _) = sduiToneColors(node.optString("tone"))
            val role = when (node.optString("style")) {
                "title" -> SolTextRole.Heading
                "subtitle" -> SolTextRole.Subtitle
                "caption" -> SolTextRole.Caption
                "mono" -> SolTextRole.Code
                else -> SolTextRole.Body
            }
            SolText(interpolateSduiTemplate(node.optString("text"), formState), role, modifier, color = fg)
        }
        "badge", "tag" -> {
            val tone = parseSduiTone(node.optString("tone", "muted"))
            val text = interpolateSduiTemplate(node.optString("text"), formState)
            val action = node.optJSONObject("action")
            if (action == null) SolBadge(text, modifier, tone, tabularNumbers = true)
            else SolChip(text, { onAction(action) }, modifier = modifier, enabled = enabled, tone = tone)
        }
        "metric" -> {
            val (fg, _) = sduiToneColors(node.optString("tone", "accent"))
            val metricVal = interpolateSduiTemplate(node.optString("value", "0"), formState)
            val metricLabel = interpolateSduiTemplate(node.optString("label"), formState)
            val metricDelta = interpolateSduiTemplate(node.optString("delta"), formState)
            Surface(modifier = modifier, shape = D.shape(12.dp), color = G.surfaceSubtle, border = BorderStroke(D.borderWidth, G.border)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(metricVal, style = SolTheme.typography.titleLarge, color = fg, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(metricLabel, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    metricDelta.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = SolTextRole.CodeCaption.style(), color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        "progress" -> {
            val (fg, _) = sduiToneColors(node.optString("tone", "accent"))
            val frac = node.optDouble("value").takeIf(Double::isFinite)?.coerceIn(0.0, 1.0)?.toFloat()
            Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(node.optString("label"), style = SolTheme.typography.labelSmall, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(frac?.let { "${(it * 100).toInt()}%" } ?: "未知", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                }
                SolLinearProgress(
                    progress = frac,
                    modifier = Modifier.fillMaxWidth(),
                    color = fg,
                    trackColor = G.surfaceSubtle,
                    height = 6.dp,
                    shape = D.chipShape,
                )
            }
        }
        "kv" -> {
            val kvItems = node.optJSONArray("items")
            if (kvItems != null && kvItems.length() > 0) {
                Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (idx in 0 until kvItems.length().coerceAtMost(32)) {
                        val item = kvItems.optJSONObject(idx) ?: continue
                        val k = interpolateSduiTemplate(item.optString("key").ifBlank { item.optString("label") }, formState)
                        val v = interpolateSduiTemplate(item.optString("value"), formState)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(k, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.45f))
                            Text(v, style = SolTextRole.Code.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(0.55f))
                        }
                    }
                }
            } else {
                Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(interpolateSduiTemplate(node.optString("key"), formState), style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.45f))
                    Text(interpolateSduiTemplate(node.optString("value"), formState), style = SolTextRole.Code.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(0.55f))
                }
            }
        }
        "code" -> Surface(
            modifier = modifier.fillMaxWidth(),
            shape = D.codeShape,
            color = G.codeBg,
            border = BorderStroke(D.borderWidth, G.codeBorder),
        ) {
            SelectionContainer {
                CodeContent(AnnotatedString(node.optString("text"), SpanStyle(color = G.codeInk)), baseSize = 11.5f, contentPadding = 10.dp)
            }
        }
        "list" -> {
            val entries = node.arr("items").objects()
            var expandedAll by remember(node.optString("id"), entries.size) { mutableStateOf(false) }
            val visible = if (expandedAll || entries.size <= 30) entries else entries.take(30)
            Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                visible.forEachIndexed { index, item ->
                    key("$index:${item.optString("id")}") {
                        val act = item.optJSONObject("action")
                        Row(
                            modifier = Modifier.fillMaxWidth().clip(D.shape(8.dp))
                                .then(if (act != null) Modifier.clickable(role = Role.Button) { onAction(act) } else Modifier)
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(interpolateSduiTemplate(item.optString("title"), formState), style = SolTheme.typography.bodyMedium, color = G.ink)
                                item.optString("subtitle").takeIf { it.isNotBlank() }?.let {
                                    Text(interpolateSduiTemplate(it, formState), style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                }
                            }
                            item.optString("badge").takeIf { it.isNotBlank() }?.let {
                                TagPill(interpolateSduiTemplate(it, formState), fg = G.inkMuted, bg = G.surfaceSubtle)
                            }
                        }
                    }
                }
                if (!expandedAll && entries.size > 30) {
                    CompactActionButton(text = "展开其余 ${entries.size - 30} 项", tonal = true, onClick = { expandedAll = true })
                }
            }
        }
        "button", "action" -> {
            val style = node.optString("style")
            val action = node.optJSONObject("action")
            SolButton(
                text = interpolateSduiTemplate(node.optString("label", node.optString("text", "执行")), formState),
                onClick = { action?.let(onAction) }, modifier = modifier,
                variant = when (style) {
                    "primary", "solid" -> SolButtonVariant.Solid
                    "ghost" -> SolButtonVariant.Ghost
                    "tonal" -> SolButtonVariant.Tonal
                    else -> SolButtonVariant.Outline
                },
                tone = when (style) {
                    "danger" -> SolTone.Danger
                    "primary", "solid" -> SolTone.Accent
                    else -> parseSduiTone(node.optString("tone", "neutral"))
                },
                enabled = enabled && action != null, loading = node.optBoolean("loading"),
            )
        }
        "toggle", "switch" -> {
            val key = node.optString("key", node.optString("label"))
            val checked = (formState[key] as? Boolean) ?: node.optBoolean("value", false)
            SettingsToggleRow(
                title = node.optString("label", key),
                subtitle = node.optString("subtitle"),
                checked = checked,
                enabled = enabled,
                onCheckedChange = { want ->
                    formState[key] = want
                    node.optJSONObject("action")?.let(onAction)
                },
            )
        }
        "input", "textarea" -> {
            val key = node.optString("key", "input")
            val label = node.optString("label", key)
            val error = node.optString("errorText")
            SolField(label, modifier, required = node.optBoolean("required"), errorText = error, helperText = node.optString("helperText")) {
                SolTextInput(
                    value = (formState[key] as? String) ?: node.optString("value"),
                    onValueChange = { formState[key] = it },
                    placeholder = node.optString("placeholder"), accessibilityLabel = label,
                    singleLine = type != "textarea" && !node.optBoolean("multiline"),
                    enabled = enabled, isError = error.isNotBlank(), clearable = node.optBoolean("clearable"),
                )
            }
        }
        else -> {
            if (!SduiExtendedNode(node = node, formState = formState, onAction = onAction, modifier = modifier)) {
                SolBadge("不支持的组件 · ${type.take(32).ifBlank { "未指定类型" }}", modifier = modifier, tone = SolTone.Warning)
            }
        }
    }
}
