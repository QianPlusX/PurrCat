package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.shape.CircleShape

import android.content.ClipData
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.TokenUsage
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.RateLimitSummary
import com.galiais.agent.engine.arr
import com.galiais.agent.engine.objects
import com.galiais.agent.engine.strings
import com.galiais.agent.engine.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun UsageBreakdownCard(title: String, rows: List<UsageGroupRow>, onPick: (UsageGroupRow) -> Unit) {
    SectionLabel("$title · ${rows.size}")
    if (rows.isEmpty()) {
        CrispCard { Text("当前周期暂无统计数据。", style = SolTheme.typography.bodySmall, color = G.inkMuted) }
        return
    }
    val maxTok = rows.maxOf { it.totalTokens }.coerceAtLeast(1L)
    CrispCard(padding = PaddingValues(0.dp)) {
        if (rows.size >= 2) {
            val slices = remember(rows) {
                rows.take(6).map { r ->
                    NativePieSlice(id = r.id, label = r.name, value = r.totalTokens.toDouble(), detail = fmtUsd(r.costUsd))
                }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                NativeDonutChart(
                    slices = slices,
                    centerLabel = "Token",
                    size = 112.dp,
                    onSelectSlice = { slice -> rows.firstOrNull { it.id == slice.id }?.let(onPick) },
                )
            }
            Hairline()
        }
        rows.forEachIndexed { idx, row ->
            Column(
                Modifier.fillMaxWidth().clickable { onPick(row) }.padding(horizontal = 14.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(row.name, style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(fmtUsd(row.costUsd), style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.accent)
                }
                SolLinearProgress(
                    progress = (row.totalTokens.toFloat() / maxTok.toFloat()).coerceIn(0.02f, 1f),
                    modifier = Modifier.fillMaxWidth(),
                    color = G.accent,
                    trackColor = G.surfaceSubtle,
                    height = 4.dp,
                    shape = CircleShape,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        buildString {
                            append("${row.requests} 次")
                            if (row.errors > 0) append(" · ${row.errors} 错")
                            if (row.avgTps > 0.0) append(" · ${String.format(Locale.US, "%.1f", row.avgTps)}t/s")
                            if (row.avgLatencyMs > 0) append(" · ${fmtDurationMs(row.avgLatencyMs)}")
                        },
                        style = SolTheme.typography.labelSmall,
                        color = if (row.errors > 0) G.danger else G.inkMuted,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "入 ${fmtCompactTokens(row.inputTokens)} · 出 ${fmtCompactTokens(row.outputTokens)}" +
                            if (row.cacheHitRate > 0.0) " · 缓 ${fmtRatePct(row.cacheHitRate)}" else "",
                        style = SolTextRole.CodeCaption.style(),
                        color = G.inkMuted,
                    )
                }
            }
            if (idx < rows.lastIndex) Hairline()
        }
    }
}

