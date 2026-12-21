package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.debug.DebugAppPackageInfo
import com.galiais.agent.engine.debug.DebugCacheBucket
import com.galiais.agent.engine.debug.DebugNetworkResult
import com.galiais.agent.engine.debug.DebugTarget
import com.galiais.agent.engine.debug.DebugTargetKind
import com.galiais.agent.engine.debug.DebugWiretap
import kotlinx.coroutines.launch
import java.util.Locale

private val DebugSystemPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)

@Composable
internal fun DebugNetworkPanel(
    app: GaliaisApplication,
    target: DebugTarget,
    cache: DebugToolboxUiStateCache,
    initialInput: String,
    listState: LazyListState,
) {
    val scope = rememberCoroutineScope()
    var tool by remember { mutableStateOf("http") } // http | dns | tcp | tls
    var input by remember(initialInput) { mutableStateOf(initialInput.ifBlank { "https://api.openai.com" }) }
    var busy by remember { mutableStateOf(false) }
    val results = cache.networkResults

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = DebugSystemPadding,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "net-form") {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("网络与协议诊断 · ${target.title}", style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                    SegmentedPillBar(
                        options = listOf("http" to "HTTP", "dns" to "DNS", "tcp" to "TCP", "tls" to "TLS"),
                        selected = tool,
                        onSelect = { tool = it },
                        compact = true,
                    )
                    GaliaisTextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = { Text("输入 URL、域名或 host:port…") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPillButton(
                            text = if (busy) "探测中…" else "开始探测",
                            icon = GaliaisIcons.Globe,
                            enabled = !busy && input.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    val res = runCatching { app.debugToolbox.runNetworkTool(tool, input, target) }
                                        .getOrElse { err ->
                                            DebugNetworkResult(tool.uppercase(Locale.US), input, "未执行", false, 0L, summary = "异常：${err.message}")
                                        }
                                    cache.networkResults = listOf(res) + cache.networkResults.take(11)
                                    busy = false
                                }
                            },
                        )
                        CompactActionButton(
                            text = "服务商连通性",
                            icon = GaliaisIcons.Activity,
                            tonal = true,
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    val list = runCatching { app.debugToolbox.probeProviders(target) }.getOrDefault(emptyList())
                                    cache.networkResults = list + cache.networkResults.take(8)
                                    busy = false
                                }
                            },
                        )
                    }
                }
            }
        }
        if (results.isNotEmpty()) {
            item(key = "net-sec") { SectionLabel("探测记录 · ${results.size}") }
            itemsIndexed(results, key = { idx, r -> "net-$idx-${r.tool}-${r.target}-${r.totalMs}" }) { _, r ->
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TagPill(
                                text = if (r.ok) "成功" else "失败",
                                fg = if (r.ok) G.success else G.danger,
                                bg = if (r.ok) G.successTint else G.dangerTint,
                            )
                            Text("${r.tool} · ${r.summary}", style = SolTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                        }
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TagPill(r.originLabel)
                            r.dnsMs?.let { TagPill("DNS ${it}ms") }
                            r.tcpMs?.let { TagPill("TCP ${it}ms") }
                            r.tlsMs?.let { TagPill("TLS ${it}ms") }
                            r.ttfbMs?.let { TagPill("TTFB ${it}ms") }
                            TagPill("总计 ${r.totalMs}ms")
                        }
                        if (r.details.isNotBlank()) {
                            Text(r.details, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, lineHeight = 15.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DebugDeviceOsPanel(
    app: GaliaisApplication,
    target: DebugTarget,
    cache: DebugToolboxUiStateCache,
    listState: LazyListState,
    onOpenTerminal: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val subTabs = remember(target.kind) {
        when (target.kind) {
            DebugTargetKind.ANDROID_HOST -> listOf("floating" to "悬浮工具", "display" to "显示/ADB", "ui" to "UI 层级树", "apps" to "应用包", "props" to "getprop")
            DebugTargetKind.PC_AGENT -> listOf("os_info" to "系统深度", "ui" to "窗口/UI树", "cdp" to "浏览器 CDP", "containers" to "容器")
            DebugTargetKind.SSH_HOST -> listOf("os_info" to "系统深度", "containers" to "Docker/Podman")
            DebugTargetKind.LINUX_VM -> listOf("os_info" to "VM 工具链与环境")
        }
    }
    var sub by remember(target.kind) { mutableStateOf(subTabs.first().first) }
    var busy by remember { mutableStateOf(false) }
    var propQuery by remember { mutableStateOf("") }
    var appQuery by remember { mutableStateOf("") }
    var includeSystemApps by remember { mutableStateOf(false) }
    var cdpExpr by remember { mutableStateOf("document.title + ' | ' + location.href") }
    var stopPkgConfirm by remember { mutableStateOf<DebugAppPackageInfo?>(null) }
    var resetDisplayConfirm by remember { mutableStateOf(false) }

    val infoText = cache.deepInfoByTarget[target.id].orEmpty()
    val uiPair = cache.uiTreeByTarget[target.id]
    val uiHeader = uiPair?.first.orEmpty()
    val uiNodes = uiPair?.second.orEmpty()
    val containers = cache.containersByTarget[target.id].orEmpty()
    val cdpOutput = cache.cdpByTarget[target.id].orEmpty()

    fun loadSub(curTarget: DebugTarget = target, curSub: String = sub) {
        val reqId = curTarget.id
        scope.launch {
            busy = true
            runCatching {
                when (curSub) {
                    "display", "os_info" -> cache.deepInfoByTarget[reqId] = app.debugToolbox.inspectDeepInfo(curTarget)
                    "ui" -> cache.uiTreeByTarget[reqId] = app.debugToolbox.inspectUiTree(curTarget)
                    "props" -> cache.androidProps = app.debugToolbox.listAndroidProps("")
                    "apps" -> cache.androidApps = app.debugToolbox.listAndroidApps(includeSystemApps, "")
                    "containers" -> cache.containersByTarget[reqId] = app.debugToolbox.listContainers(curTarget)
                    "cdp" -> cache.cdpByTarget[reqId] = app.debugToolbox.runPcBrowserCdp(curTarget, "tabs")
                }
            }.onFailure { err ->
                val msg = "加载失败：${err.message}"
                if (curSub == "cdp") cache.cdpByTarget[reqId] = msg else cache.deepInfoByTarget[reqId] = msg
            }
            busy = false
        }
    }

    LaunchedEffect(target.id, sub) {
        val missing = when (sub) {
            "display", "os_info" -> cache.deepInfoByTarget[target.id] == null
            "ui" -> cache.uiTreeByTarget[target.id] == null
            "props" -> cache.androidProps.isEmpty()
            "apps" -> cache.androidApps.isEmpty()
            "containers" -> cache.containersByTarget[target.id] == null
            "cdp" -> cache.cdpByTarget[target.id] == null
            else -> false
        }
        if (missing) loadSub(target, sub)
    }

    val shownProps = remember(cache.androidProps, propQuery) {
        val q = propQuery.trim()
        if (q.isEmpty()) cache.androidProps else cache.androidProps.filter { it.key.contains(q, true) || it.value.contains(q, true) }
    }
    val shownApps = remember(cache.androidApps, appQuery) {
        val q = appQuery.trim()
        if (q.isEmpty()) cache.androidApps else cache.androidApps.filter { it.label.contains(q, true) || it.packageName.contains(q, true) }
    }

    val subTabIds = remember(subTabs) { subTabs.map { it.first } }
    val subTabSet = remember(subTabIds) { subTabIds.toSet() }
    Column(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (subTabs.size > 3) {
                        GaliaisScrollableTabBar(
                            options = subTabs,
                            selected = sub,
                            onSelect = { sub = it },
                        )
                    } else {
                        SegmentedPillBar(
                            options = subTabs,
                            selected = sub,
                            onSelect = { sub = it },
                            compact = true,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompactActionButton(text = if (busy) "读取中…" else "刷新", icon = GaliaisIcons.Refresh, enabled = !busy, onClick = { loadSub() })
                        if (target.kind == DebugTargetKind.LINUX_VM || target.kind == DebugTargetKind.SSH_HOST) {
                            CompactActionButton(text = "打开目标终端", icon = GaliaisIcons.Terminal, tonal = true, onClick = onOpenTerminal)
                        }
                        if (target.kind == DebugTargetKind.ANDROID_HOST && sub == "display" && target.privilege.canMutate) {
                            CompactActionButton(text = "还原分辨率/DPI", danger = true, onClick = { resetDisplayConfirm = true })
                        }
                    }
                }
            }
        }

        KeepAliveTabHost(
            activeTab = sub,
            validTabs = subTabSet,
            tabOrder = subTabIds,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { activeSub ->
            val subListState = if (activeSub == subTabs.first().first) listState else rememberLazyListState()
            LazyColumn(
                state = subListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (activeSub) {
                    "floating" -> {
                        item(key = "dev-floating-tools") {
                            DebugFloatingToolsCard(app = app)
                        }
                    }
                    "display", "os_info" -> {
                        item(key = "dev-info") {
                            CrispCard {
                                Text(
                                    text = infoText.ifBlank { if (busy) "正在采集系统信息…" else "暂无数据" },
                                    style = SolTextRole.CodeCaption.style(),
                                    color = G.ink,
                                    lineHeight = 16.sp,
                                )
                            }
                        }
                    }
                    "ui" -> {
                        if (uiHeader.isNotBlank()) {
                            item(key = "ui-header") {
                                CrispCard { Text(uiHeader, fontFamily = Mono, style = SolTheme.typography.bodySmall, color = G.accent) }
                            }
                        }
                        if (uiNodes.isEmpty()) {
                            item(key = "ui-empty") {
                                CrispCard { Text(if (busy) "正在读取界面层级…" else "未获取到 UI 节点", style = SolTheme.typography.bodySmall, color = G.inkMuted) }
                            }
                        } else {
                            itemsIndexed(uiNodes, key = { idx, n -> "ui-${n.index}-$idx" }) { _, n ->
                                CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                                    Text(
                                        text = "#${n.index} [${n.className}] ${n.text.ifBlank { n.desc }.ifBlank { "无文本" }} ${n.bounds}${if (n.clickable) " · 可点" else ""}",
                                        style = SolTextRole.CodeCaption.style(),
                                        color = if (n.clickable) G.ink else G.inkMuted,
                                    )
                                }
                            }
                        }
                    }
                    "props" -> {
                        item(key = "props-search") {
                            CrispCard {
                                GaliaisTextField(
                                    value = propQuery,
                                    onValueChange = { propQuery = it },
                                    placeholder = { Text("搜索系统属性") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        itemsIndexed(shownProps, key = { idx, p -> "prop-${p.key}-$idx" }) { _, p ->
                            CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(p.key, style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.SemiBold, color = G.accent)
                                    Text(p.value, style = SolTextRole.CodeCaption.style(), color = G.ink)
                                }
                            }
                        }
                    }
                    "apps" -> {
                        item(key = "apps-search") {
                            CrispCard {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    GaliaisTextField(
                                        value = appQuery,
                                        onValueChange = { appQuery = it },
                                        placeholder = { Text("按应用名或包名搜索…") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    SettingsToggleRow(
                                        title = "包含系统应用",
                                        subtitle = "默认仅显示第三方已装应用",
                                        checked = includeSystemApps,
                                        onCheckedChange = {
                                            includeSystemApps = it
                                            loadSub(target, "apps")
                                        },
                                    )
                                }
                            }
                        }
                        itemsIndexed(shownApps, key = { _, a -> "app-${a.packageName}" }) { _, a ->
                            CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f)) {
                                        Text("${a.label} · ${a.versionName}", style = SolTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                                        Text("${a.packageName} · uid=${a.uid}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (target.privilege.canMutate && a.packageName != app.packageName) {
                                        CompactActionButton(text = "强停", danger = true, onClick = { stopPkgConfirm = a })
                                    }
                                }
                            }
                        }
                    }
                    "containers" -> {
                        if (containers.isEmpty()) {
                            item(key = "ct-empty") {
                                CrispCard {
                                    Text(if (busy) "正在查询 Docker / Podman 容器…" else "未检测到容器或宿主机未安装 Docker/Podman", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                                }
                            }
                        } else {
                            itemsIndexed(containers, key = { idx, c -> "ct-${c.id}-$idx" }) { _, c ->
                                CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("${c.name} · ${c.id.take(12)}", fontFamily = Mono, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                                        Text("${c.image} · ${c.status}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                        if (c.ports.isNotBlank()) Text(c.ports, style = SolTextRole.CodeCaption.style(), color = G.accent)
                                    }
                                }
                            }
                        }
                    }
                    "cdp" -> {
                        item(key = "cdp-box") {
                            CrispCard {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        CompactActionButton(text = "标签页", onClick = {
                                            scope.launch {
                                                busy = true
                                                cache.cdpByTarget[target.id] = runCatching { app.debugToolbox.runPcBrowserCdp(target, "tabs") }.getOrElse { "失败：${it.message}" }
                                                busy = false
                                            }
                                        })
                                        CompactActionButton(text = "页面快照", onClick = {
                                            scope.launch {
                                                busy = true
                                                cache.cdpByTarget[target.id] = runCatching { app.debugToolbox.runPcBrowserCdp(target, "snapshot") }.getOrElse { "失败：${it.message}" }
                                                busy = false
                                            }
                                        })
                                    }
                                    GaliaisTextField(
                                        value = cdpExpr,
                                        onValueChange = { cdpExpr = it },
                                        placeholder = { Text("只读 JS 调试表达式…") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    CompactActionButton(text = "执行 Eval", icon = GaliaisIcons.Play, tonal = true, enabled = !busy, onClick = {
                                        scope.launch {
                                            busy = true
                                            cache.cdpByTarget[target.id] = runCatching { app.debugToolbox.runPcBrowserCdp(target, "eval", cdpExpr) }.getOrElse { "失败：${it.message}" }
                                            busy = false
                                        }
                                    })
                                    if (cdpOutput.isNotBlank()) {
                                        Hairline()
                                        Text(cdpOutput, style = SolTextRole.CodeCaption.style(), color = G.ink, lineHeight = 15.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    stopPkgConfirm?.let { pkg ->
        GaliaisAlertDialog(
            title = "强制停止应用",
            confirmText = "确认强停",
            dismissText = "取消",
            onConfirm = {
                stopPkgConfirm = null
                scope.launch {
                    runCatching { app.debugToolbox.forceStopAndroidApp(pkg.packageName) }
                        .onSuccess { app.conversations.notify(it) }
                        .onFailure { app.conversations.notify("强停失败：${it.message}") }
                }
            },
            onDismissRequest = { stopPkgConfirm = null },
        ) {
            Text("确定要强制停止 ${pkg.label} 吗？应用包名为 ${pkg.packageName}。", color = G.ink)
        }
    }

    if (resetDisplayConfirm) {
        GaliaisAlertDialog(
            title = "还原屏幕分辨率与 DPI",
            confirmText = "立即还原",
            dismissText = "取消",
            onConfirm = {
                resetDisplayConfirm = false
                scope.launch {
                    runCatching { app.debugToolbox.resetAndroidDisplay() }
                        .onSuccess { app.conversations.notify(it); loadSub() }
                        .onFailure { app.conversations.notify("还原失败：${it.message}") }
                }
            },
            onDismissRequest = { resetDisplayConfirm = false },
        ) {
            Text("将执行 wm size reset && wm density reset 恢复系统默认显示参数。", color = G.ink)
        }
    }
}

@Composable
internal fun DebugInternalsPanel(
    app: GaliaisApplication,
    target: DebugTarget,
    cache: DebugToolboxUiStateCache,
    listState: LazyListState,
    onOpenTerminal: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val settings by app.settings.state.collectAsState()
    val wiretapOn by DebugWiretap.enabledFlow.collectAsState()
    val wiretapEntries by DebugWiretap.entriesFlow.collectAsState()
    var filter by remember { mutableStateOf("") }
    var expandedSeq by remember { mutableStateOf<Long?>(null) }
    var clearConfirm by remember { mutableStateOf<DebugCacheBucket?>(null) }

    fun refreshCache() {
        scope.launch {
            cache.cacheBuckets = runCatching { app.debugToolbox.inspectCacheBuckets() }.getOrDefault(emptyList())
        }
    }

    LaunchedEffect(Unit) {
        if (cache.cacheBuckets.isEmpty()) refreshCache()
    }

    val shownWiretap = remember(wiretapEntries, filter) {
        val q = filter.trim()
        val list = if (q.isEmpty()) wiretapEntries else wiretapEntries.filter {
            it.method.contains(q, true) || it.channel.contains(q, true) || it.errorMessage.orEmpty().contains(q, true)
        }
        list.takeLast(60).asReversed()
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = DebugSystemPadding,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "int-wiretap-sec") { SectionLabel("Agent RPC 与 MCP 通信记录") }
        item(key = "int-wiretap-ctrl") {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SettingsToggleRow(
                        title = "开启实时 RPC 抓包录制",
                        subtitle = "最多保留 ${DebugWiretap.MAX_ENTRIES} 条记录，自动隐藏敏感字段",
                        checked = wiretapOn,
                        onCheckedChange = { DebugWiretap.setEnabled(it) },
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        GaliaisTextField(
                            value = filter,
                            onValueChange = { filter = it },
                            placeholder = { Text("按通道或方法名筛选") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        CompactActionButton(text = "清空", icon = GaliaisIcons.Trash, enabled = wiretapEntries.isNotEmpty(), onClick = { DebugWiretap.clear() })
                    }
                    if (shownWiretap.isEmpty()) {
                        Text(
                            text = if (wiretapOn) "抓包已开启，等待下一次 RPC 调用…" else "开启后捕获 Codex / Claude / Antigravity / MCP 协议耗时与报文",
                            style = SolTheme.typography.bodySmall,
                            color = G.inkMuted,
                        )
                    }
                }
            }
        }
        itemsIndexed(shownWiretap, key = { _, e -> "wt-${e.seq}" }) { _, e ->
            val expanded = expandedSeq == e.seq
            CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 9.dp)) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable { expandedSeq = if (expanded) null else e.seq },
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TagPill(
                            text = if (e.ok) "${e.durationMs}ms" else "ERR",
                            fg = if (e.ok) G.success else G.danger,
                            bg = if (e.ok) G.successTint else G.dangerTint,
                        )
                        Text("[${e.channel}] ${e.method}", fontFamily = Mono, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("#${e.seq}", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                    }
                    if (!e.errorMessage.isNullOrBlank()) {
                        Text(e.errorMessage, style = SolTextRole.CodeCaption.style(), color = G.danger)
                    }
                    if (expanded) {
                        if (e.requestSummary.isNotBlank()) {
                            Text("REQ: ${e.requestSummary}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                        }
                        if (e.responseSummary.isNotBlank()) {
                            Text("RES: ${e.responseSummary}", style = SolTextRole.CodeCaption.style(), color = G.ink)
                        }
                    }
                }
            }
        }

        item(key = "int-flags-sec") { SectionLabel("开发者快捷开关与目标终端") }
        item(key = "int-flags-card") {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SettingsToggleRow(
                        title = "应用内性能/电量浮窗 HUD",
                        subtitle = "显示净电流、温度、刷新率与内存角标",
                        checked = settings.debugHudEnabled,
                        onCheckedChange = app.settings::setDebugHudEnabled,
                    )
                    Hairline()
                    SettingsToggleRow(
                        title = "输入框阴影",
                        subtitle = "排查渲染性能或耗电时可临时关闭对比",
                        checked = settings.progressiveGlassChrome,
                        onCheckedChange = app.settings::setProgressiveGlassChrome,
                    )
                    Hairline()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Antigravity 传输驱动", style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                            Text("当前：${if (settings.antigravityTransport == "stream-json") "Headless · Stream-JSON" else "ACP"}", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                        }
                        CompactActionButton(
                            text = "ACP",
                            tonal = settings.antigravityTransport == "acp",
                            onClick = { app.settings.setAntigravityTransport("acp") },
                        )
                        CompactActionButton(
                            text = "Headless",
                            tonal = settings.antigravityTransport == "stream-json",
                            onClick = { app.settings.setAntigravityTransport("stream-json") },
                        )
                    }
                    Hairline()
                    PrimaryPillButton(
                        text = "打开 ${target.title} 调试终端",
                        icon = GaliaisIcons.Terminal,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenTerminal,
                    )
                }
            }
        }

        item(key = "int-cache-sec") { SectionLabel("本地缓存与存储桶") }
        itemsIndexed(cache.cacheBuckets, key = { _, b -> "cb-${b.id}" }) { _, b ->
            CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(b.label, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                        Text("${formatDebugBytes(b.bytes)} · ${b.fileCount} 个文件", fontFamily = Mono, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    }
                    if (b.clearable && b.bytes > 0L) {
                        CompactActionButton(text = "清理", danger = true, onClick = { clearConfirm = b })
                    }
                }
            }
        }
    }

    clearConfirm?.let { bucket ->
        GaliaisAlertDialog(
            title = "清理缓存：${bucket.label}",
            confirmText = "确认清理",
            dismissText = "取消",
            onConfirm = {
                clearConfirm = null
                scope.launch {
                    runCatching { app.debugToolbox.clearCacheBucket(bucket.id) }
                        .onSuccess { freed ->
                            app.conversations.notify("已释放 ${formatDebugBytes(freed)}")
                            refreshCache()
                        }
                        .onFailure { app.conversations.notify("清理失败：${it.message}") }
                }
            },
            onDismissRequest = { clearConfirm = null },
        ) {
            Text("将清理 ${bucket.label} 中的 ${bucket.fileCount} 个文件，共 ${formatDebugBytes(bucket.bytes)}。会话历史不受影响。", color = G.ink)
        }
    }
}

internal fun formatDebugBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(Locale.US, bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.1f KB".format(Locale.US, bytes / 1024.0)
    else -> "$bytes B"
}
