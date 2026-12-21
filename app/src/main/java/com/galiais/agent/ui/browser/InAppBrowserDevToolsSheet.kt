package com.galiais.agent.ui.browser

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.browser.BrowserTab
import com.galiais.agent.engine.browser.InAppBrowserEngine
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.CrispCard
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolEmptyState
import com.galiais.agent.ui.ds.SolIconButton
import com.galiais.agent.ui.ds.SolSegmentItem
import com.galiais.agent.ui.ds.SolSegmentedControl
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolSurface
import com.galiais.agent.ui.ds.SolSurfaceRole
import com.galiais.agent.ui.ds.SolTextInput
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 底部非阻塞开发者工具抽屉（采用 PurrCat `D.sheetShape` + `SolSegmentedControl` + `SolSurfaceRole.Code`）：
 * 集成 Console (+ 实时 JS REPL)、Network (凭据脱敏请求日志)、WebMCP 站点工具检视器与 Codex AX 无障碍树。
 */
@Composable
internal fun InAppBrowserDevToolsDrawer(
    engine: InAppBrowserEngine,
    tab: BrowserTab,
    onClose: () -> Unit,
    drawerHeight: Dp = 288.dp,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    var activeSection by remember { mutableIntStateOf(0) } // 0=Console, 1=Network, 2=WebMCP, 3=AX
    var consoleFilter by remember(tab.id) { mutableStateOf("all") }
    var jsInput by remember(tab.id) { mutableStateOf("") }
    var jsOutput by remember(tab.id) { mutableStateOf<String?>(null) }
    var expandedNetworkId by remember(tab.id) { mutableStateOf<String?>(null) }
    var webMcpArgsMap by remember(tab.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var webMcpResult by remember(tab.id) { mutableStateOf<String?>(null) }
    var axBusy by remember(tab.id) { mutableStateOf(false) }

    val errCount = remember(tab.consoleLogs) { tab.consoleLogs.count { it.level.equals("error", true) } }
    val sections = remember(errCount, tab.consoleLogs.size, tab.networkLogs.size, tab.webMcpTools.size) {
        listOf(
            SolSegmentItem(0, "Console", badge = if (errCount > 0) "$errCount" else tab.consoleLogs.size.takeIf { it > 0 }?.toString()),
            SolSegmentItem(1, "Network", badge = tab.networkLogs.size.takeIf { it > 0 }?.toString()),
            SolSegmentItem(2, "WebMCP", badge = tab.webMcpTools.size.takeIf { it > 0 }?.toString()),
            SolSegmentItem(3, "AX 树"),
        )
    }

    fun runRepl() {
        val code = jsInput.trim()
        if (code.isEmpty()) return
        scope.launch {
            try {
                val res = engine.evaluateJs(tab.id, code)
                jsOutput = if (res.optBoolean("ok", false)) res.opt("value")?.toString() ?: "undefined"
                else "Error: ${res.optString("error")}"
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                jsOutput = "Error: ${e.message ?: "执行失败"}"
            }
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth().height(drawerHeight),
        shape = D.sheetShape,
        color = G.surface,
        border = BorderStroke(D.hairline, G.border),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(top = 7.dp, bottom = 3.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .width(30.dp)
                        .height(3.5.dp)
                        .clip(CircleShape)
                        .background(G.borderStrong.copy(alpha = 0.48f)),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 6.dp, top = 2.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SolSegmentedControl(
                    items = sections,
                    selected = activeSection,
                    onSelect = { activeSection = it },
                    scrollable = true,
                    modifier = Modifier.weight(1f),
                )
                SolIconButton(
                    icon = GaliaisIcons.Close,
                    contentDescription = "关闭开发者工具",
                    size = SolSize.Sm,
                    onClick = onClose,
                )
            }
            Hairline()

            when (activeSection) {
                0 -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf("all" to "全部", "error" to "错误", "warn" to "警告", "log" to "日志").forEach { (k, lbl) ->
                            val active = consoleFilter == k
                            TagPill(
                                text = lbl,
                                fg = if (active) G.onAccent else G.inkMuted,
                                bg = if (active) G.accent else G.surfaceSubtle,
                                onClick = { consoleFilter = k },
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        CompactActionButton("清空", ghost = true, onClick = { engine.clearConsoleLogs(tab.id); jsOutput = null })
                    }
                    val logs = remember(tab.consoleLogs, consoleFilter) {
                        if (consoleFilter == "all") tab.consoleLogs
                        else tab.consoleLogs.filter { it.level.equals(consoleFilter, true) }
                    }
                    SolSurface(
                        role = SolSurfaceRole.Code,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        if (logs.isEmpty() && jsOutput == null) {
                            Text("暂无控制台日志，可在下方直接运行 JS 表达式", style = SolTextRole.CodeCaption.style(), color = G.codeMuted)
                        } else {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (jsOutput != null) {
                                    item("js-out") {
                                        Text("⇒ $jsOutput", style = SolTextRole.Code.style(), color = G.codeAccent)
                                    }
                                }
                                items(logs.asReversed(), key = { it.id }) { entry ->
                                    val c = when (entry.level.lowercase()) {
                                        "error" -> G.codeDanger
                                        "warn" -> G.warning
                                        else -> G.codeInk
                                    }
                                    Text("[${entry.level}] ${entry.message}", style = SolTextRole.CodeCaption.style(), color = c)
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SolTextInput(
                            value = jsInput,
                            onValueChange = { jsInput = it },
                            placeholder = "document.title / JS 表达式",
                            monospace = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { runRepl() }),
                            modifier = Modifier.weight(1f),
                        )
                        SolButton(
                            text = "执行",
                            size = SolSize.Sm,
                            enabled = jsInput.isNotBlank(),
                            onClick = ::runRepl,
                        )
                    }
                }
                1 -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("自动脱敏 Authorization / Cookie 等敏感请求头", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                        CompactActionButton("清空", ghost = true, onClick = { engine.clearNetworkLogs(tab.id) })
                    }
                    if (tab.networkLogs.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            SolEmptyState(title = "暂无网络请求", description = "网页发起的 fetch / XHR 请求将实时记录在此", icon = GaliaisIcons.Globe)
                        }
                    } else {
                        val reversed = remember(tab.networkLogs) { tab.networkLogs.asReversed() }
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
                            contentPadding = PaddingValues(bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            itemsIndexed(reversed, key = { _, r -> r.id }) { idx, req ->
                                val expanded = expandedNetworkId == req.id
                                val statusColor = when {
                                    req.status in 200..299 -> G.success
                                    req.status in 300..399 -> G.accent
                                    else -> G.danger
                                }
                                val statusBg = when {
                                    req.status in 200..299 -> G.successTint
                                    req.status in 300..399 -> G.accentContainer
                                    else -> G.dangerTint
                                }
                                CrispCard(
                                    groupPosition = browserGroupPos(idx, reversed.size),
                                    padding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    onClick = { expandedNetworkId = if (expanded) null else req.id },
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TagPill("${req.method} ${if (req.status > 0) req.status else "ERR"}", fg = statusColor, bg = statusBg)
                                            Text(
                                                req.url,
                                                style = SolTextRole.CodeCaption.style(),
                                                color = G.ink,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text("${req.durationMs}ms", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                        }
                                        if (expanded) {
                                            if (req.error.isNotBlank()) {
                                                Text("错误：${req.error}", style = SolTextRole.CodeCaption.style(), color = G.danger)
                                            }
                                            req.requestHeaders.forEach { (k, v) ->
                                                Text("$k: $v", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                2 -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "网页 WebMCP 工具（navigator.modelContext / toolname）",
                            style = SolTheme.typography.labelSmall,
                            color = G.inkMuted,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        CompactActionButton("重扫", icon = GaliaisIcons.Refresh, ghost = true, onClick = {
                            scope.launch {
                                try {
                                    engine.execRuntime(tab.id, "webmcp_list", JSONObject())
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    webMcpResult = "扫描失败：${e.message ?: "未知错误"}"
                                }
                            }
                        })
                    }
                    if (tab.webMcpTools.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            SolEmptyState(title = "未发现 WebMCP 工具", description = "当前网页尚未通过 navigator.modelContext 或表单 toolname 注册工具", icon = GaliaisIcons.Sparkles)
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
                            contentPadding = PaddingValues(bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            webMcpResult?.let { resultText ->
                                item("webmcp-res") {
                                    SolSurface(role = SolSurfaceRole.Code, contentPadding = PaddingValues(10.dp)) {
                                        Text(resultText, style = SolTextRole.CodeCaption.style(), color = G.codeInk)
                                    }
                                }
                            }
                            itemsIndexed(tab.webMcpTools, key = { idx, t -> "webmcp-tool:$idx:${t.name}" }) { idx, tool ->
                                val rawArgs = webMcpArgsMap[tool.name] ?: "{}"
                                CrispCard(
                                    groupPosition = browserGroupPos(idx, tab.webMcpTools.size),
                                    padding = PaddingValues(10.dp),
                                ) {
                                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(tool.name, style = SolTheme.typography.labelLarge, color = G.ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                            TagPill(tool.source, fg = G.accent, bg = G.accentContainer)
                                        }
                                        if (tool.description.isNotBlank()) {
                                            Text(tool.description, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            SolTextInput(
                                                value = rawArgs,
                                                onValueChange = { webMcpArgsMap = webMcpArgsMap + (tool.name to it) },
                                                placeholder = "JSON 参数 {}",
                                                monospace = true,
                                                modifier = Modifier.weight(1f),
                                            )
                                            SolButton(
                                                text = "调用",
                                                size = SolSize.Sm,
                                                onClick = {
                                                    scope.launch {
                                                        val parsed = runCatching { JSONObject(rawArgs.ifBlank { "{}" }) }.getOrNull()
                                                        if (parsed == null) {
                                                            webMcpResult = "参数不是合法 JSON 对象"
                                                        } else {
                                                            val res = runCatching {
                                                                engine.execRuntime(
                                                                    tab.id,
                                                                    "webmcp_call",
                                                                    JSONObject().put("name", tool.name).put("arguments", parsed),
                                                                    timeoutMs = 20_000L,
                                                                )
                                                            }.getOrElse { err ->
                                                                JSONObject().put("ok", false).put("error", err.message ?: "调用失败")
                                                            }
                                                            webMcpResult = res.toString(2)
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SolButton(
                            text = "全量快照",
                            size = SolSize.Sm,
                            enabled = !axBusy,
                            loading = axBusy,
                            onClick = {
                                axBusy = true
                                scope.launch {
                                    try {
                                        engine.execute("observe", JSONObject().put("action", "ax_snapshot").put("tabId", tab.id).put("disableDiffing", true))
                                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                                        throw cancel
                                    } catch (e: Exception) {
                                        engine.notifyStatus("获取 AX 树失败：${e.message ?: "未知错误"}")
                                    } finally {
                                        axBusy = false
                                    }
                                }
                            },
                        )
                        CompactActionButton("增量 Diff", tonal = true, enabled = !axBusy, onClick = {
                            axBusy = true
                            scope.launch {
                                try {
                                    engine.execute("observe", JSONObject().put("action", "ax_snapshot").put("tabId", tab.id).put("disableDiffing", false))
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    engine.notifyStatus("获取 AX 增量失败：${e.message ?: "未知错误"}")
                                } finally {
                                    axBusy = false
                                }
                            }
                        })
                        Spacer(Modifier.weight(1f))
                        if (tab.lastAxSnapshot.isNotBlank()) {
                            CompactActionButton("复制", ghost = true, icon = GaliaisIcons.Copy, onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(ClipData.newPlainText("ax-snapshot", tab.lastAxSnapshot).toClipEntry())
                                    engine.notifyStatus("已复制 AX 无障碍树")
                                }
                            })
                        }
                    }
                    SolSurface(
                        role = SolSurfaceRole.Code,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                        contentPadding = PaddingValues(10.dp),
                    ) {
                        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                            Text(
                                tab.lastAxSnapshot.ifBlank { "点击「全量快照」查看 Codex 风格编号无障碍树（支持 element_index 精确点击）" },
                                style = SolTextRole.CodeCaption.style(),
                                color = if (tab.lastAxSnapshot.isNotBlank()) G.codeInk else G.codeMuted,
                            )
                        }
                    }
                }
            }
        }
    }
}