internal fun LazyListScope.usageRequests(
    rows: List<UsageRequestRow>,
    totalMatched: Int,
    search: String,
    onSearchChange: (String) -> Unit,
    failedOnly: Boolean,
    onToggleFailed: () -> Unit,
    selectedSource: String?,
    onSelectSource: (String) -> Unit,
    facetAgents: List<String>,
    selectedAgent: String?,
    onSelectAgent: (String) -> Unit,
    facetProviders: List<Pair<String, String>>,
    selectedProviderId: String?,
    onSelectProvider: (String, String) -> Unit,
    facetModels: List<String>,
    selectedModel: String?,
    onSelectModel: (String) -> Unit,
    showEmpty: Boolean,
    onInspect: (UsageRequestRow) -> Unit,
) {
    item(key = "request-filters") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SearchBar(
                value = search,
                onValueChange = onSearchChange,
                placeholder = "搜索模型、服务商、会话 ID 或错误信息…",
            )
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                item(key = "f-err", contentType = "chip") { SelectableChip("仅看异常", selected = failedOnly, onClick = onToggleFailed) }
                item(key = "f-gw", contentType = "chip") { SelectableChip("本地网关", selected = selectedSource == "gateway", onClick = { onSelectSource("gateway") }) }
                item(key = "f-dir", contentType = "chip") { SelectableChip("官方直连", selected = selectedSource == "direct", onClick = { onSelectSource("direct") }) }
                items(facetAgents, key = { "ag:$it" }, contentType = { "chip" }) { a ->
                    SelectableChip(displayAgentName(a), selected = selectedAgent == a, onClick = { onSelectAgent(a) })
                }
                items(facetProviders, key = { "pr:${it.first}" }, contentType = { "chip" }) { (pid, pname) ->
                    SelectableChip(pname, selected = selectedProviderId == pid, onClick = { onSelectProvider(pid, pname) })
                }
                items(facetModels.take(10), key = { "md:$it" }, contentType = { "chip" }) { m ->
                    SelectableChip(m, selected = selectedModel == m, onClick = { onSelectModel(m) })
                }
            }
            SectionLabel("请求明细 · 显示 ${rows.size} / $totalMatched 条")
        }
    }
    if (rows.isEmpty() && showEmpty) {
        item(key = "req-empty", contentType = "empty") {
            EmptyStateView(
                icon = GaliaisIcons.Search,
                title = "没有匹配的请求记录",
                description = "可尝试放宽时间范围或清除当前筛选条件。",
                compact = true,
            )
        }
    }
    items(rows.size, key = { idx -> val r = rows[idx]; "${r.ts}:${r.agent}:${r.model}:$idx" }, contentType = { "request" }) { idx ->
        val row = rows[idx]
        CrispCard(padding = PaddingValues(0.dp)) {
            val failed = (row.status >= 400 || row.err.isNotBlank()) && row.status != 499
            val cancelled = row.status == 499
            val modelTitle = if (row.requestedModel.isNotBlank() && row.requestedModel != row.model) {
                "${row.requestedModel} → ${row.model}"
            } else row.model.ifBlank { "default" }
            Column(
                Modifier.fillMaxWidth().clickable { onInspect(row) }.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(modelTitle, style = SolTextRole.Code.style(), color = G.ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (!row.exact) TagPill("估算", fg = G.warning, bg = G.warningTint)
                    TagPill(displayAgentName(row.agent), fg = G.accent, bg = G.accentContainer)
                    TagPill(
                        text = if (cancelled) "中断" else "${row.status}",
                        fg = if (failed) G.danger else if (cancelled) G.warning else G.success,
                        bg = if (failed) G.dangerTint else if (cancelled) G.warningTint else G.successTint,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val srcLabel = if (row.source == "direct") "直连" else "网关"
                    val billLabel = when (row.billingKind) { "free" -> " · 免费"; "plan" -> " · 订阅"; else -> "" }
                    Text("${row.providerName} · $srcLabel$billLabel", style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(
                        buildString {
                            append("入 ${fmtCompactTokens(row.inputTokens)} · 出 ${fmtCompactTokens(row.outputTokens)}")
                            if (row.cacheReadTokens > 0L) append(" · 缓 ${fmtRatePct(row.cacheHitRate)}")
                            if (row.reasoningTokens > 0L) append(" · 思 ${fmtCompactTokens(row.reasoningTokens)}")
                        },
                        style = SolTextRole.CodeCaption.style(),
                        color = G.inkSubtle,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(UiTimeFormat.formatMonthDayTimeSec(row.ts), style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                    if (row.ttftMs > 0) Text("TTFT ${fmtDurationMs(row.ttftMs)}", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                    if (row.ms > 0) Text(fmtDurationMs(row.ms), style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                    if (row.tps > 0.0) {
                        Text("${String.format(Locale.US, "%.1f", row.tps)}t/s", style = SolTextRole.CodeCaption.style(), color = G.codex)
                    } else if (row.e2eTps > 0.0) {
                        Text("总 ${String.format(Locale.US, "%.1f", row.e2eTps)}t/s", style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                    }
                    Spacer(Modifier.weight(1f))
                    Text(fmtUsd(row.costUsd), style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.SemiBold, color = G.ink)
                }
                if (row.err.isNotBlank()) {
                    Text(row.err, style = SolTheme.typography.labelSmall, color = G.danger, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
internal fun LazyListScope.usageSessions(
    sessions: List<UsageSessionRow>,
    liveById: Map<String, LiveUsageSession>,
    onDrillSession: (String, String) -> Unit,
    onOpenConversation: ((ConversationKey) -> Unit)?,
    showEmpty: Boolean = true,
) {
    item(key = "sess-sec", contentType = "section") { SectionLabel("会话用量 · ${sessions.size} 个会话") }
    if (sessions.isEmpty() && showEmpty) {
        item(key = "sess-empty", contentType = "empty") {
            EmptyStateView(
                icon = GaliaisIcons.Comments,
                title = "所选范围内暂无会话用量",
                description = "发送对话请求后将自动按会话维度统计 Token 与耗时。",
                compact = true,
            )
        }
    }
    items(sessions, key = { it.key }, contentType = { "session" }) { s ->
        val live = s.id.takeIf { it.isNotBlank() }?.let { liveById[it] }
        val title = live?.summary?.title?.takeIf { it.isNotBlank() }
            ?: if (s.id.isNotBlank()) "会话 ${s.id.take(10)}" else "未绑定会话请求"
        CrispCard(padding = PaddingValues(13.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(title, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    TagPill(displayAgentName(s.agent), fg = G.accent, bg = G.accentContainer)
                    Text(fmtUsd(s.costUsd), style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.accent)
                }
                Text(
                    buildString {
                        append(s.providerName)
                        if (s.models.isNotEmpty()) append(" · ${s.models.take(2).joinToString(" / ")}")
                        live?.summary?.cwd?.let { append(" · ${projectDisplayName(it)}") }
                    },
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val metricLine1 = buildString {
                    append("${s.requests} 次")
                    if (s.errors > 0) append(" · 错误 ${s.errors} 次")
                    append(" · 总 ${fmtCompactTokens(s.totalTokens)}")
                    append(" · 入 ${fmtCompactTokens(s.inputTokens)} / 出 ${fmtCompactTokens(s.outputTokens)}")
                }
                val metricLine2 = buildList {
                    if (s.cacheReadTokens > 0L) add("缓存 ${fmtRatePct(s.cacheHitRate)}")
                    if (s.reasoningTokens > 0L) add("推理用量 ${fmtCompactTokens(s.reasoningTokens)}")
                    if (s.avgTps > 0.0) add("${String.format(Locale.US, "%.1f", s.avgTps)} tok/s")
                    if (s.maxContextUsed > 0L) {
                        val peak = if (s.contextWindow > 0L) {
                            val pct = ((s.maxContextUsed * 100.0) / s.contextWindow).coerceIn(0.0, 100.0)
                            "峰值 ${fmtCompactTokens(s.maxContextUsed)} · ${fmtRatePct(pct)}"
                        } else "峰值 ${fmtCompactTokens(s.maxContextUsed)}"
                        add(peak)
                    }
                }.joinToString(" · ")
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                    Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(metricLine1, style = SolTextRole.CodeCaption.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (metricLine2.isNotBlank()) {
                            Text(metricLine2, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "最近 ${UiTimeFormat.formatMonthDayTime(s.lastAt)}" + if (s.avgLatencyMs > 0) " · 均耗 ${fmtDurationMs(s.avgLatencyMs)}" else "",
                        style = SolTextRole.CodeCaption.style(),
                        color = G.inkSubtle,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (s.id.isNotBlank()) {
                        CompactActionButton("筛选请求", onClick = { onDrillSession(s.id, title) })
                    }
                    if (live != null && onOpenConversation != null) {
                        CompactActionButton("打开会话", primary = true, onClick = { onOpenConversation(live.summary.key) })
                    }
                }
            }
        }
    }
}
internal fun LazyListScope.usageContext(
    conversations: Map<ConversationKey, LiveUsageSession>,
    ledgerSessions: List<UsageSessionRow>,
    totals: UsageTotals,
    runtimeReady: Boolean,
    onCompact: (ConversationKey) -> Unit,
    onOpenConversation: ((ConversationKey) -> Unit)?,
) {
    val activeWithUsage = conversations.values
            .filter { it.tokenUsage != null }
            .sortedByDescending { it.tokenUsage?.ratio() ?: (it.tokenUsage?.totalTokens?.toFloat()?.div(1_000_000f) ?: 0f) }
    val highPressureCount = activeWithUsage.count { (it.tokenUsage?.ratio() ?: 0f) >= 0.65f }
    val criticalCount = activeWithUsage.count { (it.tokenUsage?.ratio() ?: 0f) >= 0.85f }
    val avgUtilPct = run {
        val ratios = activeWithUsage.mapNotNull { it.tokenUsage?.ratio() }
        if (ratios.isEmpty()) 0.0 else (ratios.average() * 100.0)
    }

    item {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UsageKpiCard(
                title = "活跃监控会话",
                value = "${activeWithUsage.size} 个",
                subtitle = if (activeWithUsage.isNotEmpty()) "平均占用 ${fmtRatePct(avgUtilPct)}" else "打开会话后实时采集",
                modifier = Modifier.weight(1f),
            )
            UsageKpiCard(
                title = "高水位预警",
                value = "$highPressureCount 个",
                subtitle = if (criticalCount > 0) "$criticalCount 个会话用量达到 85%" else "用量达到 65% 时建议压缩",
                modifier = Modifier.weight(1f),
            )
        }
    }
    if (totals.peakContextUsed > 0L) {
        item { CrispCard(padding = PaddingValues(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("账本单次峰值上下文", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    Text(
                        fmtExactTokens(totals.peakContextUsed) + " tokens" +
                            if (totals.peakContextWindow > 0L) " / ${fmtCompactTokens(totals.peakContextWindow)}" else "",
                        style = SolTextRole.CodeBody.style(),
                        fontWeight = FontWeight.SemiBold,
                        color = G.ink,
                    )
                }
                if (totals.peakContextWindow > 0L) {
                    val peakPct = ((totals.peakContextUsed * 100.0) / totals.peakContextWindow).coerceIn(0.0, 100.0)
                    TagPill(
                        fmtRatePct(peakPct),
                        fg = if (peakPct >= 85.0) G.danger else if (peakPct >= 65.0) G.warning else G.accent,
                        bg = if (peakPct >= 85.0) G.dangerTint else if (peakPct >= 65.0) G.warningTint else G.accentContainer,
                    )
                }
            }
        } }
    }
    item { SectionLabel("实时会话上下文 · ${activeWithUsage.size}") }
    if (activeWithUsage.isEmpty()) {
        item { CrispCard {
            Text(
                "暂无上下文用量。打开会话或发送消息后可查看。",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        } }
    }
    items(activeWithUsage, key = { "live-${it.summary.key.route}" }, contentType = { "live-context" }) { st ->
        val usage = st.tokenUsage ?: return@items
        val win = usage.contextWindow?.takeIf { it > 0L }
        val ratio = usage.ratio()
        val pct = ratio?.let { it * 100.0 }
        val barColor = when {
            ratio == null -> G.accent
            ratio >= 0.85f -> G.danger
            ratio >= 0.65f -> G.warning
            else -> G.success
        }
        val barTint = when {
            ratio == null -> G.accentContainer
            ratio >= 0.85f -> G.dangerTint
            ratio >= 0.65f -> G.warningTint
            else -> G.successTint
        }
        val remaining = win?.let { (it - usage.totalTokens).coerceAtLeast(0L) }
        val compactThreshold = win?.let { (it * 85L) / 100L }
        val cacheHit = usage.cacheHitPercent()

        CrispCard(padding = PaddingValues(13.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(st.summary.title, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    TagPill(st.summary.key.engine.label, fg = agentAccent(st.summary.key.engine), bg = agentTint(st.summary.key.engine))
                    TagPill(
                        text = pct?.let(::fmtRatePct) ?: fmtCompactTokens(usage.totalTokens),
                        fg = barColor,
                        bg = barTint,
                    )
                }
                if (win != null && ratio != null) {
                    SolLinearProgress(
                        progress = ratio,
                        modifier = Modifier.fillMaxWidth(),
                        color = barColor,
                        trackColor = G.surfaceSubtle,
                        height = 5.dp,
                        shape = CircleShape,
                    )
                }
                Text(
                    buildString {
                        append("当前窗口 ${fmtExactTokens(usage.totalTokens)}")
                        if (win != null) append(" / ${fmtExactTokens(win)}")
                        if (remaining != null) append(" · 剩余 ${fmtCompactTokens(remaining)}")
                        st.model?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                    },
                    style = SolTextRole.CodeCaption.style(),
                    color = G.inkMuted,
                )
                val ctxLine1 = buildList {
                    add("未缓存入 ${fmtCompactTokens(usage.uncachedInputTokens)}")
                    if (usage.cachedInputTokens > 0L) {
                        add("缓存读 ${fmtCompactTokens(usage.cachedInputTokens)}" + (cacheHit?.let { " · ${fmtRatePct(it)}" } ?: ""))
                    }
                    if (usage.cacheWriteTokens > 0L) add("缓写 ${fmtCompactTokens(usage.cacheWriteTokens)}")
                    add("输出 ${fmtCompactTokens(usage.outputTokens)}")
                }.joinToString(" · ")
                val ctxLine2 = buildList {
                    if (usage.reasoningTokens > 0L) add("推理用量 ${fmtCompactTokens(usage.reasoningTokens)}")
                    if (compactThreshold != null) add("压缩线 ${fmtCompactTokens(compactThreshold)}")
                    usage.sessionTotalTokens?.takeIf { it > usage.totalTokens }?.let { cum ->
                        add("累计 ${fmtCompactTokens(cum)}")
                    }
                }.joinToString(" · ")
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                    Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(ctxLine1, style = SolTextRole.CodeCaption.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (ctxLine2.isNotBlank()) {
                            Text(ctxLine2, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Spacer(Modifier.weight(1f))
                    if (runtimeReady && !st.running) {
                        CompactActionButton("压缩上下文", onClick = { onCompact(st.summary.key) })
                    }
                    if (onOpenConversation != null) {
                        CompactActionButton("打开会话", primary = true, onClick = { onOpenConversation(st.summary.key) })
                    }
                }
            }
        }
    }
    val activeIds = activeWithUsage.map { it.summary.key.id }.toSet()
    val historicalCtx = ledgerSessions.filter { it.maxContextUsed > 0L && it.id.isNotBlank() && it.id !in activeIds }.sortedByDescending { it.maxContextUsed }.take(15)
    if (historicalCtx.isNotEmpty()) {
        item { SectionLabel("历史会话上下文峰值 · ${historicalCtx.size}") }
        item { CrispCard(padding = PaddingValues(0.dp)) {
            historicalCtx.forEachIndexed { idx, s ->
                val pct = if (s.contextWindow > 0L) ((s.maxContextUsed * 100.0) / s.contextWindow).coerceIn(0.0, 100.0) else null
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "${displayAgentName(s.agent)} · ${s.id.take(10)}",
                            style = SolTextRole.Code.style(),
                            color = G.ink,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            "${s.models.firstOrNull() ?: s.providerName} · ${s.requests} 次请求 · 累计 ${fmtCompactTokens(s.totalTokens)}",
                            style = SolTheme.typography.labelSmall,
                            color = G.inkMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(fmtCompactTokens(s.maxContextUsed), style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.ink)
                        if (pct != null) {
                            Text("${fmtRatePct(pct)} / ${fmtCompactTokens(s.contextWindow)}", style = SolTextRole.CodeCaption.style(), color = if (pct >= 85.0) G.danger else G.inkSubtle)
                        }
                    }
                }
                if (idx < historicalCtx.lastIndex) Hairline()
            }
        } }
    }
}
@Composable
internal fun UsageRequestDetailSheet(row: UsageRequestRow, onDismiss: () -> Unit, onCopyJson: () -> Unit) {
    val failed = (row.status >= 400 || row.err.isNotBlank()) && row.status != 499
    val cancelled = row.status == 499

    GaliaisSheetScaffold(
        title = "请求账本详情",
        subtitle = "${displayAgentName(row.agent)} · ${if (cancelled) "已中断 499" else "HTTP ${row.status}"}",
        onDismiss = onDismiss,
        headerAction = {
            TagPill("复制 JSON", fg = G.accent, bg = G.accentContainer, onClick = onCopyJson)
        },
    ) {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                UsageDetailKv("时间", UiTimeFormat.formatFullDateTime(row.ts))
                UsageDetailKv("引擎 / 来源", "${displayAgentName(row.agent)} · ${if (row.source == "direct") "官方直连" else "本地网关"}")
                UsageDetailKv("数据精度", if (!row.exact) "估算用量" else if (row.streamed) "流式用量" else "非流式用量")
                UsageDetailKv("服务商", "${row.providerName} · ${row.providerId}")
                if (row.requestedModel.isNotBlank() && row.requestedModel != row.model) {
                    UsageDetailKv("模型映射", "${row.requestedModel} → ${row.model}")
                } else {
                    UsageDetailKv("模型", row.model.ifBlank { "default" })
                }
                if (row.sessionId.isNotBlank()) UsageDetailKv("会话 ID", row.sessionId)
                if (row.contextUsed > 0L) {
                    val ctxStr = fmtExactTokens(row.contextUsed) + if (row.contextWindow > 0L) {
                        " / ${fmtExactTokens(row.contextWindow)} · ${fmtRatePct((row.contextUsed * 100.0) / row.contextWindow)}"
                    } else ""
                    UsageDetailKv("当时上下文", ctxStr)
                }
            }
        }
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Token 明细", style = SolTheme.typography.labelMedium, color = G.inkMuted, fontWeight = FontWeight.SemiBold)
                UsageDetailKv("总输入量，含缓存读写", fmtExactTokens(row.inputTokens))
                UsageDetailKv("未命中缓存输入", fmtExactTokens(row.uncachedInputTokens))
                UsageDetailKv("缓存读取 / 命中率", "${fmtExactTokens(row.cacheReadTokens)} · ${fmtRatePct(row.cacheHitRate)}")
                if (row.cacheWriteTokens > 0L) UsageDetailKv("缓存写入", fmtExactTokens(row.cacheWriteTokens))
                UsageDetailKv("总输出", fmtExactTokens(row.outputTokens))
                if (row.reasoningTokens > 0L) UsageDetailKv("推理用量", fmtExactTokens(row.reasoningTokens))
                UsageDetailKv("合计 Token", fmtExactTokens(row.totalTokens))
            }
        }
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("耗时、吞吐与计费", style = SolTheme.typography.labelMedium, color = G.inkMuted, fontWeight = FontWeight.SemiBold)
                UsageDetailKv("首字延迟", if (row.streamed && row.ttftMs > 0) "${row.ttftMs} ms" else if (!row.streamed) "非流式请求不适用" else "—")
                UsageDetailKv("纯生成解码耗时", if (row.genMs > 0) "${row.genMs} ms" else "—")
                UsageDetailKv("API 总耗时", if (row.ms > 0) "${row.ms} ms" else "—")
                UsageDetailKv("纯解码吞吐", if (row.tps > 0.0) "${String.format(Locale.US, "%.1f", row.tps)} tok/s" else "流式生成不足 100 毫秒")
                UsageDetailKv("端到端速率", if (row.e2eTps > 0.0) "${String.format(Locale.US, "%.1f", row.e2eTps)} tok/s" else "—")
                UsageDetailKv(
                    "计费类型 / 倍率",
                    "${when (row.billingKind) { "plan" -> "订阅套餐"; "free" -> "免费"; "payg" -> "按量计费"; else -> "默认按量" }} · ${row.priceRate}x" +
                        if (!row.priceMatched && row.billingKind !in setOf("plan", "free")) " · 默认单价" else "",
                )
                UsageDetailKv("预估费用", fmtUsd(row.costUsd))
            }
        }
        if (row.err.isNotBlank()) {
            Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.dangerTint, border = BorderStroke(D.borderWidth, G.danger.copy(alpha = 0.35f))) {
                SelectionContainer {
                    Text(row.err, style = SolTextRole.Code.style(), color = G.danger, modifier = Modifier.padding(10.dp))
                }
            }
        }
    }
}

@Composable
private fun UsageDetailKv(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        Spacer(Modifier.weight(1f))
        SelectionContainer {
            Text(value, style = SolTextRole.Code.style(), color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
