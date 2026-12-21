package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import com.galiais.agent.ui.ds.SolChoiceGrid
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.REASONING_EFFORT_VALUES
import com.galiais.agent.engine.RoleRouteConfig
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.reasoningEfforts
import com.galiais.agent.engine.roleDisplayName
import com.galiais.agent.engine.selectedModel
import kotlinx.coroutines.CancellationException

internal fun resolveSuperAgentEngineLabel(engineId: String, settings: SettingsState): String {
    settings.agentProfiles.firstOrNull { it.id == engineId }?.let { return it.name }
    AgentCatalog.find(engineId)?.let { return it.name }
    return EngineKind.of(engineId).label
}

internal fun formatSuperAgentPipelineSummary(settings: SettingsState, activeTickets: Int): String {
    if (activeTickets > 0) return "进行中 $activeTickets 个工单 · 最多并发 ${settings.maxParallelWorkers}"
    val orch = resolveSuperAgentEngineLabel(settings.roleRoutes[RoleRouteConfig.ROLE_ORCHESTRATOR]?.engineId ?: "codex", settings)
    val worker = resolveSuperAgentEngineLabel(settings.roleRoutes[RoleRouteConfig.ROLE_WORKER]?.engineId ?: "codex", settings)
    val reviewer = resolveSuperAgentEngineLabel(settings.roleRoutes[RoleRouteConfig.ROLE_REVIEWER]?.engineId ?: "codex", settings)
    return "总控 $orch · 工匠 $worker · 审查 $reviewer"
}

