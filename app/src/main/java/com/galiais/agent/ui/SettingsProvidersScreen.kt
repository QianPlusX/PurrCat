package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.shape.CircleShape

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.engine.AgentAuthState
import com.galiais.agent.engine.ClaudeAgentSummary
import com.galiais.agent.engine.CliAuthStatus
import com.galiais.agent.engine.CodexAccountSessionItem
import com.galiais.agent.engine.CodexHookSummary
import com.galiais.agent.engine.CodexPluginSummary
import com.galiais.agent.engine.BUILTIN_PROTOCOL_CATALOG
import com.galiais.agent.engine.CustomProtocolSpec
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.deleteCustomProtocol
import com.galiais.agent.engine.parseCustomProtocolsFromBundleJson
import com.galiais.agent.engine.saveCustomProtocol
import com.galiais.agent.engine.sanitizeCustomProtocolSlug
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ExperimentalFeatureItem
import com.galiais.agent.engine.McpServerSummary
import com.galiais.agent.engine.ModelCapability
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.ParsedProviderDraft
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderBalanceSnapshot
import com.galiais.agent.engine.ProviderHealthSnapshot
import com.galiais.agent.engine.RateLimitSummary
import com.galiais.agent.engine.RoutingGroup
import com.galiais.agent.engine.RoutingTarget
import com.galiais.agent.engine.SkillSummary
import com.galiais.agent.engine.WEB_SEARCH_APIS
import com.galiais.agent.engine.buildProviderShareUri
import com.galiais.agent.engine.exportProvidersBundleJson
import com.galiais.agent.engine.newProviderId
import com.galiais.agent.engine.parseModelCatalogCapabilities
import com.galiais.agent.engine.parsePastedProvider
import com.galiais.agent.engine.parseProvidersBundleJson
import com.galiais.agent.engine.cleanStr
import com.galiais.agent.engine.str
import com.galiais.agent.engine.reasoningEfforts
import com.galiais.agent.engine.selectedModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch


internal data class ProviderTestResult(val ok: Boolean, val latencyMs: Int?, val message: String)

