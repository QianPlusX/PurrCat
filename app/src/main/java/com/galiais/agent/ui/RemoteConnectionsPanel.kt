package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.DesktopDiscoverySnapshot
import com.galiais.agent.engine.DiscoveredDesktopItem
import com.galiais.agent.engine.EngineDiscoveryState
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ParsedRemoteQr
import com.galiais.agent.engine.RemoteControlDaemonState
import com.galiais.agent.engine.RemoteEndpointConfig
import com.galiais.agent.engine.RemoteEndpointKind
import com.galiais.agent.engine.RemoteQrParser
import com.galiais.agent.engine.DesktopProbe
import com.galiais.agent.engine.DesktopSavedException
import com.galiais.agent.engine.PcHostDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

// Pairing data stays in memory and goes only to the official Android client unless browser fallback is explicitly chosen.
internal fun officialDesktopIntent(url: String, forceBrowser: Boolean = false): Intent {
    val engine = requireNotNull(RemoteQrParser.officialWebService(url)) { "远控地址无效" }
    val target = Uri.parse(url)
    return Intent(Intent.ACTION_VIEW, target).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
        if (engine == "codex" && target.path?.trimEnd('/') == "/codex/pair") {
            require((RemoteQrParser.parse(url) as? ParsedRemoteQr.OpenWeb)?.webUrl == url)
            if (!forceBrowser) {
                setPackage("com.openai.chatgpt")
            } else {
                putExtras(Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) })
                putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
            }
        } else {
            // A browser-owned Custom Tab shares its sign-in state without giving the app access to cookies.
            putExtras(Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) })
            putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
        }
    }
}

internal fun buildDesktopWebReturnNotice(
    engine: String,
    wasCodexPair: Boolean,
    discovery: DesktopDiscoverySnapshot,
): String = when {
    engine == "codex" && wasCodexPair -> {
        val online = discovery.codex.items
            .filter { it.status.lowercase() !in setOf("offline", "disconnected", "instance_status_disconnected") }
            .mapNotNull { it.title.takeIf { title -> title.isNotBlank() } }
        if (online.isNotEmpty()) {
            "已发现在线电脑：${online.take(2).joinToString("、")}。ChatGPT 网页无法回传配对，请点「立即配置直连」。"
        } else {
            "ChatGPT 网页无法回传配对；应用内直连请点「立即配置直连」或使用 SSH。"
        }
    }
    engine == "claude" -> when {
        !discovery.claude.loggedIn -> "网页登录不与本机同步，请先在「去登录」登录同一账号后刷新。"
        discovery.claude.items.any { it.connectable } -> "发现 ${discovery.claude.items.count { it.connectable }} 个可直连 Claude 会话，点击下方「连接」。"
        else -> "未发现活跃 Claude 远程会话，请在电脑运行 claude remote-control 后刷新。"
    }
    engine == "antigravity" -> {
        val count = discovery.antigravity.items.size
        if (count > 0) "已发现 $count 台 Antigravity 电脑，可点「打开远控页」或「配置直连」。"
        else "未发现已登记电脑，请在电脑运行 agy remote-control start 后刷新，或通过 SSH 直连。"
    }
    else -> {
        if (discovery.codex.items.isNotEmpty()) "已刷新 Codex 电脑列表，应用内对话请点「配置直连」。"
        else "已刷新 Codex 列表，应用内对话请通过 WebSocket 或 SSH 直连。"
    }
}