/** Super-Agent 编排设置子页面：查看流程、直达看板、配置并发槽位及按角色选择 Agent / 服务商 / 模型 / 推理强度。 */
@Composable
fun SuperAgentSettingsScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenConversation: (ConversationKey) -> Unit = {},
) {
    val settings by app.settings.state.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val tickets by app.superAgent.tickets.collectAsState()
    val hubStatuses by app.conversations.hub.statuses.collectAsState()
    var showBoard by remember { mutableStateOf(false) }

    val availableAgents = remember(hubStatuses, settings.customAgents, settings.agentProfiles) {
        val base = AgentCatalog.all()
            .filter { it.preinstalled || hubStatuses[it.id]?.installed == true }
            .map { it.id to it.name }
        val clones = settings.agentProfiles.map { it.id to it.name }
        (base + clones).distinctBy { it.first }
    }
    val activeCount = remember(tickets) { tickets.count { it.active } }

    SubPageScaffold(title = "Super Agent 编排", onBack = onBack, snackbar = snackbar) {
        CrispCard(padding = PaddingValues(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("并行处理工单", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                        Text(
                            "总控拆分任务，各工单在独立分支执行。审查后可返工或合并。",
                            style = SolTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                    if (activeCount > 0) {
                        TagPill("$activeCount 进行中", fg = G.accent, bg = G.accentContainer)
                    }
                }
                PrimaryPillButton(
                    text = if (activeCount > 0) "打开编排看板 · $activeCount" else "打开编排看板",
                    enabled = runtime.ready,
                    onClick = { showBoard = true },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!runtime.ready) {
                    Text("启动运行环境后，可自动拆分任务并并行执行工单。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                }
            }
        }

        CrispCard(padding = PaddingValues(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("并行槽位上限", style = SolTheme.typography.titleSmall, color = G.ink)
                Text(
                    "同时运行的工单数量上限，超出部分自动排队。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                SegmentedPillBar(
                    options = listOf(1 to "1 槽 · 省电", 2 to "2 槽 · 推荐", 3 to "3 槽 · 高并发"),
                    selected = settings.maxParallelWorkers,
                    onSelect = { app.settings.setMaxParallelWorkers(it) },
                )
            }
        }

        SectionLabel("角色模型路由")
        listOf(
            Triple(RoleRouteConfig.ROLE_ORCHESTRATOR, "总控规划", "只读分析项目，将目标自动拆解为并行子工单"),
            Triple(RoleRouteConfig.ROLE_WORKER, "实现工匠", "在隔离分支中编码、运行验证与按意见返工"),
            Triple(RoleRouteConfig.ROLE_REVIEWER, "代码审查", "审阅工单 Diff，输出通过或返工建议"),
        ).forEach { (roleId, title, desc) ->
            RoleRouteConfigCard(
                app = app,
                roleId = roleId,
                title = title,
                desc = desc,
                settings = settings,
                runtimeReady = runtime.ready,
                availableAgents = availableAgents,
            )
        }
    }

    if (showBoard) {
        SuperAgentBoardSheet(
            app = app,
            defaultCwd = settings.defaultCwd,
            onOpenConversation = { key ->
                showBoard = false
                onOpenConversation(key)
            },
            onDismiss = { showBoard = false },
        )
    }
}

internal fun RoleRouteConfig.withRoleModel(rawId: String?, catalog: List<ModelOption>): RoleRouteConfig {
    val id = rawId?.trim()?.takeIf { it.isNotEmpty() }
    if (id == model) return this
    // A custom ID or an unavailable catalog gives us no evidence that the effort is unsupported.
    val supported = catalog.selectedModel(id)?.reasoningEfforts()
    return copy(model = id, effort = effort?.takeIf { supported == null || it in supported })
}

@Composable
internal fun RoleRouteConfigCard(
    app: GaliaisApplication,
    roleId: String,
    title: String,
    desc: String,
    settings: SettingsState,
    runtimeReady: Boolean,
    availableAgents: List<Pair<String, String>>,
    draft: RoleRouteConfig? = null,
    onDraft: ((RoleRouteConfig) -> Unit)? = null,
) {
    val route = draft ?: settings.roleRoutes[roleId] ?: RoleRouteConfig(engineId = "codex")
    fun save(next: RoleRouteConfig) {
        if (draft == null) app.settings.setRoleRoute(roleId, next) else checkNotNull(onDraft)(next)
    }
    val engine = remember(route.engineId) { EngineKind.of(route.engineId) }
    val resolvedProviderId = route.providerId ?: settings.defaultProviderIdFor(engine)
    var modelDraft by remember(roleId, route.engineId, route.providerId, route.model) {
        mutableStateOf(route.model.orEmpty())
    }
    val provider = remember(resolvedProviderId, settings.providers, settings.routingGroups) {
        settings.provider(resolvedProviderId)?.takeIf { it.enabled }
    }
    val configured = remember(provider, settings.customReasoningEfforts, settings.customServiceTiers) {
        provider?.configuredModels(
            extraCustomEfforts = settings.customReasoningEfforts,
            extraCustomTiers = settings.customServiceTiers,
        ).orEmpty()
    }
    // Keep the current catalog visible during a refresh. Never carry it across routes.
    var models by remember(engine, resolvedProviderId, provider, configured, runtimeReady) { mutableStateOf(configured) }
    var loadingModels by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(engine, resolvedProviderId, provider, configured, runtimeReady, refreshTick) {
        if (!runtimeReady) return@LaunchedEffect
        loadingModels = true
        try {
            models = app.conversations.modelsForEngine(engine, resolvedProviderId.orEmpty())
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            models = configured
        } finally {
            loadingModels = false
        }
    }

    val selectedCapability = remember(models, route.model) { models.selectedModel(route.model) }
    val efforts = remember(selectedCapability, resolvedProviderId, settings.customReasoningEfforts) {
        selectedCapability?.reasoningEfforts()
            ?: if (!resolvedProviderId.isNullOrBlank()) {
                com.galiais.agent.engine.mergeReasoningEfforts(REASONING_EFFORT_VALUES, settings.customReasoningEfforts)
            } else {
                REASONING_EFFORT_VALUES
            }
    }
    val selectableProviders = remember(settings.providers, settings.routingGroups, route.engineId) {
        settings.allSelectableProviders().filter { it.enabled }
    }

    fun applyModel(id: String?) {
        val current = draft ?: app.settings.state.value.roleRoutes[roleId] ?: route
        if (current.engineId != route.engineId || current.providerId != route.providerId) return
        val next = current.withRoleModel(id, models)
        modelDraft = next.model.orEmpty()
        if (current == next) return
        save(next)
        if (draft != null) return
        if (current.effort != null && next.effort == null) {
            app.conversations.notify("所选模型不支持原推理强度，已切换为自动")
        } else {
            app.conversations.notify("已更新「${roleDisplayName(roleId)}」模型路由")
        }
    }

    CrispCard(padding = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text(desc, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                TagPill(resolveSuperAgentEngineLabel(route.engineId, settings), fg = G.accent, bg = G.accentContainer)
            }

            SolChoiceGrid(availableAgents, isSelected = { it == route.engineId }) { id ->
                if (route.engineId != id) {
                    save(route.copy(engineId = id, model = null, effort = null))
                }
            }

            if (selectableProviders.isNotEmpty() || route.providerId != null) {
                AgentOptionChips(
                    "服务商", listOf(null to "跟随默认", "" to "官方服务商") + selectableProviders.map { it.id to it.name },
                    route.providerId, enabled = true, icon = GaliaisIcons.Server,
                ) { id ->
                    if (id != route.providerId) save(route.copy(providerId = id, model = null, effort = null))
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("模型", style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                    if (runtimeReady) {
                        CompactActionButton(text = if (loadingModels) "读取中…" else "刷新模型", enabled = !loadingModels, onClick = { refreshTick++ })
                    }
                }
                if (models.isNotEmpty()) {
                    val catalog = remember(models) { deduplicateModelOptions(models) }
                    val current = route.model?.takeIf(String::isNotBlank)
                    if (catalog.size > 5) {
                        ModelPickerRow("", current, catalog, onSelect = ::applyModel)
                    } else {
                        SolChoiceGrid(
                            listOf(null to "引擎默认") + catalog.map { it.id to it.label },
                            isSelected = { it == current }, onSelect = ::applyModel,
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(
                        value = modelDraft,
                        onValueChange = { if (draft == null) modelDraft = it else applyModel(it) },
                        label = { Text("自定义模型 ID") },
                        placeholder = { Text("留空跟随引擎默认") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.weight(1f),
                    )
                    if (draft == null) SecondaryPillButton("应用", onClick = { applyModel(modelDraft) })
                }
            }

            AgentOptionChips(
                "推理强度", listOf(null to "自动") + efforts.map { it to effortLabel(it) }, route.effort,
                enabled = true, icon = GaliaisIcons.Lightbulb,
            ) { save(route.copy(effort = it)) }
        }
    }
}