/** 服务商中心（支持多协议端点、密钥池故障转移与跨服务商路由组）。 */
@Composable
fun ProvidersSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val activePluginProtocols = remember(hostPlugins) {
        if (hostPlugins.safeMode) emptySet()
        else hostPlugins.translators.map { "plugin:${it.id.lowercase()}" }.toSet()
    }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    var activeTab by rememberSaveable { mutableStateOf("providers") } // "providers" | "groups" | "protocols"
    var editingProvider by remember { mutableStateOf<CustomProvider?>(null) }
    var addingProvider by remember { mutableStateOf(false) }
    var pendingImportDraft by remember { mutableStateOf<ParsedProviderDraft?>(null) }
    var deletingProvider by remember { mutableStateOf<CustomProvider?>(null) }
    var editingGroup by remember { mutableStateOf<RoutingGroup?>(null) }
    var addingGroup by remember { mutableStateOf(false) }
    var deletingGroup by remember { mutableStateOf<RoutingGroup?>(null) }
    var editingProtocol by remember { mutableStateOf<CustomProtocolSpec?>(null) }
    var addingProtocol by remember { mutableStateOf(false) }
    var deletingProtocol by remember { mutableStateOf<CustomProtocolSpec?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importJsonText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf<String?>(null) }
    var fetchedPicker by remember { mutableStateOf<Triple<CustomProvider, List<String>, Map<String, ModelCapability>>?>(null) }
    val testStatus = remember { mutableStateMapOf<String, ProviderTestResult>() }
    val busyActions = remember { mutableStateMapOf<String, String>() }
    val healthMap = remember { mutableStateMapOf<String, ProviderHealthSnapshot>() }
    val balanceMap = remember { mutableStateMapOf<String, ProviderBalanceSnapshot>() }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val incomingDeepLinkDraft by app.conversations.pendingProviderImport.collectAsState()

    LaunchedEffect(incomingDeepLinkDraft) {
        val draft = incomingDeepLinkDraft ?: return@LaunchedEffect
        app.conversations.consumePendingProviderImport(draft)
        activeTab = "providers"
        editingProvider = null
        pendingImportDraft = draft
        addingProvider = true
    }

    fun refreshHealth() {
        if (!runtime.ready) {
            healthMap.clear()
            return
        }
        scope.launch {
            val latest = runCatching { app.conversations.fetchProviderHealth() }.getOrDefault(emptyMap())
            healthMap.clear()
            healthMap.putAll(latest)
        }
    }

    LaunchedEffect(runtime.ready, settings.providers, settings.routingGroups) {
        if (!runtime.ready) {
            healthMap.clear()
            balanceMap.clear()
        } else {
            val latest = runCatching { app.conversations.fetchProviderHealth() }.getOrDefault(emptyMap())
            healthMap.clear()
            healthMap.putAll(latest)
            val bals = runCatching { app.conversations.fetchAllProviderBalances(force = false) }.getOrDefault(emptyMap())
            balanceMap.clear()
            balanceMap.putAll(bals)
        }
    }

    SubPageScaffold(
        title = "服务商与模型",
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            if (settings.providers.isNotEmpty() || settings.routingGroups.isNotEmpty() || settings.customProtocols.isNotEmpty()) {
                CompactActionButton(text = "导出", onClick = {
                    val json = exportProvidersBundleJson(settings.providers, settings.routingGroups, settings.customProtocols)
                    scope.launch {
                        clipboard.setClipEntry(ClipData.newPlainText("$APP_NAME-providers.json", json).toClipEntry())
                        app.conversations.notify("已复制服务商与协议配置 JSON，不含明文 API Key")
                    }
                })
            }
            CompactActionButton(text = "导入", tonal = true, onClick = {
                importError = null
                showImportDialog = true
            })
        },
        floatingActionButton = {
            PrimaryFab(
                text = when (activeTab) {
                    "groups" -> "新建路由组"
                    "protocols" -> "添加协议接口"
                    else -> "添加服务商"
                },
                icon = GaliaisIcons.Add,
                onClick = {
                    when (activeTab) {
                        "groups" -> addingGroup = true
                        "protocols" -> { editingProtocol = null; addingProtocol = true }
                        else -> addingProvider = true
                    }
                },
            )
        },
    ) {
        if (!runtime.ready) {
            CrispCard(background = G.surfaceSubtle) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "运行环境未启动，启动后可拉取模型与连通性测试。",
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                        modifier = Modifier.weight(1f),
                    )
                    TagPill(
                        text = if (runtime.busy) "启动中…" else "启动环境",
                        fg = if (!runtime.busy && runtime.bound) G.onAccent else G.inkSubtle,
                        bg = if (!runtime.busy && runtime.bound) G.accent else G.surface,
                        onClick = if (!runtime.busy && runtime.bound) app.runtime::start else null,
                    )
                }
            }
        }

        val allProvidersList = settings.providers
        val resolveRouteLabel: (String?, String) -> Pair<String, Boolean> = { pid, officialLabel ->
            if (pid.isNullOrBlank()) officialLabel to false
            else {
                val p = settings.provider(pid)
                val g = settings.routingGroups.firstOrNull { it.virtualProviderId == pid }
                (g?.name ?: p?.name ?: "已删除") to true
            }
        }
        if (allProvidersList.isNotEmpty() || settings.routingGroups.isNotEmpty()) {
            val (codexLbl, codexCustom) = resolveRouteLabel(settings.codexProviderId, "OpenAI 官方")
            val (claudeLbl, claudeCustom) = resolveRouteLabel(settings.claudeProviderId, "Anthropic 官方")
            val (agyLbl, agyCustom) = resolveRouteLabel(settings.agentProviders["antigravity"], "Antigravity 官方")
            val (piLbl, piCustom) = resolveRouteLabel(settings.agentProviders["pi"], "Pi 自带配置")
            val (ocLbl, ocCustom) = resolveRouteLabel(settings.agentProviders["opencode2"], "OpenCode 自带")
            val (ompLbl, ompCustom) = resolveRouteLabel(settings.agentProviders["omp"], "OMP 自带配置")
            ActiveProviderRoutingOverview(
                codexLabel = codexLbl,
                codexCustom = codexCustom,
                claudeLabel = claudeLbl,
                claudeCustom = claudeCustom,
                agyLabel = agyLbl,
                agyCustom = agyCustom,
                piLabel = piLbl,
                piCustom = piCustom,
                openCodeLabel = ocLbl,
                openCodeCustom = ocCustom,
                ompLabel = ompLbl,
                ompCustom = ompCustom,
            )
        }

        SegmentedPillBar(
            options = listOf(
                "providers" to "服务商 · ${allProvidersList.size}",
                "groups" to "路由组 · ${settings.routingGroups.size}",
                "protocols" to "协议接口 · ${BUILTIN_PROTOCOL_CATALOG.size + settings.customProtocols.size}",
            ),
            selected = activeTab,
            onSelect = { activeTab = it },
        )
        if (activeTab == "providers" && allProvidersList.size >= 4) {
            SearchBar(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = "搜索服务商名称、域名、协议或模型…",
            )
        }

        Box(Modifier.fillMaxWidth().defaultMinSize(minHeight = 260.dp)) {
            KeepAliveTabHost(
                activeTab = activeTab,
                tabOrder = listOf("providers", "groups", "protocols"),
                modifier = Modifier.fillMaxWidth(),
            ) { currentTab ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
                    if (currentTab == "protocols") {
                        ProviderProtocolsTab(
                            customProtocols = settings.customProtocols,
                            pluginTranslators = if (hostPlugins.safeMode) emptyList() else hostPlugins.translators,
                            onAddCustom = { editingProtocol = null; addingProtocol = true },
                            onAddFromPreset = { preset ->
                                val uniqueId = if (settings.customProtocols.none { it.id == preset.id }) preset.id
                                else "${preset.id}_${settings.customProtocols.size + 1}"
                                editingProtocol = preset.copy(id = sanitizeCustomProtocolSlug(uniqueId))
                                addingProtocol = true
                            },
                            onEditCustom = { spec -> editingProtocol = spec; addingProtocol = true },
                            onDuplicateCustom = { spec ->
                                val clone = spec.copy(
                                    id = sanitizeCustomProtocolSlug("${spec.id}_copy"),
                                    name = ("${spec.name} 副本").take(48),
                                )
                                editingProtocol = clone
                                addingProtocol = true
                            },
                            onDeleteCustom = { deletingProtocol = it },
                        )
                    } else if (currentTab == "groups") {
            if (settings.routingGroups.isEmpty()) {
                EmptyStateView(
                    icon = GaliaisIcons.SwapHoriz,
                    title = "尚未创建路由组",
                    description = "按主备、轮询或最低费率编排多节点路由。",
                    actionLabel = "新建路由组",
                    onAction = { addingGroup = true },
                )
            } else {
                SectionLabel("已配置路由组 · ${settings.routingGroups.size}")
                settings.routingGroups.forEach { group ->
                    val vid = group.virtualProviderId
                    val isCodex = settings.codexProviderId == vid
                    val isClaude = settings.claudeProviderId == vid
                    val isAgy = settings.agentProviders["antigravity"] == vid
                    val isPi = settings.agentProviders["pi"] == vid
                    val isOc = settings.agentProviders["opencode2"] == vid
                    val isOmp = settings.agentProviders["omp"] == vid
                    RoutingGroupListCard(
                        group = group,
                        resolveProvider = settings::provider,
                        activePluginProtocols = activePluginProtocols,
                        isCodex = isCodex,
                        isClaude = isClaude,
                        isAgy = isAgy,
                        isPi = isPi,
                        isOpenCode = isOc,
                        isOmp = isOmp,
                        onEdit = { editingGroup = group },
                        onDelete = { deletingGroup = group },
                        onToggleCodex = { app.settings.setCodexProvider(if (isCodex) null else vid) },
                        onToggleClaude = { app.settings.setClaudeProvider(if (isClaude) null else vid) },
                        onToggleAgy = { app.settings.setAgentProvider("antigravity", if (isAgy) null else vid) },
                        onTogglePi = { app.settings.setAgentProvider("pi", if (isPi) null else vid) },
                        onToggleOpenCode = { app.settings.setAgentProvider("opencode2", if (isOc) null else vid) },
                        onToggleOmp = { app.settings.setAgentProvider("omp", if (isOmp) null else vid) },
                    )
                }
            }
        } else if (settings.providers.isEmpty()) {
            EmptyStateView(
                icon = GaliaisIcons.Plug,
                title = "尚未添加服务商",
                description = "配置自定义 API 端点、模型与密钥。",
                actionLabel = "添加服务商",
                onAction = { addingProvider = true },
            )
        } else {
            val filteredProviders = remember(settings.providers, searchQuery) {
                settings.providers.filter { matchesProviderQuery(it, searchQuery) }
            }
            if (filteredProviders.isEmpty()) {
                CrispCard(background = G.surfaceSubtle) {
                    Text("未找到与「${searchQuery.trim()}」匹配的服务商。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
            if (filteredProviders.isNotEmpty()) {
                SectionLabel("自定义服务商 · ${filteredProviders.size}")
                filteredProviders.forEach { provider ->
                    val pIdx = settings.providers.indexOfFirst { it.id == provider.id }
                    val isCodexDefault = settings.codexProviderId == provider.id
                    val isClaudeDefault = settings.claudeProviderId == provider.id
                    val isAgyDefault = settings.agentProviders["antigravity"] == provider.id
                    val isPiDefault = settings.agentProviders["pi"] == provider.id
                    val isOcDefault = settings.agentProviders["opencode2"] == provider.id
                    val isOmpDefault = settings.agentProviders["omp"] == provider.id
                    val busyAction = busyActions[provider.id]

                    fun runFetchModels() {
                        if (!runtime.ready || busyAction != null) return
                        busyActions[provider.id] = "fetch"
                        scope.launch {
                            try {
                                val res = app.conversations.testProvider(provider, null)
                                val ms = res.optInt("latencyMs")
                                val count = res.optInt("modelCount")
                                val remoteArr = res.optJSONArray("models")
                                val remoteList = buildList {
                                    if (remoteArr != null) {
                                        for (i in 0 until remoteArr.length()) {
                                            val m = remoteArr.optString(i).trim()
                                            if (m.isNotEmpty()) add(m)
                                        }
                                    }
                                }
                                testStatus[provider.id] = ProviderTestResult(true, ms, "已获取 $count 个模型 · $ms ms")
                                if (remoteList.isNotEmpty()) {
                                    fetchedPicker = Triple(provider, remoteList, parseModelCatalogCapabilities(res.optJSONArray("catalog")))
                                }
                            } catch (e: Exception) {
                                testStatus[provider.id] = ProviderTestResult(false, null, "连接失败：${e.message}")
                            } finally {
                                busyActions.remove(provider.id)
                            }
                        }
                    }

                    fun runPingProvider() {
                        if (!runtime.ready || busyAction != null) return
                        busyActions[provider.id] = "ping"
                        scope.launch {
                            try {
                                val res = app.conversations.pingProvider(provider, null)
                                val ttft = res.optInt("ttftMs")
                                val ms = res.optInt("latencyMs")
                                val m = res.optString("mappedModel").ifBlank { res.optString("model") }
                                val prev = res.optString("preview")
                                testStatus[provider.id] = ProviderTestResult(true, ms, "$m 测试通过 · 首次响应 ${ttft} 毫秒 · 总耗时 ${ms} 毫秒" + if (prev.isNotBlank()) " · 「$prev」" else "")
                            } catch (e: Exception) {
                                testStatus[provider.id] = ProviderTestResult(false, null, "推理实测失败：${e.message}")
                            } finally {
                                busyActions.remove(provider.id)
                                refreshHealth()
                            }
                        }
                    }

                    CustomProviderListCard(
                        provider = provider,
                        index = pIdx,
                        totalCount = settings.providers.size,
                        isCodex = isCodexDefault,
                        isClaude = isClaudeDefault,
                        isAgy = isAgyDefault,
                        activePluginProtocols = activePluginProtocols,
                        runtimeReady = runtime.ready,
                        busyAction = busyAction,
                        status = testStatus[provider.id],
                        health = healthMap[provider.id],
                        balance = balanceMap[provider.id],
                        onEdit = { editingProvider = provider },
                        onToggleEnabled = { on -> app.conversations.saveProvider(provider.copy(enabled = on), null) },
                        onFetchModels = ::runFetchModels,
                        onPing = ::runPingProvider,
                        onRefreshBalance = {
                            if (!runtime.ready || busyAction != null) return@CustomProviderListCard
                            busyActions[provider.id] = "balance"
                            scope.launch {
                                runCatching { app.conversations.fetchProviderBalance(provider, force = true) }
                                    .onSuccess { bal ->
                                        balanceMap[provider.id] = bal
                                        if (bal.ok) app.conversations.notify("「${provider.name}」余额：${bal.display}")
                                        else app.conversations.notify(bal.error.ifBlank { "未识别到余额接口" })
                                    }
                                    .onFailure { app.conversations.notify("余额查询失败：${it.message}") }
                                busyActions.remove(provider.id)
                            }
                        },
                        onCopyShareLink = {
                            val link = buildProviderShareUri(provider)
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("$APP_NAME-provider-link", link).toClipEntry())
                                app.conversations.notify("已复制分享链接，不含 API Key")
                            }
                        },
                        onMoveUp = { app.conversations.moveProvider(provider.id, -1) },
                        onMoveDown = { app.conversations.moveProvider(provider.id, +1) },
                        onDuplicate = {
                            val copyName = ("${provider.name} 副本").take(80)
                            val clone = provider.copy(id = newProviderId(), name = copyName)
                            val keys = app.settings.providerApiKeys(provider.id)
                            app.conversations.saveProvider(clone, apiKey = keys.firstOrNull(), apiKeysPool = keys)
                            app.conversations.notify("已复制为「$copyName」")
                        },
                        onResetCooldowns = {
                            scope.launch {
                                runCatching { app.conversations.resetProviderCooldowns(provider.id) }
                                    .onSuccess {
                                        app.conversations.notify("已恢复「${provider.name}」冷却密钥")
                                        refreshHealth()
                                    }
                                    .onFailure { app.conversations.notify("恢复失败：${it.message}") }
                            }
                        },
                        onDelete = { deletingProvider = provider },
                        onDismissStatus = { testStatus.remove(provider.id) },
                        onToggleCodex = { app.settings.setCodexProvider(if (isCodexDefault) null else provider.id) },
                        onToggleClaude = { app.settings.setClaudeProvider(if (isClaudeDefault) null else provider.id) },
                        onToggleAgy = { app.settings.setAgentProvider("antigravity", if (isAgyDefault) null else provider.id) },
                        isPi = isPiDefault,
                        isOpenCode = isOcDefault,
                        isOmp = isOmpDefault,
                        onTogglePi = { app.settings.setAgentProvider("pi", if (isPiDefault) null else provider.id) },
                        onToggleOpenCode = { app.settings.setAgentProvider("opencode2", if (isOcDefault) null else provider.id) },
                        onToggleOmp = { app.settings.setAgentProvider("omp", if (isOmpDefault) null else provider.id) },
                    )
                }
            }
        }
                }
            }
        }
        Spacer(Modifier.height(72.dp))
    }

    if (addingProvider || editingProvider != null) {
        ProviderEditorDialog(
            app = app,
            initial = editingProvider,
            importedDraft = if (editingProvider == null) pendingImportDraft else null,
            onDismiss = { addingProvider = false; editingProvider = null; pendingImportDraft = null },
        ) { saved ->
            addingProvider = false; editingProvider = null; pendingImportDraft = null
            app.conversations.notify("已保存服务商「${saved.name}」")
        }
    }

    if (addingGroup || editingGroup != null) {
        RoutingGroupEditorDialog(
            providers = settings.providers,
            initial = editingGroup,
            onDismiss = { addingGroup = false; editingGroup = null },
            onSave = { group ->
                app.conversations.saveRoutingGroup(group)
                addingGroup = false; editingGroup = null
                app.conversations.notify("已保存路由组「${group.name}」")
            },
        )
    }

    deletingGroup?.let { target ->
        GaliaisConfirmDialog(
            title = "删除路由组？",
            message = "将删除路由组「${target.name}」，不会删除其中的服务商。",
            confirmText = "删除",
            danger = true,
            onConfirm = {
                app.conversations.deleteRoutingGroup(target.id)
                deletingGroup = null
                app.conversations.notify("已删除路由组「${target.name}」")
            },
            onDismiss = { deletingGroup = null },
        )
    }

    if (showImportDialog) {
        GaliaisAlertDialog(
            title = "导入服务商",
            onDismissRequest = { showImportDialog = false },
            confirmText = "识别并导入",
            confirmEnabled = importJsonText.isNotBlank(),
            onConfirm = {
                val bundleAttempt = runCatching { parseProvidersBundleJson(importJsonText) }
                if (bundleAttempt.isSuccess) {
                    val (providers, groups) = bundleAttempt.getOrThrow()
                    if (providers.size == 1 && groups.isEmpty() && !importJsonText.trim().startsWith("[") && !importJsonText.contains("\"providers\"")) {
                        val draft = parsePastedProvider(importJsonText)
                        if (draft != null) {
                            showImportDialog = false
                            importJsonText = ""
                            pendingImportDraft = draft
                            editingProvider = null
                            addingProvider = true
                            return@GaliaisAlertDialog
                        }
                    }
                    val importedProtocols = parseCustomProtocolsFromBundleJson(importJsonText)
                    importedProtocols.forEach { app.settings.saveCustomProtocol(it) }
                    providers.forEach { p -> app.conversations.saveProvider(p, null) }
                    groups.forEach { g -> app.conversations.saveRoutingGroup(g) }
                    if (importedProtocols.isNotEmpty()) scope.launch { runCatching { app.conversations.syncProvidersNow(force = true) } }
                    showImportDialog = false
                    importJsonText = ""
                    app.conversations.notify("已导入 ${providers.size} 个服务商" + (if (groups.isNotEmpty()) "、${groups.size} 个路由组" else "") + (if (importedProtocols.isNotEmpty()) "与 ${importedProtocols.size} 个自定义协议" else ""))
                } else {
                    val smartDraft = parsePastedProvider(importJsonText)
                    if (smartDraft != null) {
                        showImportDialog = false
                        importJsonText = ""
                        pendingImportDraft = smartDraft
                        editingProvider = null
                        addingProvider = true
                    } else {
                        importError = "未能识别配置，支持 JSON、cURL、.env、Claude/OpenCode 配置、链接或“地址+Key”"
                    }
                }
            },
        ) {
            Text("支持 JSON、cURL、.env、export、Claude/OpenCode 配置、galiais:// 链接或地址+Key；单条导入可先编辑。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            GaliaisTextField(
                value = importJsonText,
                onValueChange = { importJsonText = it; importError = null },
                label = { Text("粘贴任意服务商配置 / 链接 / cURL") },
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                minLines = 4,
                maxLines = 8,
                modifier = Modifier.fillMaxWidth(),
            )
            importError?.let { err ->
                Text(err, style = SolTheme.typography.labelSmall, color = G.danger)
            }
        }
    }

    fetchedPicker?.let { (targetProvider, remoteModels, remoteCapabilities) ->
        RemoteModelPickerDialog(
            remote = remoteModels,
            existing = targetProvider.models.toSet(),
            onDismiss = { fetchedPicker = null },
            onConfirm = { chosen ->
                val remoteSet = remoteModels.map { it.trim() }.toHashSet()
                val manualKept = targetProvider.models.filterNot { it.trim() in remoteSet }
                val merged = (manualKept + chosen).distinct()
                // Fetched catalog fills the fields the user has not set; explicit values stay.
                val inheritedCapabilities = remoteCapabilities.filterKeys { it in chosen }
                    .mapValues { (id, capability) -> targetProvider.modelCapabilities[id]?.mergedWith(capability) ?: capability }
                runCatching {
                    app.conversations.saveProvider(
                        targetProvider.copy(models = merged, modelCapabilities = targetProvider.modelCapabilities + inheritedCapabilities),
                        null,
                    )
                    app.conversations.notify("已保存 ${merged.size} 个所选模型到「${targetProvider.name}」")
                }.onFailure {
                    app.conversations.notify("保存模型失败：${it.message}")
                }
                fetchedPicker = null
            },
        )
    }

    deletingProvider?.let { target ->
        GaliaisConfirmDialog(
            title = "删除服务商？",
            message = "将删除「${target.name}」及其加密保存的全部 API Key。",
            confirmText = "删除",
            danger = true,
            onConfirm = {
                app.conversations.deleteProvider(target.id)
                deletingProvider = null
                app.conversations.notify("已删除服务商「${target.name}」")
            },
            onDismiss = { deletingProvider = null },
        )
    }

    if (addingProtocol) {
        CustomProtocolEditorDialog(
            initial = editingProtocol,
            existingIds = settings.customProtocols.map { it.id }.toSet(),
            onDismiss = { addingProtocol = false; editingProtocol = null },
            onSave = { saved ->
                app.settings.saveCustomProtocol(saved)
                scope.launch { runCatching { app.conversations.syncProvidersNow(force = true) } }
                addingProtocol = false
                editingProtocol = null
                app.conversations.notify("已保存协议接口「${saved.name}」(${saved.wireId})")
            },
        )
    }

    deletingProtocol?.let { target ->
        GaliaisConfirmDialog(
            title = "删除自定义协议接口？",
            message = "将删除协议接口「${target.name}」(${target.wireId})，使用该协议的服务商需改选其他协议。",
            confirmText = "删除",
            danger = true,
            onConfirm = {
                app.settings.deleteCustomProtocol(target.id)
                scope.launch { runCatching { app.conversations.syncProvidersNow(force = true) } }
                deletingProtocol = null
                app.conversations.notify("已删除协议接口「${target.name}」")
            },
            onDismiss = { deletingProtocol = null },
        )
    }
}