/** 从设置和 Agent 管理进入桌面连接。 */
@Composable
fun DesktopConnectScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onNavigateAgent: (String) -> Unit,
    onOpenComputerUse: (() -> Unit)? = null,
    onOpenConversation: ((ConversationKey) -> Unit)? = null,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val state by app.remoteConnections.state.collectAsState()
    val scope = rememberCoroutineScope()
    SubPageScaffold(
        title = "连接桌面 Agent",
        onBack = onBack,
        snackbar = snackbar,
        loading = state.loading || state.discovery.loading,
        actions = {
            IconButton(
                enabled = runtime.ready && !state.discovery.loading,
                modifier = Modifier.size(38.dp),
                onClick = { scope.launch { app.remoteConnections.refresh() }; scope.launch { app.remoteConnections.discoverDesktops() } },
            ) {
                SolIcon(
                    GaliaisIcons.Refresh,
                    contentDescription = "刷新同账号桌面",
                    tint = if (runtime.ready && !state.discovery.loading) G.inkMuted else G.inkSubtle,
                    modifier = Modifier.size(18.dp),
                )
            }
        },
    ) {
        if (!runtime.ready) {
            CrispCard(background = G.surfaceSubtle, padding = PaddingValues(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("本地运行环境未启动", style = SolTheme.typography.titleSmall, color = G.ink)
                        Text("官方页面可直接打开。发现电脑和应用内连接需要启动运行环境。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    PrimaryPillButton("启动", onClick = app.runtime::start, enabled = runtime.bound && !runtime.busy)
                }
            }
        }
        RemoteConnectionsPanel(
            app = app,
            defaultCwd = settings.defaultCwd,
            runtimeReady = runtime.ready,
            onNavigateAgent = onNavigateAgent,
            onOpenConversation = onOpenConversation,
            onOpenComputerUse = onOpenComputerUse,
        )
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
fun RemoteConnectionsPanel(
    app: GaliaisApplication,
    defaultCwd: String,
    runtimeReady: Boolean,
    onNavigateAgent: ((String) -> Unit)? = null,
    onOpenComputerUse: (() -> Unit)? = null,
    onOpenConversation: ((ConversationKey) -> Unit)? = null,
) {
    val context = LocalContext.current
    val state by app.remoteConnections.state.collectAsState()
    val sshHosts by app.envSsh.sshHosts.collectAsState()
    val pcHosts by app.computerUse.hosts.collectAsState()
    val scope = rememberCoroutineScope()

    var desktop by remember { mutableStateOf<RemoteEndpointConfig?>(null) }
    desktop?.let { endpoint ->
        if (onOpenConversation != null) DesktopSessionSheet(
            app, endpoint, onDismiss = { desktop = null },
            onOpen = { key -> desktop = null; onOpenConversation(key) },
        )
    }
    var showPaste by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<RemoteEndpointConfig?>(null) }
    var savedPc by remember { mutableStateOf(false) }
    var pcDraft by remember { mutableStateOf<PcHostDraft?>(null) }
    var pendingAction by remember { mutableStateOf("") }
    var actionError by remember { mutableStateOf("") }
    var showScanner by remember { mutableStateOf(false) }
    var showAddDialog by remember { mutableStateOf(false) }
    var draftEndpoint by remember { mutableStateOf<RemoteEndpointConfig?>(null) }
    var showSshQuickDialog by remember { mutableStateOf(false) }
    var pendingWebAction by remember { mutableStateOf<ParsedRemoteQr.OpenWeb?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var showReverseDaemons by remember { mutableStateOf(false) }

    var awaitingReturn by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var returnNotice by remember { mutableStateOf<Pair<String, String>?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, runtimeReady) {
        val observer = LifecycleEventObserver { _, event ->
            val pending = awaitingReturn
            if (event == Lifecycle.Event.ON_RESUME && pending != null) {
                awaitingReturn = null
                val (eng, wasCodexPair) = pending
                if (runtimeReady) {
                    scope.launch {
                        app.remoteConnections.discoverDesktops()
                        val latest = app.remoteConnections.state.value.discovery
                        returnNotice = eng to buildDesktopWebReturnNotice(eng, wasCodexPair, latest)
                    }
                } else if (wasCodexPair) {
                    returnNotice = "codex" to "ChatGPT 网页无法回传配对；请先启动运行环境，再通过 WebSocket 或 SSH 直连。"
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(runtimeReady) {
        if (runtimeReady) {
            launch { app.remoteConnections.refresh() }
            if (pcHosts.isEmpty()) app.computerUse.refreshHostsAsync()
            if (System.currentTimeMillis() - state.discovery.refreshedAt > 60_000 || state.discovery.error.isNotBlank()) {
                launch { app.remoteConnections.discoverDesktops() }
            }
        }
    }
    LaunchedEffect(runtimeReady, showReverseDaemons) {
        if (runtimeReady && showReverseDaemons) {
            launch { app.remoteConnections.refreshControls() }
            app.runtime.events.collect { event ->
                when (event.method) {
                    "remote/controlStatus" -> app.remoteConnections.acceptControlStatus("antigravity", event.params)
                    "claude/remoteControlStatus" -> app.remoteConnections.acceptControlStatus("claude", event.params)
                }
            }
        }
    }

    fun perform(id: String, action: String, task: suspend () -> Unit) {
        if (busyId != null) return
        busyId = id
        pendingAction = action
        actionError = ""
        scope.launch {
            try { task() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { actionError = e.message ?: "操作失败，请重试" }
            finally { busyId = null; pendingAction = "" }
        }
    }

    fun acceptLink(raw: String) {
        when (val parsed = RemoteQrParser.parse(raw)) {
            is ParsedRemoteQr.UpsertEndpoint -> {
                check(runtimeReady) { "请先启动运行环境，再导入连接" }
                draftEndpoint = parsed.endpoint
                showAddDialog = true
            }
            is ParsedRemoteQr.OpenWeb -> pendingWebAction = parsed
            is ParsedRemoteQr.PcAgentHint -> {
                check(runtimeReady) { "请先启动运行环境，再导入电脑" }
                pcDraft = PcHostDraft.parsePairingJson(parsed.raw)
            }
        }
    }

    fun openCodexDirectDraft(preferredName: String = "", machineName: String = "", environmentId: String = "") {
        val onlineHost = state.discovery.codex.items.firstOrNull {
            it.status.lowercase() !in setOf("offline", "disconnected")
        }
        val lanIp = pcHosts.firstOrNull { it.transport == "lan" && it.address.isNotBlank() && it.address != "127.0.0.1" }?.address.orEmpty()
        val auth = RemoteQrParser.generateCodexDirectAuth()
        draftEndpoint = RemoteEndpointConfig(
            engine = "codex",
            kind = RemoteEndpointKind.CODEX_WS,
            name = preferredName.ifBlank { onlineHost?.title.orEmpty() }.ifBlank { "Codex 桌面" },
            url = if (lanIp.isNotBlank()) "ws://$lanIp:4500" else "",
            bearerToken = auth.token,
            machineName = machineName.ifBlank { onlineHost?.machineName.orEmpty() },
            environmentId = environmentId.ifBlank { onlineHost?.id.orEmpty() },
            localOnlyGuard = true,
        )
        showAddDialog = true
    }

    fun openExternalUrl(url: String, forceBrowser: Boolean = false) {
        val codexHome = url == "https://chatgpt.com/codex"
        val pairing = url.startsWith("https://chatgpt.com/codex/pair?")
        val engine = RemoteQrParser.officialWebService(url) ?: "codex"
        runCatching {
            val intent = if (codexHome && !forceBrowser) {
                context.packageManager.getLaunchIntentForPackage("com.openai.chatgpt")
                    ?: officialDesktopIntent(url, forceBrowser = true)
            } else officialDesktopIntent(url, forceBrowser = forceBrowser)
            context.startActivity(intent)
            awaitingReturn = engine to pairing
            returnNotice = null
        }.onFailure {
            // Platform exception messages may include the full QR payload.
            app.conversations.notify(if ((pairing || codexHome) && !forceBrowser) "未检测到可用 ChatGPT 应用，可改用浏览器打开" else "无法打开官方页面，请检查浏览器")
        }
    }

    fun copyCommand(cmd: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("desktop-command", cmd))
        app.conversations.notify("已复制命令")
    }

    val ready = runtimeReady && !state.tampered && state.loadError.isBlank()
    Column(verticalArrangement = Arrangement.spacedBy(D.space(12.dp))) {
        val idle = ready && busyId == null
        val activeCount = state.activeByEngine.size
        CrispCard(background = G.surface, padding = PaddingValues(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(40.dp).clip(D.shape(12.dp)).background(G.accentContainer), contentAlignment = Alignment.Center) {
                        SolIcon(GaliaisIcons.Monitor, contentDescription = null, tint = G.accent, modifier = Modifier.size(21.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(when {
                            !runtimeReady -> "等待运行环境"
                            state.tampered || state.loadError.isNotBlank() -> "连接配置不可用"
                            state.loading && state.endpoints.isEmpty() -> "正在读取连接"
                            activeCount > 0 -> "已选用 $activeCount 个桌面连接"
                            else -> "当前使用本机"
                        }, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                        Text("连接后可从会话首页继续使用。切换设备不会迁移已有会话。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton("扫码", icon = GaliaisIcons.QrCode, solid = true, enabled = busyId == null,
                        onClick = { showScanner = true }, modifier = Modifier.weight(1f))
                    SecondaryPillButton("粘贴", icon = GaliaisIcons.ClipboardPaste, enabled = busyId == null,
                        onClick = { showPaste = true }, modifier = Modifier.weight(1f))
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CompactActionButton("手动添加", icon = GaliaisIcons.Add, enabled = idle, onClick = {
                        draftEndpoint = null
                        showAddDialog = true
                    })
                    if (sshHosts.isNotEmpty()) {
                        CompactActionButton("SSH 快连", icon = GaliaisIcons.Terminal, enabled = idle, onClick = { showSshQuickDialog = true })
                    }
                    if (savedPc) Text("已添加到电脑操控", style = SolTheme.typography.bodySmall, color = G.success)
                    onOpenComputerUse?.let { open ->
                        CompactActionButton(
                            if (savedPc) "查看电脑" else "电脑操控",
                            icon = GaliaisIcons.Monitor, enabled = busyId == null,
                            onClick = { savedPc = false; open() },
                        )
                    }
                }
                val issue = when {
                    state.tampered -> "连接配置未通过签名校验，已停止使用。请恢复可信配置。"
                    state.loadError.isNotBlank() -> state.loadError
                    else -> actionError
                }
                if (issue.isNotBlank()) {
                    Text(issue.take(300), style = SolTheme.typography.bodySmall, color = G.danger)
                    if (runtimeReady && state.loadError.isNotBlank()) CompactActionButton("重试", onClick = { scope.launch { app.remoteConnections.refresh() } })
                }
            }
        }

        returnNotice?.let { (eng, message) ->
            WebReturnNoticeCard(
                engine = eng,
                message = message,
                canDirectConnect = idle && eng == "codex",
                canLoginClaude = eng == "claude" && !state.discovery.claude.loggedIn && onNavigateAgent != null,
                onDirectConnect = {
                    returnNotice = null
                    openCodexDirectDraft()
                },
                onLoginClaude = {
                    returnNotice = null
                    onNavigateAgent?.invoke("claude")
                },
                onDismiss = { returnNotice = null },
            )
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("同账号桌面", modifier = Modifier.weight(1f))
            CompactActionButton(if (state.discovery.loading) "正在发现" else "刷新列表",
                icon = GaliaisIcons.Refresh, enabled = runtimeReady && !state.discovery.loading,
                onClick = { scope.launch { app.remoteConnections.discoverDesktops() } })
        }
        if (state.discovery.error.isNotBlank()) {
            Text("刷新失败，以下为上次结果。${state.discovery.error}", color = G.warning, style = SolTheme.typography.bodySmall)
        }
        CrispCard(background = G.surface, padding = PaddingValues(0.dp)) {
            val engineSpecs = remember {
                listOf(
                    Triple("claude", "Claude Code", EngineKind.CLAUDE),
                    Triple("codex", "Codex", EngineKind.CODEX),
                    Triple("antigravity", "Antigravity", EngineKind.of("antigravity")),
                )
            }
            engineSpecs.forEachIndexed { idx, (engId, title, engineKind) ->
                val disc = state.discovery.forEngine(engId)
                val activeEp = state.activeEndpointFor(engId)
                EngineDiscoveryRow(
                    engId = engId,
                    title = title,
                    engineKind = engineKind,
                    discovery = disc,
                    activeEndpoint = activeEp,
                    runtimeReady = ready,
                    canDisconnect = ready,
                    busyId = busyId,
                    checking = state.discovery.refreshedAt == 0L,
                    onLogin = onNavigateAgent?.let { nav -> { nav(engId) } },
                    onCopySetup = ::copyCommand,
                    onOpenSessions = if (activeEp != null && onOpenConversation != null) ({ desktop = activeEp }) else null,
                    onConfigureDesktop = { item ->
                        if (engId == "codex") {
                            openCodexDirectDraft(preferredName = item.title, machineName = item.machineName, environmentId = item.id)
                        } else {
                            val method = if (engId == "claude") RemoteEndpointKind.CLAUDE_SSH else RemoteEndpointKind.ANTIGRAVITY_SSH
                            draftEndpoint = RemoteEndpointConfig(engine = engId, kind = method, name = item.title, machineName = item.machineName)
                            showAddDialog = true
                        }
                    },
                    onConnectItem = { item ->
                        perform(item.id, "连接") {
                            val saved = app.remoteConnections.connectDiscovered(item)
                            if (saved != null) desktop = saved
                        }
                    },
                    onOpenWeb = { openExternalUrl(it, forceBrowser = false) },
                    onOpenWebInBrowser = { openExternalUrl(it, forceBrowser = true) },
                    onDisconnectActive = {
                        activeEp?.let { perform(it.id, "切换") { app.remoteConnections.setActive(engId, null); app.conversations.refresh() } }
                    },
                )
                if (idx < engineSpecs.lastIndex) {
                    Hairline(Modifier.padding(start = 62.dp))
                }
            }
        }

        // Section 2: 已保存桌面端点
        SectionLabel("已保存连接 · ${state.endpoints.size}")
        if (state.endpoints.isEmpty()) {
            CrispCard(background = G.surface, padding = PaddingValues(horizontal = 14.dp, vertical = 14.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(D.shape(10.dp))
                            .background(G.surfaceSubtle),
                        contentAlignment = Alignment.Center,
                    ) {
                        SolIcon(GaliaisIcons.Monitor, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(18.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("暂无已保存的连接", style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                        Text(
                            "可扫码、粘贴链接或手动添加。",
                            style = SolTheme.typography.labelSmall,
                            color = G.inkMuted,
                        )
                    }
                }
            }
        } else {
            state.endpoints.sortedByDescending { state.activeByEngine[it.engine] == it.id }.forEach { ep ->
                val isActive = state.activeByEngine[ep.engine] == ep.id
                androidx.compose.runtime.key(ep.id) {
                    SavedEndpointCard(
                        ep = ep, isActive = isActive, runtimeReady = ready,
                        busyId = busyId, action = pendingAction, probe = state.probes[ep.id],
                        onOpenSessions = if (state.activeEndpointFor(ep.engine) == ep && onOpenConversation != null) ({ desktop = ep }) else null,
                        onToggleActive = {
                            perform(ep.id, "切换") {
                                app.remoteConnections.setActive(ep.engine, if (isActive) null else ep.id)
                                if (isActive) app.conversations.refresh() else desktop = ep
                            }
                        },
                        onTest = { perform(ep.id, "测试") { app.remoteConnections.testEndpoint(ep.id) } },
                        onOpenWeb = ep.webUrl.takeIf { RemoteQrParser.officialWebService(it) == ep.engine }?.let { u -> { openExternalUrl(u) } },
                        onEdit = { draftEndpoint = ep; showAddDialog = true },
                        onDelete = { pendingDelete = ep },
                    )
                }
            }
        }

        // Section 3: 折叠区 — 高级：反向远控本机（电脑连手机）
        ReverseRemoteControlSection(
            expanded = showReverseDaemons,
            onToggleExpand = { showReverseDaemons = !showReverseDaemons },
            claudeDaemon = state.claudeRemoteControl,
            antigravityDaemon = state.antigravityRemoteControl,
            runtimeReady = runtimeReady && busyId == null,
            onToggleDaemon = { engine, start ->
                perform(engine, "远控") {
                    if (start) app.remoteConnections.startRemoteControl(engine, defaultCwd)
                    else app.remoteConnections.stopRemoteControl(engine)
                }
            },
        )
    }

    pendingDelete?.let { ep ->
        val active = state.activeByEngine[ep.engine] == ep.id
        GaliaisConfirmDialog(
            title = "删除桌面连接",
            message = if (active) "确认切回本机并删除「${ep.name}」？" else "确认删除「${ep.name}」？",
            confirmText = if (active) "切回并删除" else "删除", danger = true,
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                perform(ep.id, "删除") { app.remoteConnections.remove(ep.id) }
            },
        )
    }

    if (showScanner) {
        QrScannerDialog(
            onDismiss = { showScanner = false },
            onScanned = { raw ->
                showScanner = false
                runCatching { acceptLink(raw) }.onFailure { actionError = it.message ?: "无法识别二维码" }
            },
        )
    }
    if (showPaste) {
        PasteImportSheet(app, title = "粘贴桌面连接", subtitle = "支持桌面链接、会话 ID 和配对 JSON",
            placeholder = "粘贴连接信息", confirmLabel = "下一步", onDismiss = { showPaste = false },
            onImport = { raw -> runCatching { acceptLink(raw) }.exceptionOrNull()?.let { it.message ?: "请检查连接信息" } })
    }
    pcDraft?.let { draft ->
        PcHostEditorSheet(app, initial = null, prefillDraft = draft, sshAliases = sshHosts.map { it.alias },
            onDismiss = { pcDraft = null },
            onSave = { host, _ ->
                app.computerUse.saveHost(host, isUpdate = false)
                savedPc = true
            },
        )
    }

    if (showAddDialog) {
        AddRemoteEndpointDialog(
            initial = draftEndpoint,
            pcHosts = pcHosts,
            onCopyCommand = ::copyCommand,
            onDismiss = { showAddDialog = false; draftEndpoint = null },
            onSave = { cfg, active, clear ->
                actionError = ""
                try {
                    val saved = app.remoteConnections.upsert(cfg, setActive = active, clearToken = clear)
                    if (active) desktop = saved else app.conversations.notify("已保存桌面连接")
                } catch (e: DesktopSavedException) {
                    actionError = e.message.orEmpty()
                }
            },
        )
    }

    if (showSshQuickDialog) {
        QuickSshDesktopDialog(
            hosts = sshHosts,
            onDismiss = { showSshQuickDialog = false },
            onCreate = { cfg ->
                showSshQuickDialog = false
                draftEndpoint = cfg
                showAddDialog = true
            },
        )
    }

    pendingWebAction?.let { webAction ->
        QrParsedActionDialog(
            parsed = webAction,
            onDismiss = { pendingWebAction = null },
            onOpenBrowser = { url ->
                pendingWebAction = null
                openExternalUrl(url, forceBrowser = false)
            },
            onOpenWebFallback = { url ->
                pendingWebAction = null
                openExternalUrl(url, forceBrowser = true)
            },
            onDirectConnect = if (webAction.engine == "codex" && ready) ({
                pendingWebAction = null
                openCodexDirectDraft()
            }) else null,
        )
    }
}

@Composable
private fun WebReturnNoticeCard(
    engine: String,
    message: String,
    canDirectConnect: Boolean,
    canLoginClaude: Boolean,
    onDirectConnect: () -> Unit,
    onLoginClaude: () -> Unit,
    onDismiss: () -> Unit,
) {
    CrispCard(background = G.accentContainer.copy(alpha = 0.24f), borderColor = G.accent.copy(alpha = 0.45f), padding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(message, style = SolTheme.typography.bodySmall, color = G.ink)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (canDirectConnect) {
                    CompactActionButton("立即配置直连", primary = true, onClick = onDirectConnect)
                }
                if (canLoginClaude) {
                    CompactActionButton("去登录 Claude", primary = true, onClick = onLoginClaude)
                }
                CompactActionButton("知道了", onClick = onDismiss)
            }
        }
    }
}

@Composable
internal fun EngineDiscoveryRow(
    engId: String,
    title: String,
    engineKind: EngineKind,
    discovery: EngineDiscoveryState,
    activeEndpoint: RemoteEndpointConfig?,
    runtimeReady: Boolean,
    busyId: String?,
    checking: Boolean,
    onLogin: (() -> Unit)?,
    onCopySetup: (String) -> Unit,
    onConnectItem: (DiscoveredDesktopItem) -> Unit,
    onOpenWeb: (String) -> Unit,
    onDisconnectActive: () -> Unit,
    canDisconnect: Boolean = runtimeReady,
    onOpenWebInBrowser: (String) -> Unit = onOpenWeb,
    onConfigureDesktop: ((DiscoveredDesktopItem) -> Unit)? = null,
    onOpenSessions: (() -> Unit)? = null,
) {
    var showGuide by remember { mutableStateOf(false) }
    var limit by remember(discovery.items) { mutableStateOf(6) }
    val accent = agentAccent(engineKind)
    val tint = agentTint(engineKind)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AgentAppIcon(engine = engineKind, size = 36.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        title,
                        style = SolTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (activeEndpoint != null) {
                        TagPill("已选用", fg = G.accent, bg = G.accentContainer)
                    } else if (checking) {
                        TagPill("待查询", fg = G.inkMuted, bg = G.surfaceSubtle)
                    } else if (discovery.loggedIn) {
                        TagPill(
                            if (discovery.expired) "待刷新" else "已登录",
                            fg = if (discovery.expired) G.warning else accent,
                            bg = if (discovery.expired) G.warningTint else tint,
                        )
                    } else {
                        TagPill("未登录", fg = G.inkMuted, bg = G.surfaceSubtle)
                    }
                }
                val accountLine = when {
                    activeEndpoint != null -> activeEndpoint.name
                    checking -> "尚未获取账号状态"
                    discovery.expired -> "登录已过期，请重新登录"
                    discovery.loggedIn && discovery.email.isNotBlank() -> buildString {
                        append(discovery.email)
                        if (discovery.plan.isNotBlank()) append(" · ${discovery.plan}")
                    }
                    discovery.hasApiKeyOnly -> "仅 API Key，同账号发现需登录官方账号"
                    discovery.loggedIn -> "已登录官方账号"
                    else -> "登录后刷新电脑列表"
                }
                Text(
                    accountLine,
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (activeEndpoint != null) {
                CompactActionButton(
                    text = "切回本机",
                    enabled = canDisconnect && busyId == null,
                    onClick = onDisconnectActive,
                )
            } else if (!checking && (!discovery.loggedIn || discovery.expired) && onLogin != null) {
                CompactActionButton(
                    text = "去登录",
                    tonal = true,
                    onClick = onLogin,
                )
            }
        }

        val official = when (engId) {
            "antigravity" -> "打开控制台" to "https://antigravity.google.com"
            "codex" -> "打开 ChatGPT" to "https://chatgpt.com/codex"
            else -> "打开 Claude" to "https://claude.ai/code"
        }
        val hint = when (engId) {
            "codex" -> "扫码配对后在 ChatGPT 使用。应用内会话请连接 WebSocket 或 SSH。"
            "antigravity" -> "官方远控请在控制台选择电脑。应用内会话请连接 SSH。"
            else -> "可在应用内连接远程会话，也可打开官方页面。"
        }
        Column(Modifier.padding(start = 48.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(hint, style = SolTheme.typography.labelSmall, color = G.inkMuted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (activeEndpoint != null && onOpenSessions != null) {
                    CompactActionButton("打开会话", primary = true, enabled = canDisconnect && busyId == null, onClick = onOpenSessions)
                }
                CompactActionButton(official.first, icon = GaliaisIcons.ExternalLink, tonal = true,
                    onClick = { onOpenWeb(official.second) })
                if (engId == "codex") {
                    CompactActionButton("浏览器打开", onClick = { onOpenWebInBrowser(official.second) })
                }
                if (discovery.setupCommand.isNotBlank()) {
                    CompactActionButton(if (showGuide) "收起指引" else "电脑端设置", onClick = { showGuide = !showGuide })
                }
            }
        }
        if (discovery.error.isNotBlank()) {
            Text(
                discovery.error,
                style = SolTheme.typography.labelSmall,
                color = G.danger,
                modifier = Modifier.padding(start = 48.dp),
            )
        }

        if (discovery.items.isNotEmpty()) {
            Column(
                modifier = Modifier.padding(start = 48.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                discovery.items.take(limit).forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(D.shape(10.dp))
                            .background(G.surfaceSubtle)
                            .border(0.75.dp, G.border, D.shape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                item.title,
                                style = SolTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val meta = listOfNotNull(
                                when (item.status.lowercase()) {
                                    "online", "connected", "instance_status_connected" -> "在线"
                                    "offline", "disconnected", "instance_status_disconnected" -> "离线"
                                    "idle", "instance_status_idle" -> "空闲"
                                    "busy", "running", "instance_status_busy", "instance_status_running" -> "运行中"
                                    "enrolled" -> "已登记"
                                    "unknown", "instance_status_unspecified" -> "状态未知"
                                    else -> item.status.takeIf { it.isNotBlank() }
                                },
                                item.machineName.takeIf { it.isNotBlank() && it != item.title },
                                item.repo.takeIf { it.isNotBlank() },
                            ).joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(meta, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        val hasSpecificWebUrl = item.webUrl != official.second && RemoteQrParser.officialWebService(item.webUrl) == item.engine
                        if (item.connectable && !discovery.expired) {
                            CompactActionButton(
                                text = if (busyId == item.id) "连接中…" else "连接",
                                primary = true,
                                enabled = runtimeReady && busyId == null,
                                onClick = { onConnectItem(item) },
                            )
                        } else if (!item.connectable && engId != "claude" && onConfigureDesktop != null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (hasSpecificWebUrl) {
                                    CompactActionButton("远控页", onClick = { onOpenWeb(item.webUrl) })
                                }
                                CompactActionButton(
                                    text = "配置直连", tonal = true, enabled = runtimeReady && busyId == null,
                                    onClick = { onConfigureDesktop(item) },
                                )
                            }
                        } else if (hasSpecificWebUrl) {
                            CompactActionButton(
                                text = "打开远控页",
                                tonal = true,
                                onClick = { onOpenWeb(item.webUrl) },
                            )
                        }
                    }
                }
                if (discovery.items.size > limit) {
                    CompactActionButton("显示更多 · 剩余 ${discovery.items.size - limit}", onClick = { limit += 6 })
                } else if (limit > 6) {
                    CompactActionButton("收起列表", onClick = { limit = 6 })
                }
            }
        }

        AnimatedExpandable(expanded = showGuide && discovery.setupCommand.isNotBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 48.dp, top = 2.dp)
                    .clip(D.shape(10.dp))
                    .background(G.surfaceSubtle)
                    .border(0.75.dp, G.border, D.shape(10.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (discovery.setupHint.isNotBlank()) {
                    Text(discovery.setupHint, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        discovery.setupCommand,
                        style = SolTextRole.CodeCaption.style(),
                        color = G.ink,
                        modifier = Modifier.weight(1f),
                    )
                    CompactActionButton("复制", onClick = { onCopySetup(discovery.setupCommand) })
                }
                if (engId == "codex") {
                    CompactActionButton("复制 USB 直连命令", onClick = { onCopySetup(RemoteQrParser.codexUsbCommand()) })
                }
            }
        }
    }
}

@Composable
internal fun SavedEndpointCard(
    ep: RemoteEndpointConfig,
    isActive: Boolean,
    runtimeReady: Boolean,
    busyId: String?,
    action: String,
    probe: DesktopProbe?,
    onEdit: () -> Unit,
    onToggleActive: () -> Unit,
    onTest: () -> Unit,
    onOpenWeb: (() -> Unit)?,
    onDelete: () -> Unit,
    onOpenSessions: (() -> Unit)? = null,
) {
    CrispCard(background = G.surface, padding = PaddingValues(13.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AgentAppIcon(engine = EngineKind.of(ep.engine), size = 32.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(ep.name, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(ep.kind.label, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                }
                if (isActive) TagPill("当前配置", fg = G.accent, bg = G.accentContainer)
                else if (!ep.kind.executable) TagPill("仅资料", fg = G.inkMuted, bg = G.surfaceSubtle)
            }
            val targetDesc = when (ep.kind) {
                RemoteEndpointKind.CODEX_WS -> buildString {
                    append(ep.url.substringBefore('?').substringBefore('#'))
                    if (ep.hasToken) append(" · 已配置令牌")
                }
                RemoteEndpointKind.CODEX_DAEMON -> ep.socketPath.ifBlank { "~/.codex/app-server-control/app-server-control.sock" }
                RemoteEndpointKind.CLAUDE_CCR -> buildString {
                    append(ep.sessionId)
                    append(if (ep.hasToken) " · 自定义 Token" else " · 复用已登录账号")
                }
                RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST -> "短指纹：${ep.desktopHostFingerprint.ifBlank { "未校验" }}"
                else -> listOfNotNull(
                    ep.sshHost.takeIf { it.isNotBlank() }?.let { host ->
                        ep.sshUser.takeIf { it.isNotBlank() }?.let { "$it@" }.orEmpty() + host + if (ep.sshPort == 22) "" else ":${ep.sshPort}"
                    },
                    ep.remoteCwd.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
            }
            if (targetDesc.isNotBlank()) {
                Text(targetDesc, style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
            }
            if (probe != null) {
                Text("${if (probe.ok) "检测可达" else "检测失败"} · ${UiTimeFormat.formatMonthDayTimeSec(probe.checkedAt)} · ${probe.detail.take(220)}",
                    style = SolTheme.typography.bodySmall, color = if (probe.ok) G.success else G.danger)
            }
            val idle = runtimeReady && busyId == null
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (ep.kind.executable) {
                    if (isActive && onOpenSessions != null) {
                        CompactActionButton("打开会话", primary = true, enabled = idle, onClick = onOpenSessions)
                    }
                    CompactActionButton(
                        text = when {
                            busyId == ep.id && action == "切换" -> "切换中"
                            isActive -> "切回本机"
                            else -> "连接"
                        },
                        primary = !isActive, enabled = idle, onClick = onToggleActive,
                    )
                    CompactActionButton(
                        text = if (busyId == ep.id && action == "测试") "测试中" else "测试连接",
                        enabled = idle, onClick = onTest,
                    )
                    if (!isActive) CompactActionButton("编辑", enabled = idle, onClick = onEdit)
                }
                onOpenWeb?.let { open -> CompactActionButton("打开网页", onClick = open) }
                CompactActionButton(if (busyId == ep.id && action == "删除") "删除中" else "删除",
                    danger = true, enabled = idle, onClick = onDelete)
            }
        }
    }
}

@Composable
private fun ReverseRemoteControlSection(
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    claudeDaemon: RemoteControlDaemonState,
    antigravityDaemon: RemoteControlDaemonState,
    runtimeReady: Boolean,
    onToggleDaemon: (String, Boolean) -> Unit,
) {
    val runningCount = listOf(claudeDaemon, antigravityDaemon).count { it.running }
    CrispCard(background = G.surface, padding = PaddingValues(0.dp)) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("允许电脑远程控制手机", style = SolTheme.typography.titleSmall, fontWeight = FontWeight.Medium, color = G.ink)
                        if (runningCount > 0) TagPill("$runningCount 运行中", fg = G.success, bg = G.successTint)
                    }
                    Text("通过官方远控服务访问手机上的 Agent 会话", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                }
                AnimatedChevron(expanded = expanded, tint = G.inkMuted, size = 16.dp)
            }
            AnimatedExpandable(expanded = expanded) {
                Column {
                    Hairline()
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        RemoteControlRow(
                            title = "Claude Code Remote",
                            daemon = claudeDaemon,
                            enabled = runtimeReady,
                            onToggle = { onToggleDaemon("claude", it) },
                        )
                        Hairline()
                        RemoteControlRow(
                            title = "Antigravity Remote Control",
                            daemon = antigravityDaemon,
                            enabled = runtimeReady,
                            onToggle = { onToggleDaemon("antigravity", it) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteControlRow(
    title: String,
    daemon: RemoteControlDaemonState,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = G.ink)
                val sub = buildString {
                    append(when {
                    daemon.status == "error" || daemon.status.startsWith("exited") -> "启动失败，请检查安装与登录状态"
                    !daemon.running -> "未启动"
                    daemon.status == "starting" -> "正在启动"
                    else -> "运行中"
                })
                    if (daemon.running && daemon.sessionId.isNotBlank()) append(" · ${daemon.sessionId}")
                    if (daemon.running && daemon.bridgeUrl.isNotBlank()) append("\n${daemon.bridgeUrl.substringBefore('?').substringBefore('#')}")
                }
                Text(sub, style = SolTextRole.CodeCaption.style(), color = if (daemon.running) G.success else G.inkMuted)
            }
            CompactActionButton(
                text = if (daemon.running) "停止" else "启动",
                tonal = !daemon.running,
                danger = daemon.running,
                enabled = enabled,
                onClick = { onToggle(!daemon.running) },
            )
        }
        if (daemon.running && RemoteQrParser.officialWebService(daemon.bridgeUrl) == daemon.engine) {
            QrCodeImageCard(
                content = daemon.bridgeUrl,
                caption = "使用其他设备扫码连接此会话",
            )
        }
    }
}
