package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.externalDisplayPath
import com.galiais.agent.R
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationParentKind
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.CreateOptions
import com.galiais.agent.engine.DEFAULT_WORKSPACE
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.WorkspaceArchive
import com.galiais.agent.engine.WorkspaceFiles
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 复制任务跟随页面，菜单关闭、搜索结果更新或行滚出屏幕时仍能打开新会话。 */
@Composable
internal fun rememberConversationFork(
    app: GaliaisApplication,
    open: (ConversationKey) -> Unit,
): (suspend () -> ConversationKey?) -> Unit {
    val scope = rememberCoroutineScope()
    val latestOpen by rememberUpdatedState(open)
    var creating by remember { mutableStateOf(false) }
    return remember(scope, app) {
        { create ->
            if (!creating) {
                creating = true
                scope.launch {
                    val progress = launch {
                        delay(500)
                        app.conversations.notify("正在创建新会话")
                    }
                    try {
                        val copy = create() ?: error("当前 Agent 不支持复制会话")
                        latestOpen(copy)
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        app.conversations.notify("创建新会话失败：${error.message ?: "请重试"}")
                    } finally {
                        progress.cancel()
                        creating = false
                    }
                }
            }
        }
    }
}

@Composable
fun ConversationListScreen(
    app: GaliaisApplication,
    modifier: Modifier,
    open: (ConversationKey) -> Unit,
    pendingCreate: PendingCreate? = null,
    onConsumePendingCreate: () -> Unit = {},
    pendingAddProject: Boolean = false,
    onConsumePendingAddProject: () -> Unit = {},
    onOpenDirectory: (String) -> Unit = {},
    onOpenSuperAgentSettings: (() -> Unit)? = null,
    onOpenAgents: () -> Unit = {},
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val environment by app.runtime.environment.collectAsState()
    val summaries by app.conversations.summaries.collectAsState()
    val hubStatuses by app.conversations.hub.statuses.collectAsState()
    val available = remember(hubStatuses) {
        AgentCatalog.baseOnly().filter { hubStatuses[it.id]?.let { s -> s.installed && s.error == null } == true }
    }
    val requests by app.conversations.requests.collectAsState()
    val tickets by app.superAgent.tickets.collectAsState()
    val loading by app.conversations.loading.collectAsState()
    val initialSyncDone by app.conversations.initialSyncDone.collectAsState()
    var configureDelegation by remember { mutableStateOf<com.galiais.agent.engine.PendingRequest.Delegation?>(null) }
    configureDelegation?.let { request -> DelegationApprovalSheet(app, request, onDismiss = { configureDelegation = null }) }
    val settings by app.settings.state.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    var creating by remember { mutableStateOf<PendingCreate?>(null) }
    var addingProject by remember { mutableStateOf(false) }
    var showArchived by remember { mutableStateOf(false) }
    var showSuperAgentBoard by remember { mutableStateOf(false) }
    var superAgentBoardCwd by remember { mutableStateOf<String?>(null) }
    var openingPluginSurface by remember { mutableStateOf<Pair<String, String>?>(null) }
    var openingPluginPanel by remember { mutableStateOf<Pair<String, com.galiais.agent.engine.ChatArtifact>?>(null) }
    var renamingTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    var taggingTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    var deletingTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    var copyingTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    val homeBannerSlots = remember(hostPlugins) { app.extensions.activePluginUiSlots("home.banner") }
    val homeFooterSlots = remember(hostPlugins) { app.extensions.activePluginUiSlots("home.footer") }
    var homeBannerRefreshSeq by remember { mutableStateOf(0) }
    var visibleHomeBanners by remember { mutableStateOf<List<Triple<String, String, com.galiais.agent.engine.HostPluginSduiPayload>>>(emptyList()) }
    var visibleHomeFooters by remember { mutableStateOf<List<Triple<String, String, com.galiais.agent.engine.HostPluginSduiPayload>>>(emptyList()) }
    LaunchedEffect(runtime.ready, homeBannerSlots, hostPlugins.generationId, settings.defaultCwd, homeBannerRefreshSeq) {
        if (!runtime.ready || homeBannerSlots.isEmpty()) {
            visibleHomeBanners = emptyList()
            return@LaunchedEffect
        }
        visibleHomeBanners = homeBannerSlots.mapNotNull { slot ->
            val p = runCatching { app.extensions.renderHostPluginSlot(slot.pluginId, slot.id, settings.defaultCwd) }.getOrNull()
            if (p != null && !p.hidden && p.nodes.isNotEmpty()) Triple(slot.pluginId, slot.id, p) else null
        }
    }
    LaunchedEffect(runtime.ready, homeFooterSlots, hostPlugins.generationId, settings.defaultCwd, homeBannerRefreshSeq) {
        if (!runtime.ready || homeFooterSlots.isEmpty()) {
            visibleHomeFooters = emptyList()
            return@LaunchedEffect
        }
        visibleHomeFooters = homeFooterSlots.mapNotNull { slot ->
            val p = runCatching { app.extensions.renderHostPluginSlot(slot.pluginId, slot.id, settings.defaultCwd) }.getOrNull()
            if (p != null && !p.hidden && p.nodes.isNotEmpty()) Triple(slot.pluginId, slot.id, p) else null
        }
    }
    var exportingDir by remember { mutableStateOf<String?>(null) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedFilter by rememberSaveable { mutableStateOf(FILTER_ALL) }
    val activeFilterOrSearch = query.isNotBlank() || selectedFilter != FILTER_ALL
    var expandedLists by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val trees = LocalExternalTrees.current
    val duplicateProjectNames = remember(summaries, settings.projects, trees) {
        (settings.projects.asSequence() + summaries.asSequence().mapNotNull { it.cwd })
            .map { it.trim().trimEnd('/').ifEmpty { "/" } }.distinct()
            .groupingBy { projectDisplayName(it, trees) }.eachCount().filterValues { it > 1 }.keys
    }
    var fullTextHits by remember { mutableStateOf<List<com.galiais.agent.engine.HistorySearchHit>>(emptyList()) }
    var historySearchTruncated by remember { mutableStateOf(false) }
    var codexSearchHits by remember { mutableStateOf<List<ConversationSummary>>(emptyList()) }
    var searchingHistory by remember { mutableStateOf(false) }
    var searchGeneration by remember { mutableStateOf(0) }
    var syncingAgy by remember { mutableStateOf(false) }
    val searchTargetEngines = remember(selectedFilter) {
        if (!selectedFilter.startsWith("engine:")) {
            listOf("antigravity", "claude", "codex")
        } else {
            val eng = EngineKind.of(selectedFilter.removePrefix("engine:"))
            when {
                eng.isCodexFamily -> listOf("codex")
                eng.isClaudeFamily -> listOf("claude")
                eng.isAntigravityFamily -> listOf("antigravity")
                else -> emptyList()
            }
        }
    }
    val allowsHistorySearch = searchTargetEngines.isNotEmpty()
    LaunchedEffect(query, runtime.ready, searchTargetEngines) {
        val gen = ++searchGeneration
        val clean = query.trim()
        fullTextHits = emptyList()
        historySearchTruncated = false
        codexSearchHits = emptyList()
        if (!runtime.ready || clean.length < 2 || !allowsHistorySearch) {
            searchingHistory = false
            return@LaunchedEffect
        }
        searchingHistory = true
        delay(260L)
        val hubRes = try {
            app.remoteConnections.searchHistoryDetailed(clean, engines = searchTargetEngines, limit = 30)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            com.galiais.agent.engine.HistorySearchResponse()
        }
        val codexExtra = if ("codex" in searchTargetEngines) {
            try {
                app.conversations.codex.searchThreads(clean, limit = 20)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                emptyList()
            }
        } else emptyList()
        if (gen == searchGeneration) {
            fullTextHits = hubRes.hits
            historySearchTruncated = hubRes.truncated
            codexSearchHits = codexExtra
            searchingHistory = false
        }
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fork = rememberConversationFork(app, open)
    suspend fun resolveHistoryHit(summary: ConversationSummary, hit: com.galiais.agent.engine.HistorySearchHit?): ConversationKey {
        if (hit == null || hit.engine != "antigravity" || hit.localMatched) return summary.key
        val search = query.trim()
        app.conversations.hub.syncAgyNativeSessions(hit.cwd.ifBlank { settings.defaultCwd })
        app.conversations.refresh()
        val refreshed = app.remoteConnections.searchHistory(search, engines = listOf("antigravity"), limit = 30)
        val resolved = refreshed.firstOrNull {
            it.localMatched && (it.sessionId == hit.sessionId || it.remoteSessionId == (hit.remoteSessionId ?: hit.sessionId))
        } ?: error("未找到对应的本地会话，请刷新后重试")
        return ConversationKey(EngineKind.of("antigravity"), resolved.sessionId)
    }
    val files = remember { WorkspaceFiles(app.runtime, app.envSsh) }
    val exportZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val src = exportingDir
        exportingDir = null
        if (uri == null || src == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val count = WorkspaceArchive.exportDirectoryToZipUri(context, uri, src, files)
                app.conversations.notify("已导出「${projectDisplayName(src, trees)}」共 $count 个文件")
            } catch (e: Exception) {
                app.conversations.notify("导出失败：${e.message}")
            }
        }
    }
    val pendingKeys = remember(requests) { requests.mapNotNull { it.conversation }.toSet() }
    val scopedSummaries = remember(summaries, settings.activeWorkspaceScope, settings.agentProfiles, settings.linuxEnvs) {
        filterSummariesByWorkspaceScope(summaries, settings.activeWorkspaceScope, settings, app.settings)
    }
    val filterChips = remember(scopedSummaries, pendingKeys, selectedFilter) {
        ensureSelectedFilterChip(buildConversationFilterChips(scopedSummaries, pendingKeys, selectedFilter), selectedFilter)
    }
    val syncFiltered = remember(scopedSummaries, selectedFilter, query, pendingKeys) {
        if (scopedSummaries.size <= 300) filterConversations(scopedSummaries, selectedFilter, query, pendingKeys) else null
    }
    val filtered = syncFiltered ?: rememberRetainedBackgroundValue(
        emptyList<ConversationSummary>(), Unit, scopedSummaries, selectedFilter, query, pendingKeys,
    ) {
        filterConversations(scopedSummaries, selectedFilter, query, pendingKeys)
    }.value
    val extraHistorySearchHits by rememberRetainedBackgroundValue(
        emptyList<Pair<ConversationSummary, com.galiais.agent.engine.HistorySearchHit?>>(),
        Unit,
        fullTextHits,
        codexSearchHits,
        summaries,
        filtered,
        selectedFilter,
        pendingKeys,
        query,
    ) {
        if (query.trim().length < 2) emptyList()
        else {
            val localRoutes = filtered.map { it.key.route }.toSet()
            val currentByRoute = summaries.distinctBy { it.key.route }.associateBy { it.key.route }
            val merged = linkedMapOf<String, Pair<ConversationSummary, com.galiais.agent.engine.HistorySearchHit?>>()
            for (hit in fullTextHits) {
                val key = ConversationKey(EngineKind.of(hit.engine), hit.sessionId)
                if (key.route in localRoutes || key.route in merged) continue
                val live = currentByRoute[key.route]
                val summary = live?.copy(
                    preview = hit.snippet.ifBlank { live.preview },
                ) ?: ConversationSummary(
                    key = key,
                    title = hit.title.ifBlank { hit.sessionId },
                    preview = hit.snippet,
                    cwd = hit.cwd.ifBlank { null },
                    updatedAt = hit.updatedAt,
                )
                merged[key.route] = summary to hit
            }
            for (hit in codexSearchHits) {
                if (hit.key.route in localRoutes || hit.key.route in merged) continue
                val enriched = currentByRoute[hit.key.route]?.let { hit.copy(running = it.running) } ?: hit
                merged[hit.key.route] = enriched to null
            }
            val allowedRoutes = filterConversations(
                merged.values.map { it.first },
                selectedFilter,
                query = "",
                pendingKeys = pendingKeys,
            ).map { it.key.route }.toSet()
            merged.values.filter { it.first.key.route in allowedRoutes }
        }
    }
    val syncProjectGroups = remember(filtered, settings.projects, activeFilterOrSearch) {
        if (filtered.size <= 300) groupConversationsByProject(filtered, settings.projects, activeFilterOrSearch, UNASSIGNED_PROJECT) else null
    }
    val projectGroups = syncProjectGroups ?: rememberRetainedBackgroundValue(
        emptyList<Pair<String, List<ConversationSummary>>>(), Unit, filtered, settings.projects, activeFilterOrSearch,
    ) {
        groupConversationsByProject(filtered, settings.projects, activeFilterOrSearch, UNASSIGNED_PROJECT)
    }.value

    LaunchedEffect(pendingCreate) {
        if (pendingCreate != null) {
            creating = pendingCreate
            onConsumePendingCreate()
        }
    }
    LaunchedEffect(pendingAddProject) {
        if (pendingAddProject) {
            addingProject = true
            onConsumePendingAddProject()
        }
    }

    var showHomeMenu by remember { mutableStateOf(false) }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // 统一极简页头：Wordmark + 活跃编排角标 + 搜索 + 更多菜单（避免 360dp 屏截断 PurrCat）
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(start = 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (D.yarnCat) {
                    YarnWordmark(Modifier.weight(1f))
                } else Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_solbraid_brand),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(24.dp).clip(D.shape(6.dp)).border(0.75.dp, G.border, D.shape(6.dp)),
                    )
                    Text(
                        APP_NAME,
                        style = SolTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (runtime.ready) {
                    PluginSlotActionBar(
                        app = app,
                        slotName = "home.topbar",
                        cwd = settings.defaultCwd,
                        onOpenSurface = { pid, sid -> openingPluginSurface = pid to sid },
                        onOpenPanel = { pid, art -> openingPluginPanel = pid to art },
                    )
                    val activeTickets = tickets.count { it.active }
                    val needsAct = tickets.any { it.stage.needsAttention }
                    if (activeTickets > 0 || needsAct) {
                        CompactActionButton(
                            text = "编排 $activeTickets",
                            onClick = { superAgentBoardCwd = settings.defaultCwd; showSuperAgentBoard = true },
                            danger = needsAct,
                        )
                    }
                }
                if (summaries.isNotEmpty()) {
                    IconButton(onClick = { searching = !searching; if (!searching) query = "" }) {
                        SolIcon(
                            if (searching) GaliaisIcons.Close else GaliaisIcons.Search,
                            contentDescription = if (searching) "关闭搜索" else "搜索会话",
                            tint = if (searching) G.accent else G.inkMuted,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
                ConversationOverflowMenu("更多", showHomeMenu, { showHomeMenu = it }) {
                    if (runtime.ready) {
                        GaliaisMenuRow("Super-Agent 编排看板", icon = GaliaisIcons.GitBranch, onClick = { showHomeMenu = false; superAgentBoardCwd = settings.defaultCwd; showSuperAgentBoard = true })
                        GaliaisMenuRow("已归档会话", icon = GaliaisIcons.Archive, onClick = { showHomeMenu = false; showArchived = true })
                        GaliaisMenuRow(
                            title = if (syncingAgy) "同步 Antigravity 中…" else "同步原生 Antigravity 会话",
                            icon = GaliaisIcons.Refresh,
                            enabled = !syncingAgy,
                            onClick = {
                                showHomeMenu = false
                                syncingAgy = true
                                scope.launch {
                                    runCatching { app.conversations.hub.syncAgyNativeSessions(settings.defaultCwd) }
                                        .onSuccess { imported ->
                                            app.conversations.refresh()
                                            app.conversations.notify(if (imported > 0) "已从原生 agy 同步 $imported 条新会话" else "Antigravity 会话已是最新")
                                        }
                                        .onFailure { app.conversations.notify("同步 Antigravity 失败：${it.message}") }
                                    syncingAgy = false
                                }
                            },
                        )
                    }
                    GaliaisMenuRow("刷新会话列表", icon = GaliaisIcons.Refresh, enabled = runtime.ready && !loading, onClick = { showHomeMenu = false; app.conversations.refresh() })
                }
            }
            if (searching) {
                SearchBar(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索标题、内容或目录…",
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
            WorkspaceScopeSelectorBar(settings = settings, appSettings = app.settings)
            if (shouldShowConversationFilterBar(filterChips.first().count, filterChips, selectedFilter)) {
                val chipRowState = rememberLazyListState()
                LazyRow(
                    state = chipRowState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup()
                        .graphicsLayer {
                            val needFade = chipRowState.canScrollBackward || chipRowState.canScrollForward
                            compositingStrategy = if (needFade) CompositingStrategy.Offscreen else CompositingStrategy.Auto
                        }
                        .drawWithContent {
                            drawContent()
                            val fadePx = 18.dp.toPx().coerceAtMost(size.width * 0.14f)
                            if (chipRowState.canScrollBackward && fadePx > 1f) {
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        0f to Color.Black.copy(alpha = 0.15f),
                                        1f to Color.Black,
                                        startX = 0f,
                                        endX = fadePx,
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(fadePx, size.height),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                            if (chipRowState.canScrollForward && fadePx > 1f) {
                                val startX = (size.width - fadePx).coerceAtLeast(0f)
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        0f to Color.Black,
                                        1f to Color.Black.copy(alpha = 0.15f),
                                        startX = startX,
                                        endX = size.width,
                                    ),
                                    topLeft = Offset(startX, 0f),
                                    size = Size(fadePx, size.height),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                        },
                    contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = if (searching) 2.dp else D.space(4.dp), bottom = D.space(6.dp)),
                    horizontalArrangement = Arrangement.spacedBy(D.space(6.dp)),
                ) {
                    items(filterChips, key = { it.key }, contentType = { "filter-chip" }) { chip ->
                        SelectableChip(
                            text = "${chip.label} ${chip.count}",
                            selected = selectedFilter == chip.key,
                            warningAccent = chip.emphasizeWarning,
                            onClick = { selectedFilter = chip.key },
                            modifier = Modifier.semantics {
                                contentDescription = "${chip.label}，${chip.count} 个会话"
                                if (chip.emphasizeWarning) stateDescription = "有会话等待确认"
                            },
                        )
                    }
                }
            }
            HeaderProgressSlot(loading || (runtime.ready && !initialSyncDone))

            val floatingNavBottom = LocalFloatingNavBottomInset.current
            val linkedRequests = remember(requests) { requests.filter { it.conversation != null } }
            val orphanRequests = remember(requests) { requests.filter { it.conversation == null } }
            val hasActiveTickets = remember(tickets) { tickets.any { it.active } }
            val showAttentionStrip = runtime.ready && (linkedRequests.isNotEmpty() || hasActiveTickets)
            val runtimeCardState = remember(runtime, settings.effectiveRuntimeMode) {
                if (runtime.idle && runtime.mode != settings.effectiveRuntimeMode) runtime.copy(mode = settings.effectiveRuntimeMode) else runtime
            }
            val listState = rememberLazyListState()
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().solLazyListEdgeFade(listState),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 96.dp + floatingNavBottom),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
            ) {
                if (showAttentionStrip) {
                    item(key = "attention-inbox", contentType = "attention_inbox") {
                        AttentionInboxStrip(
                            app = app,
                            requests = requests,
                            tickets = tickets,
                            onOpenConversation = open,
                            onOpenBoard = { superAgentBoardCwd = settings.defaultCwd; showSuperAgentBoard = true },
                        )
                    }
                }
                items(visibleHomeBanners, key = { "home-slot-${it.first}-${it.second}" }, contentType = { "plugin_banner" }) { (pid, sid, payload) ->
                    PluginSduiBannerCard(
                        app = app,
                        pluginId = pid,
                        slotId = sid,
                        payload = payload,
                        cwd = settings.defaultCwd,
                        onOpenSurface = { p, s -> openingPluginSurface = p to s },
                        onOpenPanel = { p, art -> openingPluginPanel = p to art },
                        onRefresh = { homeBannerRefreshSeq += 1 },
                    )
                }
                if (!runtime.ready) {
                    item(key = "runtime-card", contentType = "runtime_card") {
                        RuntimeCard(
                            runtime = runtimeCardState,
                            onStart = app.runtime::start,
                            onStop = app.runtime::stop,
                            installed = environment.isInstalledFor(settings.effectiveRuntimeMode),
                        )
                    }
                }

                if (runtime.ready && initialSyncDone && available.isEmpty()) {
                    item(key = "agent-setup") {
                        CrispCard(onClick = onOpenAgents) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("选择要安装的 Agent", style = SolTheme.typography.titleSmall, color = G.ink)
                                Text("按需下载。编辑文件和使用终端无需安装 Agent。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    AgentCatalog.baseOnly().forEach { agent ->
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            AgentAppIcon(engine = agent.engineKind, size = 20.dp)
                                            Text(agent.name, style = SolTheme.typography.labelSmall, color = G.ink)
                                        }
                                    }
                                }
                                CompactActionButton("选择安装", primary = true, onClick = onOpenAgents)
                            }
                        }
                    }
                }
                if (!showAttentionStrip && linkedRequests.isNotEmpty()) {
                    item(key = "linked-approvals", contentType = "linked_approvals") {
                        ApprovalCardContainer(badgeText = "${linkedRequests.size} 个请求等待确认") {
                            linkedRequests.take(3).forEach { request ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(D.shape(8.dp))
                                        .clickable { request.conversation?.let(open) }
                                        .padding(vertical = 5.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    EngineLabel(request.engine)
                                    Text(
                                        request.title,
                                        style = SolTheme.typography.bodySmall,
                                        color = G.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text("前往 →", style = SolTheme.typography.labelSmall, color = G.warning)
                                }
                            }
                        }
                    }
                }

                items(orphanRequests, key = { "orphan-${it.engine.id}-${it.requestId}" }, contentType = { "orphan_request" }) { request ->
                    RequestCard(request, onConfigureDelegation = { configureDelegation = it }) { decision -> app.conversations.resolve(request, decision) }
                }

                if (allowsHistorySearch && query.isNotBlank() && (searchingHistory || extraHistorySearchHits.isNotEmpty())) {
                    item(key = "history-fulltext-header", contentType = "search_header") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                if (searchingHistory) "正在检索三引擎全历史消息…" else "全历史消息匹配 · ${extraHistorySearchHits.size}",
                                style = SolTheme.typography.labelMedium,
                                color = G.accent,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (!searchingHistory && historySearchTruncated) {
                                Text(
                                    "历史记录较多，已优先扫描最近会话；可细化关键词或筛选单个引擎",
                                    style = SolTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                )
                            }
                        }
                    }
                    items(extraHistorySearchHits, key = { "history-hit-${it.first.key.route}" }, contentType = { "conversation_row" }) { (hitSummary, rawHit) ->
                        ConversationRow(
                            app = app,
                            summary = hitSummary,
                            hasPendingRequest = hitSummary.key in pendingKeys,
                            linuxEnvs = settings.linuxEnvs,
                            onRename = { renamingTarget = hitSummary },
                            onTag = { taggingTarget = hitSummary },
                            onDelete = { deletingTarget = hitSummary },
                            onCopyCrossEnv = { copyingTarget = hitSummary },
                            onFork = { fork { app.conversations.fork(resolveHistoryHit(hitSummary, rawHit)) } },
                            open = {
                                scope.launch {
                                    try {
                                        open(resolveHistoryHit(hitSummary, rawHit))
                                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                                        throw cancel
                                    } catch (error: Exception) {
                                        app.conversations.notify("打开会话失败：${error.message}")
                                    }
                                }
                            },
                            showCwd = true,
                            searchQuery = query,
                        )
                    }
                }

                if (activeFilterOrSearch && projectGroups.isEmpty() && extraHistorySearchHits.isEmpty() && !searchingHistory) {
                    item(key = "conversation-filter-empty") {
                        CrispCard(padding = PaddingValues(D.space(20.dp))) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(D.space(12.dp)),
                            ) {
                                SolIcon(
                                    if (query.isNotBlank()) GaliaisIcons.Search else GaliaisIcons.Comments,
                                    contentDescription = null,
                                    tint = G.inkMuted,
                                    modifier = Modifier.size(28.dp),
                                )
                                Text(
                                    when {
                                        selectedFilter == FILTER_ACTIVE && query.isBlank() -> "当前没有运行中或等待确认的会话"
                                        selectedFilter == FILTER_ACTIVE -> "没有匹配的进行中会话"
                                        else -> "没有匹配的会话"
                                    },
                                    style = SolTheme.typography.titleSmall,
                                    color = G.ink,
                                    textAlign = TextAlign.Center,
                                )
                                if (query.isNotBlank()) {
                                    Text(
                                        "尝试其他关键词，或清除筛选查看全部会话。",
                                        style = SolTheme.typography.bodySmall,
                                        color = G.inkMuted,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                                SecondaryPillButton(
                                    text = if (query.isNotBlank()) "清除筛选" else "查看全部会话",
                                    onClick = { query = ""; selectedFilter = FILTER_ALL },
                                )
                            }
                        }
                    }
                } else if (
                    runtime.ready &&
                    initialSyncDone &&
                    !loading &&
                    summaries.isEmpty() && available.isNotEmpty() &&
                    query.isBlank() &&
                    selectedFilter == FILTER_ALL &&
                    settings.projects.size <= 1 &&
                    settings.projects.all { it == DEFAULT_WORKSPACE }
                ) {
                    item {
                        EmptyWorkspaceWelcome(
                            agents = available,
                            onLaunch = { engine ->
                                creating = PendingCreate(settings.defaultCwd, engine = engine)
                            },
                        )
                    }
                }

                // 将项目分组头与各会话行彻底拍平为兄弟 LazyColumn 项，避免单项目 50-200 条会话全部非懒加载引起切页掉帧
                projectGroups.forEach { (dir, sessions) ->
                    val expanded = activeFilterOrSearch || dir !in settings.collapsedProjects
                    val canRemove = dir != UNASSIGNED_PROJECT && (settings.projects.size > 1 || dir != settings.defaultCwd) && sessions.isEmpty()
                    item(key = "project-hdr-$dir", contentType = "project_header") {
                        ProjectGroupHeader(
                            path = dir,
                            sessionCount = sessions.size,
                            showParent = projectDisplayName(dir, trees) in duplicateProjectNames,
                            expanded = expanded,
                            hasRunning = sessions.any { it.running },
                            hasPending = sessions.any { it.key in pendingKeys },
                            isDefault = dir == settings.defaultCwd,
                            canRemove = canRemove,
                            runtimeReady = runtime.ready,
                            onToggle = { app.settings.toggleProjectCollapsed(dir) },
                            onNewChat = { creating = PendingCreate(dir) },
                            onOrchestrate = if (dir != UNASSIGNED_PROJECT) ({ superAgentBoardCwd = dir; showSuperAgentBoard = true }) else null,
                            onBrowseFiles = if (dir != UNASSIGNED_PROJECT) ({ onOpenDirectory(dir) }) else null,
                            onExportZip = if (dir != UNASSIGNED_PROJECT) ({
                                exportingDir = dir
                                exportZipLauncher.launch("${projectDisplayName(dir, trees)}.zip")
                            }) else null,
                            onSetDefault = if (dir != UNASSIGNED_PROJECT) ({
                                app.settings.setDefaultCwd(dir)
                                app.conversations.notify("已将「${projectDisplayName(dir, trees)}」设为默认项目")
                            }) else null,
                            onRemove = if (canRemove) ({
                                app.settings.removeProject(dir)
                                app.conversations.notify("已从项目列表移除「${projectDisplayName(dir, trees)}」")
                            }) else null,
                        )
                    }
                    if (expanded) {
                        if (sessions.isEmpty()) {
                            item(key = "project-empty-$dir", contentType = "project_empty") {
                                val canTapStart = !runtime.ready && runtime.bound && !runtime.busy
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 10.dp)
                                        .clickable(enabled = (runtime.ready && dir != UNASSIGNED_PROJECT) || canTapStart) {
                                            if (runtime.ready) creating = PendingCreate(dir)
                                            else app.runtime.start()
                                        },
                                    shape = D.shape(10.dp),
                                    color = G.surfaceSubtle,
                                    border = BorderStroke(D.borderWidth, G.border),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            when {
                                                !runtime.ready && runtime.busy -> "正在准备运行环境，就绪后可在此项目新建会话…"
                                                !runtime.ready -> "启动运行环境后可在此项目新建会话"
                                                !initialSyncDone || loading -> "正在加载会话列表…"
                                                else -> "此项目暂无会话"
                                            },
                                            style = SolTheme.typography.bodySmall,
                                            color = G.inkMuted,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (canTapStart) {
                                            TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                                        }
                                    }
                                }
                            }
                        } else {
                            val hasMore = sessions.size > PROJECT_PREVIEW_COUNT
                            val showAll = activeFilterOrSearch || dir in expandedLists
                            val visibleCount = if (showAll) sessions.size else minOf(sessions.size, PROJECT_PREVIEW_COUNT)
                            items(
                                count = visibleCount,
                                key = { idx -> "conv-${dir}-${sessions[idx].key.route}" },
                                contentType = { "conversation_row" },
                            ) { idx ->
                                val summary = sessions[idx]
                                val layoutMode = D.listLayout
                                val guideColor = G.borderStrong.copy(alpha = 0.52f)
                                val rowPadMod = if (layoutMode == "tree_guide") {
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = 14.dp)
                                        .drawBehind {
                                            val x = 2.dp.toPx()
                                            drawLine(
                                                color = guideColor,
                                                start = Offset(x, 2.dp.toPx()),
                                                end = Offset(x, size.height - 2.dp.toPx()),
                                                strokeWidth = 1.25.dp.toPx(),
                                                cap = StrokeCap.Round,
                                            )
                                        }
                                        .padding(start = 11.dp)
                                } else {
                                    Modifier.fillMaxWidth().padding(start = if (layoutMode == "grouped") 4.dp else 10.dp)
                                }
                                val groupPos = if (layoutMode == "grouped" && visibleCount > 1) {
                                    when (idx) {
                                        0 -> CardGroupPos.FIRST
                                        visibleCount - 1 -> CardGroupPos.LAST
                                        else -> CardGroupPos.MIDDLE
                                    }
                                } else CardGroupPos.SINGLE
                                Box(rowPadMod) {
                                    ConversationRow(
                                        app = app,
                                        summary = summary,
                                        hasPendingRequest = summary.key in pendingKeys,
                                        linuxEnvs = settings.linuxEnvs,
                                        open = open,
                                        onFork = { fork { app.conversations.fork(summary.key) } },
                                        onRename = { renamingTarget = summary },
                                        onTag = { taggingTarget = summary },
                                        onDelete = { deletingTarget = summary },
                                        onCopyCrossEnv = { copyingTarget = summary },
                                        showCwd = false,
                                        searchQuery = query,
                                        groupPosition = groupPos,
                                    )
                                }
                            }
                            if (hasMore && !activeFilterOrSearch) {
                                item(key = "project-more-$dir", contentType = "project_more") {
                                    CompactActionButton(text = if (showAll) "收起" else "展开其余 ${sessions.size - visibleCount} 个会话", ghost = true, onClick = {
                                        expandedLists = if (showAll) expandedLists - dir else expandedLists + dir
                                    })
                                }
                            }
                        }
                    }
                }
                if (visibleHomeFooters.isNotEmpty()) {
                    items(visibleHomeFooters, key = { "home-footer:${it.first}:${it.second}" }, contentType = { "plugin-footer" }) { (pid, sid, payload) ->
                        PluginSduiBannerCard(
                            app = app,
                            pluginId = pid,
                            slotId = sid,
                            payload = payload,
                            cwd = settings.defaultCwd,
                            onOpenSurface = { p, s -> openingPluginSurface = p to s },
                            onOpenPanel = { p, art -> openingPluginPanel = p to art },
                            onRefresh = { homeBannerRefreshSeq += 1 },
                        )
                    }
                }
            }
        }

        if (D.navBarStyle != "split_fab") {
            val floatingNavBottom = LocalFloatingNavBottomInset.current
            PrimaryFab(
                text = "创建项目",
                icon = GaliaisIcons.Add,
                onClick = { addingProject = true },
                modifier = Modifier.align(Alignment.BottomEnd).padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 16.dp + floatingNavBottom),
            )
        }
    }

    if (addingProject) {
        AddProjectSheet(
            app = app,
            onOpenExternal = { tree ->
                addingProject = false
                onOpenDirectory("saf://${tree.id}")
            },
            onAdded = { path ->
                addingProject = false
                app.conversations.notify("已添加项目：${projectDisplayName(path, trees)}")
            },
            onDismiss = { addingProject = false },
        )
    }

    if (showArchived) {
        ArchivedThreadsSheet(
            app = app,
            onRestored = { restoredKey -> open(restoredKey) },
            onDismiss = { showArchived = false },
        )
    }

    creating?.let { request ->
        NewConversationSheet(
            app = app,
            initial = request,
            onOpenAgents = onOpenAgents,
            onDismiss = { creating = null },
            onCreated = { key ->
                request.referenceFile?.let { file -> app.conversations.putInitialDraft(key, "@$file ") }
                creating = null
                open(key)
            },
        )
    }
    if (showSuperAgentBoard) {
        SuperAgentBoardSheet(
            app = app,
            defaultCwd = superAgentBoardCwd ?: settings.defaultCwd,
            onOpenConversation = open,
            onDismiss = { showSuperAgentBoard = false },
            onOpenSettings = onOpenSuperAgentSettings,
        )
    }
    openingPluginSurface?.let { (pid, sid) ->
        PluginSduiSheet(
            app = app,
            pluginId = pid,
            surfaceId = sid,
            cwd = settings.defaultCwd,
            onOpenPanel = { panelPid, art ->
                openingPluginSurface = null
                openingPluginPanel = panelPid to art
            },
            onOpenSurface = { nextPid, nextSid -> openingPluginSurface = nextPid to nextSid },
            onDismiss = { openingPluginSurface = null },
        )
    }
    openingPluginPanel?.let { (pid, art) ->
        ArtifactStudioSheet(
            app = app,
            artifacts = listOf(art),
            initialArtifactId = art.id,
            cwd = settings.defaultCwd,
            pluginId = pid,
            onDismiss = { openingPluginPanel = null },
        )
    }
    copyingTarget?.let { target ->
        SessionCopyDialog(
            app = app,
            source = target,
            onDismiss = { copyingTarget = null },
            onCopied = { copiedKey ->
                copyingTarget = null
                open(copiedKey)
            },
        )
    }
    renamingTarget?.let { target ->
        TextInputDialog("重命名会话", target.title, onDismiss = { renamingTarget = null }) {
            app.conversations.rename(target.key, it)
            renamingTarget = null
        }
    }
    taggingTarget?.let { target ->
        var tagDraft by remember(target.key, target.tag) { mutableStateOf(target.tag.orEmpty()) }
        GaliaisAlertDialog(
            title = "设置 Claude 会话标签",
            onDismissRequest = { taggingTarget = null },
            confirmText = "保存",
            onConfirm = {
                val clean = tagDraft.trim().takeIf { it.isNotEmpty() }
                taggingTarget = null
                scope.launch {
                    runCatching { app.conversations.claude.tag(target.key, clean) }
                        .onSuccess {
                            app.conversations.refresh()
                            app.conversations.notify(if (clean != null) "已设置标签 #$clean" else "已清除会话标签")
                        }
                        .onFailure { app.conversations.notify("设置标签失败：${it.message}") }
                }
            },
        ) {
            GaliaisTextField(
                value = tagDraft,
                onValueChange = { tagDraft = it.take(40) },
                placeholder = { Text("留空则清除标签，如 bugfix / release", color = G.inkSubtle) },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    deletingTarget?.let { target ->
        GaliaisConfirmDialog(
            title = "删除会话？",
            message = "将删除「${target.title}」的 ${target.key.engine.label} 会话记录，不会删除工作区文件。此操作不能撤销。",
            confirmText = "删除",
            danger = true,
            onConfirm = {
                deletingTarget = null
                app.conversations.delete(target.key)
            },
            onDismiss = { deletingTarget = null },
        )
    }
}

@Composable
private fun EmptyWorkspaceWelcome(agents: List<com.galiais.agent.engine.AgentManifest>, onLaunch: (EngineKind) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (D.yarnCat) YarnKitten(Modifier.size(146.dp, 80.dp).align(Alignment.CenterHorizontally), playful = true)
        Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("开始编码任务", style = SolTheme.typography.headlineSmall, color = G.ink)
            Text(
                "选择 Agent，在项目中创建会话。",
                style = SolTheme.typography.bodyMedium,
                color = G.inkMuted,
            )
        }
        Spacer(Modifier.height(4.dp))
        agents.forEach { agent ->
            QuickEngineCard(
                engine = agent.engineKind,
                title = "使用 ${agent.name}",
                subtitle = agent.description,
                onClick = { onLaunch(agent.engineKind) },
            )
        }
    }
}