@Composable
private fun RoutingGroupEditorDialog(
    providers: List<CustomProvider>,
    initial: RoutingGroup?,
    onDismiss: () -> Unit,
    onSave: (RoutingGroup) -> Unit,
) {
    val id = remember(initial) { initial?.id ?: newProviderId() }
    var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
    var strategy by remember(initial) { mutableStateOf(initial?.strategy ?: "failover") }
    var targets by remember(initial) { mutableStateOf(initial?.targets ?: emptyList()) }
    var pickProviderId by remember(providers) { mutableStateOf(providers.firstOrNull { it.enabled }?.id ?: providers.firstOrNull()?.id ?: "") }
    var pickModel by remember(pickProviderId, providers) {
        mutableStateOf(providers.firstOrNull { it.id == pickProviderId }?.models?.firstOrNull() ?: "")
    }
    val pickedProvider = providers.firstOrNull { it.id == pickProviderId }

    GaliaisSheetScaffold(
        title = if (initial == null) "新建路由组" else "编辑路由组",
        onDismiss = onDismiss,
        footer = {
            SecondaryPillButton("取消", onClick = onDismiss)
            PrimaryPillButton(
                text = "保存路由组",
                modifier = Modifier.weight(1f),
                enabled = name.isNotBlank() && targets.isNotEmpty(),
                onClick = { onSave(RoutingGroup(id = id, name = name.trim(), strategy = strategy, targets = targets)) },
            )
        },
    ) {
        CrispCard(padding = PaddingValues(13.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GaliaisTextField(
                    value = name,
                    onValueChange = { name = it.take(60) },
                    label = { Text("路由组名称") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("调度策略", style = SolTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf("failover" to "主备故障转移", "round_robin" to "轮询均衡", "cheapest" to "最低费率"),
                    selected = strategy,
                    onSelect = { strategy = it },
                )
                Text(
                    when (strategy) {
                        "round_robin" -> "按权重轮询，点击权重标签可切换 1x–5x。"
                        "cheapest" -> "优先低费率节点，故障自动回退。"
                        else -> "按序请求，异常时自动故障转移。"
                    },
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
            }
        }

        CrispCard(padding = PaddingValues(13.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("添加目标节点", style = SolTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                if (providers.isEmpty()) {
                    Text("请先在「服务商」页添加至少 1 个服务商。", style = SolTheme.typography.bodySmall, color = G.warning)
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        providers.forEach { p ->
                            val chipLabel = if (!p.enabled) "${p.name} · 已停用" else p.name
                            SelectableChip(chipLabel, selected = pickProviderId == p.id, onClick = {
                                pickProviderId = p.id
                                pickModel = p.models.firstOrNull() ?: ""
                            })
                        }
                    }
                    if (pickedProvider != null && (!pickedProvider.enabled || (pickedProvider.authMode != ProviderAuthMode.NONE && !pickedProvider.hasApiKey))) {
                        Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.warningTint) {
                            Text(
                                if (!pickedProvider.enabled) "「${pickedProvider.name}」已停用，路由时将跳过。"
                                else "「${pickedProvider.name}」未设置 API Key。",
                                style = SolTheme.typography.labelSmall,
                                color = G.warning,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                            )
                        }
                    }
                    if (pickedProvider != null && pickedProvider.models.isNotEmpty()) {
                        ModelPickerRow(
                            label = "从服务商已启用模型中选择",
                            current = pickModel.ifBlank { null },
                            options = pickedProvider.models.map { ModelOption(it, it) },
                            allowDefault = false,
                        ) { selected ->
                            if (selected != null) pickModel = selected
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GaliaisTextField(
                            value = pickModel,
                            onValueChange = { pickModel = it.trim() },
                            label = { Text("目标模型 ID") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.weight(1f),
                        )
                        PrimaryPillButton("加入", enabled = pickProviderId.isNotBlank() && pickModel.isNotBlank(), onClick = {
                            targets = targets + RoutingTarget(pickProviderId, pickModel.trim(), weight = 1)
                        })
                    }
                }
            }
        }

        if (targets.isNotEmpty()) {
            CrispCard(padding = PaddingValues(13.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("路由节点 · ${targets.size}", style = SolTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = G.ink)
                    targets.forEachIndexed { idx, t ->
                        val p = providers.firstOrNull { it.id == t.providerId }
                        val pName = p?.name ?: t.providerId
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = D.shape(9.dp),
                            color = G.surfaceSubtle,
                            border = BorderStroke(D.hairline, G.border),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    "${idx + 1}",
                                    style = SolTextRole.CodeCaption.style(),
                                    fontWeight = FontWeight.SemiBold,
                                    color = G.accent,
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Text(pName, style = SolTheme.typography.labelMedium, color = if (p == null || !p.enabled) G.inkSubtle else G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(t.model, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (strategy == "round_robin") {
                                    CompactActionButton(text = "${t.weight}x", tonal = true, onClick = {
                                        val nextWeight = if (t.weight >= 5) 1 else t.weight + 1
                                        targets = targets.mapIndexed { i, item -> if (i == idx) item.copy(weight = nextWeight) else item }
                                    })
                                }
                                if (idx > 0) {
                                    IconButton(
                                        onClick = {
                                            val list = targets.toMutableList()
                                            val cur = list.removeAt(idx)
                                            list.add(idx - 1, cur)
                                            targets = list
                                        },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        SolIcon(GaliaisIcons.ArrowUp, contentDescription = "上移", tint = G.inkMuted, modifier = Modifier.size(14.dp))
                                    }
                                }
                                if (idx < targets.lastIndex) {
                                    IconButton(
                                        onClick = {
                                            val list = targets.toMutableList()
                                            val cur = list.removeAt(idx)
                                            list.add(idx + 1, cur)
                                            targets = list
                                        },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        SolIcon(GaliaisIcons.ArrowDown, contentDescription = "下移", tint = G.inkMuted, modifier = Modifier.size(14.dp))
                                    }
                                }
                                IconButton(
                                    onClick = { targets = targets.filterIndexed { i, _ -> i != idx } },
                                    modifier = Modifier.size(28.dp),
                                ) {
                                    SolIcon(GaliaisIcons.Trash, contentDescription = "移除", tint = G.danger, modifier = Modifier.size(14.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