@Composable
private fun QuickEngineCard(engine: EngineKind, title: String, subtitle: String, onClick: () -> Unit) {
    CrispCard(onClick = onClick, padding = PaddingValues(0.dp)) {
        Row(
            modifier = Modifier.padding(D.space(16.dp)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AgentAppIcon(engine = engine, size = 42.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            SolIcon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
fun RuntimeBadge(runtime: RuntimeSnapshot) {
    val pct = runtime.progress?.let { (it.coerceIn(0f, 1f) * 100).toInt() }
    val (label, visual, color, bg) = when {
        runtime.ready -> listOf("运行中", StatusVisual.SUCCESS, G.success, G.successTint)
        runtime.standby -> listOf("待命中", StatusVisual.PENDING, G.accent, G.accentContainer)
        runtime.state == "error" -> listOf("运行异常", StatusVisual.DANGER, G.danger, G.dangerTint)
        runtime.maintenance -> listOf("维护中", StatusVisual.WARNING, G.warning, G.warningTint)
        runtime.state == "stopping" -> listOf("停止中", StatusVisual.RUNNING, G.warning, G.warningTint)
        runtime.busy && runtime.firstTimeSetup && pct != null -> listOf("配置 $pct%", StatusVisual.RUNNING, G.accent, G.accentContainer)
        runtime.busy && pct != null -> listOf("启动 $pct%", StatusVisual.RUNNING, G.warning, G.warningTint)
        runtime.busy -> listOf("启动中", StatusVisual.RUNNING, G.warning, G.warningTint)
        else -> listOf("已停止", StatusVisual.STOPPED, G.inkSubtle, G.surfaceSubtle)
    }
    val badgeColor = color as Color
    StatusBadge(
        label = label as String,
        visual = visual as StatusVisual,
        color = badgeColor,
        background = bg as Color,
        progress = if (runtime.busy && !runtime.maintenance && runtime.state != "stopping") runtime.progress else null,
        textColor = if (runtime.ready || runtime.standby || runtime.busy || runtime.state == "error" || runtime.maintenance) badgeColor else G.inkMuted,
    )
}

private val FIRST_SETUP_STEPS = listOf("安装系统", "准备组件", "连接引擎")

@Composable
fun RuntimeCard(
    runtime: RuntimeSnapshot,
    onStart: () -> Unit,
    onStop: () -> Unit,
    installed: Boolean = false,
    onRestart: (() -> Unit)? = null,
    onExitStandby: (() -> Unit)? = null,
) {
    val isProot = runtime.mode == RUNTIME_MODE_PROOT
    CrispCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("本地运行环境", style = SolTheme.typography.titleMedium, color = G.ink, modifier = Modifier.weight(1f))
            TagPill(if (isProot) "免 Root" else "Root", fg = G.inkMuted, bg = G.surfaceSubtle)
            RuntimeBadge(runtime)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            runtime.message,
            style = SolTheme.typography.bodyMedium,
            color = if (runtime.state == "error") G.danger else G.inkMuted,
        )
        if (runtime.busy) {
            Spacer(Modifier.height(10.dp))
            val p = runtime.progress
            if (p != null && runtime.stepTotal > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "步骤 ${runtime.stepIndex}/${runtime.stepTotal} · ${runtime.stepLabel}",
                        style = SolTheme.typography.labelMedium,
                        color = G.accent,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${(p.coerceIn(0f, 1f) * 100).toInt()}%",
                        style = SolTextRole.Code.style(),
                        fontWeight = FontWeight.Bold,
                        color = G.accent,
                    )
                }
            }
            GaliaisProgressBar(thin = false, progress = p)
            if (runtime.firstTimeSetup && runtime.stepTotal == FIRST_SETUP_STEPS.size) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FIRST_SETUP_STEPS.forEachIndexed { idx, name ->
                        val stepNo = idx + 1
                        val done = runtime.stepIndex > stepNo
                        val active = runtime.stepIndex == stepNo
                        val dotColor = when {
                            done -> G.success
                            active -> G.accent
                            else -> G.borderStrong
                        }
                        val textColor = when {
                            done -> G.success
                            active -> G.ink
                            else -> G.inkSubtle
                        }
                        val visual = when {
                            done -> StatusVisual.SUCCESS
                            active -> StatusVisual.RUNNING
                            else -> StatusVisual.PENDING
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            StatusGlyph(visual = visual, color = dotColor, size = 13.5.dp)
                            Text(
                                name,
                                style = SolTheme.typography.labelSmall,
                                color = textColor,
                                fontWeight = if (active || done) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        }
        if (!runtime.ready && !runtime.busy && !installed) {
            Spacer(Modifier.height(8.dp))
            Text(
                if (isProot)
                    "从安装包准备免 Root 运行环境，在线模型需联网。"
                else
                    "将从安装包配置运行环境，需要 Root 权限。使用在线模型时需联网。",
                style = SolTheme.typography.bodySmall,
                color = G.inkSubtle,
            )
        }
        if (runtime.maintenance) return@CrispCard
        Spacer(Modifier.height(12.dp))
        if (runtime.busy || runtime.ready) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (runtime.ready && onRestart != null) {
                    SecondaryPillButton("重启环境", onClick = onRestart, modifier = Modifier.weight(1f))
                }
                SecondaryPillButton("停止运行环境", onClick = onStop, enabled = runtime.state != "stopping", modifier = Modifier.weight(1f))
            }
        } else if (runtime.standby && onExitStandby != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrimaryPillButton(
                    text = if (!installed) "安装并启动" else "启动运行环境",
                    solid = true,
                    onClick = onStart,
                    enabled = runtime.bound,
                    modifier = Modifier.weight(1f),
                )
                SecondaryPillButton(
                    text = "退出常驻",
                    onClick = onExitStandby,
                    modifier = Modifier.weight(0.75f),
                )
            }
        } else {
            PrimaryPillButton(
                text = if (runtime.state == "error") "重新启动" else if (!installed) "安装运行环境" else "启动运行环境",
                solid = true,
                onClick = onStart,
                enabled = runtime.bound,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun ConversationOverflowMenu(
    label: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    Box {
        IconButton(onClick = { onExpandedChange(true) }, modifier = Modifier.size(36.dp)) {
            SolIcon(GaliaisIcons.MoreHoriz, contentDescription = label, tint = G.inkMuted, modifier = Modifier.size(17.dp))
        }
        GaliaisDropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }) {
            Column(Modifier.padding(horizontal = 5.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                content()
            }
        }
    }
}

private const val PROJECT_PREVIEW_COUNT = 5

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(
    app: GaliaisApplication,
    summary: ConversationSummary,
    hasPendingRequest: Boolean,
    linuxEnvs: List<com.galiais.agent.engine.LinuxEnvConfig>,
    open: (ConversationKey) -> Unit,
    onFork: () -> Unit,
    onRename: () -> Unit,
    onTag: () -> Unit,
    onDelete: () -> Unit,
    onCopyCrossEnv: () -> Unit,
    modifier: Modifier = Modifier,
    showCwd: Boolean = true,
    searchQuery: String,
    groupPosition: CardGroupPos = CardGroupPos.SINGLE,
) {
    var menu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current

    CrispCard(
        modifier = modifier,
        padding = PaddingValues(0.dp),
        groupPosition = groupPosition,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = "打开会话",
                    onLongClickLabel = "会话操作",
                    onClick = { open(summary.key) },
                    onLongClick = { menu = true },
                )
                .semantics {
                    if (summary.running || hasPendingRequest) {
                        stateDescription = when {
                            summary.running && hasPendingRequest -> "运行中，等待确认"
                            hasPendingRequest -> "等待确认"
                            else -> "运行中"
                        }
                    }
                }
                .padding(start = D.space(13.dp), end = D.space(4.dp)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AgentAppIcon(
                engine = summary.key.engine,
                size = 18.dp,
                modifier = Modifier.clearAndSetSemantics { contentDescription = summary.key.engine.label },
            )
            Column(
                modifier = Modifier.weight(1f).padding(start = D.space(9.dp), top = D.space(8.dp), bottom = D.space(8.dp)),
                verticalArrangement = Arrangement.spacedBy(D.space(3.dp)),
            ) {
                Text(
                    summary.title,
                    style = SolTheme.typography.titleSmall,
                    color = G.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = D.space(6.dp)),
                )
                val snippet = remember(summary.preview, searchQuery) {
                    val term = searchQuery.trim()
                    val match = if (term.isEmpty()) -1 else summary.preview.indexOf(term, ignoreCase = true)
                    if (match < 0 || summary.preview == summary.title) null else {
                        val start = (match - 18).coerceAtLeast(0)
                        (if (start > 0) "…" else "") + summary.preview.substring(start).lineSequence().joinToString(" ")
                    }
                }
                if (snippet != null) {
                    Text(snippet, style = SolTheme.typography.bodySmall, color = G.inkMuted,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (showCwd) {
                    summary.cwd?.let {
                        Text(
                            it,
                            style = SolTextRole.Code.style(),
                            color = G.inkSubtle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(end = D.space(6.dp)),
                        )
                    }
                }
                val isClonedAgent = remember(summary.key.engine.id) { AgentCatalog.isClonedProfile(summary.key.engine.id) }
                val convLinuxEnvId = remember(summary.key.route) { app.settings.conversationLinuxEnvId(summary.key.route) }
                val nonDefaultEnvName = remember(convLinuxEnvId, linuxEnvs) {
                    if (convLinuxEnvId == com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID) null
                    else linuxEnvs.firstOrNull { it.id == convLinuxEnvId }?.name ?: convLinuxEnvId
                }
                if (summary.parent != null || !summary.tag.isNullOrBlank() || !summary.gitBranch.isNullOrBlank() || hasPendingRequest || isClonedAgent || nonDefaultEnvName != null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(D.space(6.dp)), verticalArrangement = Arrangement.spacedBy(D.space(2.dp))) {
                        if (isClonedAgent) {
                            TagPill(summary.key.engine.label, fg = G.onAccentContainer, bg = G.accentContainer)
                        }
                        nonDefaultEnvName?.let { envLabel ->
                            TagPill(envLabel, fg = G.codex, bg = G.codexTint)
                        }
                        when (summary.resolvedParentKind()) {
                            ConversationParentKind.DELEGATION -> TagPill("委派", fg = G.onAccentContainer, bg = G.accentContainer)
                            ConversationParentKind.SUBAGENT -> TagPill("子代理", fg = G.codex, bg = G.codexTint)
                            ConversationParentKind.FORK, null -> Unit
                        }
                        summary.tag?.takeIf { it.isNotBlank() }?.let { t ->
                            TagPill("#$t", fg = G.claude, bg = G.claudeTint)
                        }
                        summary.gitBranch?.takeIf { it.isNotBlank() }?.let { br ->
                            TagPill(br, fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                        if (hasPendingRequest) {
                            TagPill("待确认", fg = G.warning, bg = G.warningTint)
                        }
                    }
                }
            }
            if (summary.running) {
                PulsingDot(G.warning, size = 7.dp)
                Spacer(Modifier.width(D.space(4.dp)))
            }
            Text(
                relativeTime(summary.updatedAt),
                style = SolTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = G.inkSubtle,
                maxLines = 1,
                softWrap = false,
            )
            ConversationOverflowMenu("「${summary.title}」的会话操作", menu, { menu = it }) {
                GaliaisMenuRow(title = "重命名", icon = GaliaisIcons.Edit, onClick = { menu = false; onRename() })
                GaliaisMenuRow(
                    title = "复制会话到其他环境",
                    icon = GaliaisIcons.Copy,
                    onClick = { menu = false; onCopyCrossEnv() },
                )
                GaliaisMenuRow(
                    title = "复制会话链接",
                    icon = GaliaisIcons.Link,
                    onClick = {
                        menu = false
                        scope.launch {
                            clipboard.setClipEntry(ClipData.newPlainText("session-link", summary.key.shortSessionLink).toClipEntry())
                            app.conversations.notify("已复制会话短链：${summary.key.shortSessionLink}")
                        }
                    },
                )
                if (summary.key.engine == EngineKind.CLAUDE) {
                    GaliaisMenuRow(
                        title = if (summary.tag.isNullOrBlank()) "设置标签" else "编辑标签 · #${summary.tag}",
                        icon = GaliaisIcons.Sparkles,
                        onClick = { menu = false; onTag() },
                    )
                }
                if (AgentCatalog.capabilitiesOf(summary.key.engine).fork) {
                    GaliaisMenuRow(
                        title = "分支为新会话",
                        icon = GaliaisIcons.GitBranch,
                        enabled = !summary.running,
                        onClick = { menu = false; onFork() },
                    )
                }
                if (AgentCatalog.capabilitiesOf(summary.key.engine).archive) {
                    GaliaisMenuRow(
                        title = "归档会话",
                        icon = GaliaisIcons.Archive,
                        onClick = { menu = false; app.conversations.archive(summary.key) },
                    )
                }
                MenuDivider()
                GaliaisMenuRow(title = "删除", icon = GaliaisIcons.Trash, danger = true, onClick = { menu = false; onDelete() })
            }
        }
    }
}

@Composable
fun TextInputDialog(title: String, initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    GaliaisAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        confirmText = "确定",
        confirmEnabled = value.isNotBlank(),
        onConfirm = { onConfirm(value.trim()) },
    ) {
        GaliaisTextField(
            value = value,
            onValueChange = { value = it.take(200) },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun NewConversationSheet(
    app: GaliaisApplication,
    initial: PendingCreate,
    onOpenAgents: () -> Unit,
    onDismiss: () -> Unit,
    onCreated: (ConversationKey) -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val hubStatuses by app.conversations.hub.statuses.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val installedAgents = remember(settings.customAgents, settings.agentProfiles, hubStatuses, hostPlugins, initial.engine) {
        val builtins = AgentCatalog.all().filter { hubStatuses[AgentCatalog.baseEngineOf(it.id)]?.let { s -> s.installed && s.error == null } == true }.map { it.engineKind }
        val pluginDrivers = if (hostPlugins.safeMode) emptyList() else hostPlugins.drivers
            .filter { it.executable && builtins.none { b -> b.id == it.id } }
            .map { EngineKind(it.id, it.name) }
        builtins + pluginDrivers
    }
    if (installedAgents.isEmpty()) {
        GaliaisConfirmDialog(
            title = "尚无可用的 Agent",
            message = "请先在 Agent 管理中安装需要的 Agent。",
            confirmText = "选择安装",
            onConfirm = { onDismiss(); onOpenAgents() },
            onDismiss = onDismiss,
        )
        return
    }
    val startEngine = initial.engine?.takeIf { it in installedAgents } ?: installedAgents.first()
    var engine by remember { mutableStateOf(startEngine) }
    LaunchedEffect(installedAgents) {
        if (engine !in installedAgents) {
            engine = installedAgents.first()
        }
    }
    var providerId by remember(startEngine, settings.codexProviderId, settings.claudeProviderId, settings.agentProviders) {
        mutableStateOf(settings.defaultProviderIdFor(startEngine))
    }
    var model by remember(startEngine, settings.codexModel, settings.claudeModel, settings.agentModels, settings.codexProviderId, settings.claudeProviderId, settings.agentProviders) {
        val initProvider = settings.defaultProviderIdFor(startEngine)
        val initModel = settings.defaultModelFor(startEngine)
        mutableStateOf(initModel ?: settings.provider(initProvider)?.models?.firstOrNull() ?: "")
    }
    var providerMenu by remember { mutableStateOf(false) }
    var selectedLinuxEnvId by remember(startEngine, settings.linuxEnvs, settings.agentProfiles) {
        val prof = settings.agentProfiles.firstOrNull { it.id == startEngine.id }
        mutableStateOf(prof?.defaultLinuxEnvId ?: settings.linuxEnvs.firstOrNull { it.isDefault }?.id ?: com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID)
    }
    var cwd by remember { mutableStateOf(initial.cwd) }
    var trust by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var arenaMode by remember { mutableStateOf(false) }
    var arenaAgents by remember(installedAgents) { mutableStateOf(installedAgents.take(2).toSet()) }
    var arenaPrompt by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val selectedProvider = settings.provider(providerId)
    val officialLabel = when (engine.id) {
        "codex" -> "OpenAI 官方"
        "claude" -> "Anthropic 官方"
        else -> "Agent 自带配置"
    }
    val external = LocalExternalTrees.current.externalDisplayPath(cwd.trim())
    val trusted = settings.claudeAlwaysTrust || cwd.trim() in settings.trustedProjects
    val selectableProviders = settings.allSelectableProviders()
    val needsKey = engine == EngineKind.CLAUDE && selectedProvider == null && !settings.hasClaudeKey && !settings.hasClaudeOauthToken && settings.claudeBaseUrl == null
    val needsModel = selectedProvider != null && !selectedProvider.id.startsWith(com.galiais.agent.engine.CustomProvider.GROUP_PREFIX) && model.isBlank() && engine.id in setOf("codex", "claude")

    GaliaisSheet(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("新建会话", style = SolTheme.typography.titleLarge, color = G.ink)

            if (installedAgents.size >= 2) {
                SegmentedPillBar(
                    options = listOf(false to "单个 Agent", true to "多个 Agent 对比"),
                    selected = arenaMode,
                    onSelect = { arenaMode = it },
                    enabled = !busy,
                )
            }

            AnimatedTabContent(
                targetState = arenaMode,
                tabOrder = listOf(false, true),
                modifier = Modifier.fillMaxWidth(),
                label = "newConvMode",
            ) { isArena ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (isArena) {
                        Text(
                            "选择至少 2 个 Agent 执行同一任务。它们共享工作目录，文件修改可能相互影响。",
                            style = SolTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            installedAgents.forEach { item ->
                                val picked = item in arenaAgents
                                AgentSelectableChip(
                                    engine = item,
                                    selected = picked,
                                    onClick = {
                                        arenaAgents = if (picked && arenaAgents.size > 1) arenaAgents - item else arenaAgents + item
                                    },
                                )
                            }
                        }
                        GaliaisTextField(
                            value = arenaPrompt,
                            onValueChange = { arenaPrompt = it },
                            label = { Text("任务描述") },
                            minLines = 2,
                            maxLines = 4,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        // Agent 选择（支持所有已安装的内置与第三方 Agent，统一带真实应用图标）
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            installedAgents.forEach { item ->
                                AgentSelectableChip(
                                    engine = item,
                                    selected = engine == item,
                                    onClick = {
                                        engine = item
                                        val nextProvider = settings.defaultProviderIdFor(item)
                                        providerId = nextProvider
                                        model = settings.defaultModelFor(item) ?: settings.provider(nextProvider)?.models?.firstOrNull() ?: ""
                                        settings.agentProfiles.firstOrNull { it.id == item.id }?.let { prof ->
                                            selectedLinuxEnvId = prof.defaultLinuxEnvId
                                        }
                                    },
                                )
                            }
                        }

                        // 服务商选择行（含启用的自定义服务商与路由组）
                        if (selectableProviders.isNotEmpty()) {
                            Box {
                                Surface(
                                    onClick = { providerMenu = true },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = D.shape(12.dp),
                                    color = G.surfaceSubtle,
                                    border = BorderStroke(D.borderWidth, G.border),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text("服务商", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                            Spacer(Modifier.height(2.dp))
                                            Text(
                                                selectedProvider?.let { "${it.name} · ${it.displayTypeBadge()}" } ?: officialLabel,
                                                style = SolTheme.typography.titleSmall,
                                                color = G.ink,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        SolIcon(GaliaisIcons.ChevronDown, contentDescription = "选择服务商", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                                    }
                                }
                                GaliaisDropdownMenu(expanded = providerMenu, onDismissRequest = { providerMenu = false }, matchAnchorWidth = true) {
                                    Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        GaliaisMenuRow(
                                            title = officialLabel,
                                            selected = providerId == null,
                                            onClick = {
                                                providerId = null
                                                model = settings.defaultModelFor(engine).takeIf { settings.defaultProviderIdFor(engine) == null } ?: ""
                                                providerMenu = false
                                            },
                                        )
                                        selectableProviders.forEach { p ->
                                            GaliaisMenuRow(
                                                title = p.name,
                                                subtitle = if (p.isRoutingGroup) "多服务商路由组" else p.displayTypeBadge(),
                                                selected = providerId == p.id,
                                                onClick = {
                                                    providerId = p.id
                                                    model = p.models.firstOrNull() ?: if (p.isRoutingGroup) "auto" else ""
                                                    providerMenu = false
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 模型选择与快速标签
                        if (selectedProvider != null) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                GaliaisTextField(
                                    value = model,
                                    onValueChange = { model = it.trim() },
                                    label = { Text("模型 ID") },
                                    singleLine = true,
                                    shape = D.fieldShape,
                                    colors = galiaisTextFieldColors(),
                                    textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (selectedProvider.models.isNotEmpty()) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        selectedProvider.models.forEach { m ->
                                            SelectableChip(text = m, selected = m == model, onClick = { model = m })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (external != null) {
                Text("默认 Linux 环境 · 原文件 · $external", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else if (settings.linuxEnvs.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("运行 Linux 环境", style = SolTheme.typography.labelMedium, color = G.inkMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        settings.linuxEnvs.forEach { env ->
                            SelectableChip(
                                text = env.name,
                                selected = selectedLinuxEnvId == env.id,
                                onClick = { selectedLinuxEnvId = env.id },
                            )
                        }
                    }
                }
            }

            // 项目工作目录（支持快捷切换已添加项目）
            if (settings.projects.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    settings.projects.forEach { proj ->
                        SelectableChip(
                            text = projectDisplayName(proj),
                            selected = cwd.trim().trimEnd('/').ifEmpty { "/" } == proj,
                            onClick = { cwd = proj },
                        )
                    }
                }
            }
            GaliaisTextField(
                value = cwd,
                onValueChange = { cwd = it },
                label = { Text("Linux 工作目录") },
                singleLine = true,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth(),
            )

            initial.referenceFile?.let { file ->
                TagPill("将在新会话中引用：@$file", fg = G.ink, bg = G.surfaceSubtle, border = G.border)
            }

            val includesClaude = if (arenaMode) EngineKind.CLAUDE in arenaAgents else engine == EngineKind.CLAUDE
            if (includesClaude && !trusted) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(D.shape(10.dp))
                        .background(G.surfaceSubtle)
                        .toggleable(value = trust, role = Role.Checkbox, onValueChange = { trust = it })
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    GaliaisCheckbox(trust)
                    Spacer(Modifier.width(10.dp))
                    Text("我信任此项目，允许 Claude Code 加载其中的配置与钩子", style = SolTheme.typography.bodySmall, color = G.ink)
                }
            }

            if (!arenaMode && needsKey) {
                Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.warningTint) {
                    Text(
                        "未检测到 Claude 凭据；若已在终端登录可直接创建，或在设置中配置凭据与服务商。",
                        color = G.warning,
                        style = SolTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
            if (!arenaMode && selectedProvider != null && !selectedProvider.isRoutingGroup && selectedProvider.authMode != ProviderAuthMode.NONE && !selectedProvider.hasApiKey) {
                Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.warningTint) {
                    Text(
                        "「${selectedProvider.name}」未设置 API Key，请前往「设置 → 服务商」补充。",
                        color = G.warning,
                        style = SolTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
            if (!arenaMode && needsModel) {
                Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.dangerTint) {
                    Text("请为自定义服务商选择或填写模型 ID。", color = G.danger, style = SolTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                }
            }
            if (busy) {
                GaliaisProgressBar(thin = false)
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryPillButton("取消", onClick = onDismiss, enabled = !busy)
                val cwdValid = cwd.trim().startsWith("/")
                val canCreate = if (arenaMode) {
                    cwdValid && arenaAgents.size >= 2 && arenaPrompt.isNotBlank() && (!includesClaude || trusted || trust)
                } else {
                    cwdValid && !needsModel && (!includesClaude || trusted || trust)
                }
                PrimaryPillButton(
                    text = if (arenaMode) "并行启动 · ${arenaAgents.size}" else "创建",
                    modifier = Modifier.weight(1f),
                    enabled = !busy && canCreate,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val path = cwd.trim().trimEnd('/').ifEmpty { "/" }
                                app.settings.addProject(path)
                                if (includesClaude && !trusted) app.settings.trust(path)
                                if (arenaMode) {
                                    val ordered = installedAgents.filter { it in arenaAgents }
                                    val keys = app.conversations.createArena(ordered, path, arenaPrompt)
                                    onCreated(keys.first())
                                } else {
                                    val created = app.conversations.create(
                                        engine,
                                        path,
                                        CreateOptions(
                                            providerId = providerId ?: "",
                                            model = model.trim().ifBlank { null },
                                        ),
                                    )
                                    val envId = if (external == null) selectedLinuxEnvId else com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID
                                    app.settings.setConversationLinuxEnvId(created.route, envId)
                                    onCreated(created)
                                }
                            } catch (error: Exception) {
                                app.conversations.notify("新建会话失败：${error.message}")
                                busy = false
                            }
                        }
                    },
                )
            }
        }
    }
}

fun relativeTime(millis: Long): String {
    val delta = (System.currentTimeMillis() - millis) / 1000
    return when {
        delta < 60 -> "刚刚"
        delta < 3600 -> "${delta / 60} 分钟前"
        delta < 86_400 -> "${delta / 3600} 小时前"
        delta < 86_400 * 30 -> "${delta / 86_400} 天前"
        else -> UiTimeFormat.formatDateIso(millis)
    }
}
