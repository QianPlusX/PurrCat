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

@androidx.compose.runtime.Immutable
internal data class UsageTotals(
    val requests: Int = 0,
    val succeeded: Int = 0,
    val errors: Int = 0,
    val cancelled: Int = 0,
    val successRate: Double = 100.0,
    val inputTokens: Long = 0L,
    val uncachedInputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val totalTokens: Long = 0L,
    val cacheHitRate: Double = 0.0,
    val costUsd: Double = 0.0,
    val directCount: Int = 0,
    val gatewayCount: Int = 0,
    val estimatedCount: Int = 0,
    val avgLatencyMs: Int = 0,
    val p50LatencyMs: Int = 0,
    val p95LatencyMs: Int = 0,
    val avgTtftMs: Int = 0,
    val p50TtftMs: Int = 0,
    val p95TtftMs: Int = 0,
    val ttftSampleCount: Int = 0,
    val avgTps: Double = 0.0,
    val medianTps: Double = 0.0,
    val peakTps: Double = 0.0,
    val tpsSampleCount: Int = 0,
    val e2eAvgTps: Double = 0.0,
    val peakContextUsed: Long = 0L,
    val peakContextWindow: Long = 0L,
    val uniqueSessions: Int = 0,
)

@androidx.compose.runtime.Immutable
internal data class UsageGroupRow(
    val id: String,
    val name: String,
    val requests: Int,
    val errors: Int,
    val inputTokens: Long,
    val uncachedInputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val reasoningTokens: Long,
    val cacheHitRate: Double,
    val costUsd: Double,
    val avgLatencyMs: Int,
    val p95LatencyMs: Int,
    val avgTtftMs: Int,
    val avgTps: Double,
    val e2eAvgTps: Double,
) {
    val totalTokens: Long get() = inputTokens + outputTokens
}

@androidx.compose.runtime.Immutable
internal data class UsageSessionRow(
    val id: String,
    val key: String,
    val agent: String,
    val providerId: String,
    val providerName: String,
    val models: List<String>,
    val requests: Int,
    val errors: Int,
    val inputTokens: Long,
    val uncachedInputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val reasoningTokens: Long,
    val totalTokens: Long,
    val cacheHitRate: Double,
    val costUsd: Double,
    val avgLatencyMs: Int,
    val avgTtftMs: Int,
    val avgTps: Double,
    val e2eAvgTps: Double,
    val maxContextUsed: Long,
    val contextWindow: Long,
    val firstAt: Long,
    val lastAt: Long,
)

@androidx.compose.runtime.Immutable
private data class UsageHeatmapCell(
    val day: String,
    val requests: Int,
    val tokens: Long,
    val costUsd: Double,
    val errors: Int,
    val level: Int,
)

@androidx.compose.runtime.Immutable
internal data class UsageRequestRow(
    val ts: Long,
    val agent: String,
    val providerId: String,
    val providerName: String,
    val model: String,
    val requestedModel: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val reasoningTokens: Long,
    val ms: Int,
    val ttftMs: Int,
    val genMs: Int,
    val streamed: Boolean,
    val exact: Boolean,
    val tps: Double,
    val e2eTps: Double,
    val status: Int,
    val err: String,
    val billingKind: String,
    val priceRate: Double,
    val priceMatched: Boolean,
    val costUsd: Double,
    val sessionId: String,
    val contextUsed: Long,
    val contextWindow: Long,
    val source: String,
    val rawJson: JSONObject,
) {
    val uncachedInputTokens: Long get() = (inputTokens - cacheReadTokens - cacheWriteTokens).coerceAtLeast(0L)
    val totalTokens: Long get() = inputTokens + outputTokens
    val cacheHitRate: Double get() = if (inputTokens > 0L) ((cacheReadTokens * 100.0) / inputTokens).coerceIn(0.0, 100.0) else 0.0
}

internal fun fmtCompactTokens(n: Long): String = when {
    n >= 1_000_000_000L -> String.format(Locale.US, "%.2fB", n / 1_000_000_000.0)
    n >= 1_000_000L -> String.format(Locale.US, "%.2fM", n / 1_000_000.0)
    n >= 1_000L -> String.format(Locale.US, "%.1fk", n / 1_000.0)
    else -> n.toString()
}

internal fun fmtExactTokens(n: Long): String = NumberFormat.getIntegerInstance(Locale.US).format(n)

internal fun fmtUsd(cost: Double): String = when {
    cost <= 0.0 -> "\$0.00"
    cost < 0.01 -> String.format(Locale.US, "\$%.4f", cost)
    else -> String.format(Locale.US, "\$%.2f", cost)
}

internal fun fmtDurationMs(ms: Int): String = when {
    ms <= 0 -> "—"
    ms >= 60_000 -> String.format(Locale.US, "%dm%.1fs", ms / 60_000, (ms % 60_000) / 1000.0)
    ms >= 10_000 -> String.format(Locale.US, "%.1fs", ms / 1000.0)
    ms >= 1_000 -> String.format(Locale.US, "%.2fs", ms / 1000.0)
    else -> "${ms}ms"
}

internal fun fmtRatePct(pct: Double): String = String.format(Locale.US, "%.1f%%", pct.coerceIn(0.0, 100.0))

internal fun displayAgentName(agentId: String): String {
    val lower = agentId.lowercase()
    return when (lower) {
        "codex" -> "Codex"
        "claude" -> "Claude Code"
        "antigravity" -> "Antigravity"
        "pi" -> "Pi"
        "opencode2", "opencode" -> "OpenCode"
        "omp" -> "OMP"
        "gateway" -> "本地网关"
        else -> com.galiais.agent.engine.AgentCatalog.find(agentId)?.name ?: agentId.ifBlank { "未知引擎" }
    }
}

private fun parseUsageTotals(o: JSONObject?): UsageTotals {
    if (o == null) return UsageTotals()
    val inTok = o.optLong("inputTokens")
    val outTok = o.optLong("outputTokens")
    val cacheR = o.optLong("cacheReadTokens")
    val cacheW = o.optLong("cacheWriteTokens")
    return UsageTotals(
        requests = o.optInt("requests"),
        succeeded = o.optInt("succeeded", (o.optInt("requests") - o.optInt("errors") - o.optInt("cancelled")).coerceAtLeast(0)),
        errors = o.optInt("errors"),
        cancelled = o.optInt("cancelled"),
        successRate = o.optDouble("successRate", 100.0),
        inputTokens = inTok,
        uncachedInputTokens = o.optLong("uncachedInputTokens", (inTok - cacheR - cacheW).coerceAtLeast(0L)),
        outputTokens = outTok,
        cacheReadTokens = cacheR,
        cacheWriteTokens = cacheW,
        reasoningTokens = o.optLong("reasoningTokens"),
        totalTokens = o.optLong("totalTokens", inTok + outTok),
        cacheHitRate = o.optDouble("cacheHitRate", if (inTok > 0L) (cacheR * 100.0) / inTok else 0.0),
        costUsd = o.optDouble("costUsd", 0.0),
        directCount = o.optInt("directCount"),
        gatewayCount = o.optInt("gatewayCount"),
        estimatedCount = o.optInt("estimatedCount"),
        avgLatencyMs = o.optInt("avgLatencyMs"),
        p50LatencyMs = o.optInt("p50LatencyMs"),
        p95LatencyMs = o.optInt("p95LatencyMs"),
        avgTtftMs = o.optInt("avgTtftMs"),
        p50TtftMs = o.optInt("p50TtftMs"),
        p95TtftMs = o.optInt("p95TtftMs"),
        ttftSampleCount = o.optInt("ttftSampleCount"),
        avgTps = o.optDouble("avgTps", 0.0),
        medianTps = o.optDouble("medianTps", 0.0),
        peakTps = o.optDouble("peakTps", 0.0),
        tpsSampleCount = o.optInt("tpsSampleCount"),
        e2eAvgTps = o.optDouble("e2eAvgTps", 0.0),
        peakContextUsed = o.optLong("peakContextUsed"),
        peakContextWindow = o.optLong("peakContextWindow"),
        uniqueSessions = o.optInt("uniqueSessions"),
    )
}

private fun parseUsageGroups(root: JSONObject, key: String, mapAgentName: Boolean = false): List<UsageGroupRow> =
    root.arr(key).objects().map { o ->
        val rawId = o.optString("id")
        val rawName = o.optString("name", rawId)
        val inTok = o.optLong("inputTokens")
        val cacheR = o.optLong("cacheReadTokens")
        val cacheW = o.optLong("cacheWriteTokens")
        UsageGroupRow(
            id = rawId,
            name = if (mapAgentName) displayAgentName(rawId) else rawName,
            requests = o.optInt("requests"),
            errors = o.optInt("errors"),
            inputTokens = inTok,
            uncachedInputTokens = o.optLong("uncachedInputTokens", (inTok - cacheR - cacheW).coerceAtLeast(0L)),
            outputTokens = o.optLong("outputTokens"),
            cacheReadTokens = cacheR,
            cacheWriteTokens = cacheW,
            reasoningTokens = o.optLong("reasoningTokens"),
            cacheHitRate = o.optDouble("cacheHitRate", if (inTok > 0L) (cacheR * 100.0) / inTok else 0.0),
            costUsd = o.optDouble("costUsd", 0.0),
            avgLatencyMs = o.optInt("avgLatencyMs"),
            p95LatencyMs = o.optInt("p95LatencyMs"),
            avgTtftMs = o.optInt("avgTtftMs"),
            avgTps = o.optDouble("avgTps", 0.0),
            e2eAvgTps = o.optDouble("e2eAvgTps", 0.0),
        )
    }

private fun parseUsageSessions(root: JSONObject): List<UsageSessionRow> =
    root.arr("bySession").objects().map { o ->
        val inTok = o.optLong("inputTokens")
        val outTok = o.optLong("outputTokens")
        val cacheR = o.optLong("cacheReadTokens")
        val cacheW = o.optLong("cacheWriteTokens")
        UsageSessionRow(
            id = o.optString("id"),
            key = o.optString("key"),
            agent = o.optString("agent"),
            providerId = o.optString("providerId"),
            providerName = o.optString("providerName", o.optString("providerId")),
            models = o.arr("models").strings(),
            requests = o.optInt("requests"),
            errors = o.optInt("errors"),
            inputTokens = inTok,
            uncachedInputTokens = o.optLong("uncachedInputTokens", (inTok - cacheR - cacheW).coerceAtLeast(0L)),
            outputTokens = outTok,
            cacheReadTokens = cacheR,
            cacheWriteTokens = cacheW,
            reasoningTokens = o.optLong("reasoningTokens"),
            totalTokens = o.optLong("totalTokens", inTok + outTok),
            cacheHitRate = o.optDouble("cacheHitRate", if (inTok > 0L) (cacheR * 100.0) / inTok else 0.0),
            costUsd = o.optDouble("costUsd", 0.0),
            avgLatencyMs = o.optInt("avgLatencyMs"),
            avgTtftMs = o.optInt("avgTtftMs"),
            avgTps = o.optDouble("avgTps", 0.0),
            e2eAvgTps = o.optDouble("e2eAvgTps", 0.0),
            maxContextUsed = o.optLong("maxContextUsed"),
            contextWindow = o.optLong("contextWindow"),
            firstAt = o.optLong("firstAt"),
            lastAt = o.optLong("lastAt"),
        )
    }

internal data class LiveUsageSession(
    val summary: ConversationSummary,
    val model: String?,
    val running: Boolean,
    val tokenUsage: TokenUsage?,
)

private class UsageViewData(summary: JSONObject) {
    val totals = parseUsageTotals(summary.optJSONObject("totals"))
    val totalMatched = summary.optInt("totalMatched", totals.requests)
    val byProvider = parseUsageGroups(summary, "byProvider")
    val byAgent = parseUsageGroups(summary, "byAgent", mapAgentName = true)
    val byModel = parseUsageGroups(summary, "byModel")
    val bySession = parseUsageSessions(summary)
    val daily = parseUsageGroups(summary, "daily")
    val heatmap = summary.arr("heatmap").objects().map { o ->
        UsageHeatmapCell(
            day = o.optString("day"),
            requests = o.optInt("requests"),
            tokens = o.optLong("tokens"),
            costUsd = o.optDouble("costUsd", 0.0),
            errors = o.optInt("errors"),
            level = o.optInt("level", 0),
        )
    }
    private val facets = summary.optJSONObject("facets")
    val facetAgents = facets?.arr("agents")?.strings().orEmpty().distinct()
    val facetProviders = facets?.arr("providers")?.objects().orEmpty().mapNotNull { o ->
        val id = o.str("id") ?: return@mapNotNull null
        id to o.optString("name", id)
    }.distinctBy { it.first }
    val facetModels = facets?.arr("models")?.strings().orEmpty().distinct()
    val recent = summary.arr("recent").objects().map { o ->
        UsageRequestRow(
            ts = o.optLong("t"),
            agent = o.optString("agent"),
            providerId = o.optString("providerId"),
            providerName = o.optString("providerName", o.optString("providerId")),
            model = o.optString("model"),
            requestedModel = o.optString("requestedModel"),
            inputTokens = o.optLong("in"),
            outputTokens = o.optLong("out"),
            cacheReadTokens = o.optLong("cacheRead"),
            cacheWriteTokens = o.optLong("cacheWrite"),
            reasoningTokens = o.optLong("reasoning"),
            ms = o.optInt("ms"),
            ttftMs = o.optInt("ttftMs"),
            genMs = o.optInt("genMs"),
            streamed = o.optBoolean("streamed", false),
            exact = o.optBoolean("exact", true),
            tps = o.optDouble("tps", 0.0),
            e2eTps = o.optDouble("e2eTps", 0.0),
            status = o.optInt("status", 200),
            err = o.optString("err"),
            billingKind = o.optString("billingKind"),
            priceRate = o.optDouble("priceRate", 1.0),
            priceMatched = o.optBoolean("priceMatched", true),
            costUsd = o.optDouble("cost", 0.0),
            sessionId = o.optString("sessionId"),
            contextUsed = o.optLong("contextUsed"),
            contextWindow = o.optLong("contextWindow"),
            source = o.optString("source", "gateway"),
            rawJson = o,
        )
    }
}

private val emptyUsage = UsageViewData(JSONObject())

/** 进程级轻量快照缓存：再次进入用量中心或切换标签时 0ms 即时渲染已有数据，后台静默增量刷新。 */
private object UsageScreenCache {
    private const val MAX_ENTRIES = 16
    private val byQuery = object : LinkedHashMap<List<Any?>, UsageViewData>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<Any?>, UsageViewData>?): Boolean =
            size > MAX_ENTRIES
    }
    @Volatile var codexLimits: List<RateLimitSummary> = emptyList()
    @Volatile var claudeLimits: List<RateLimitSummary> = emptyList()
    @Volatile var agentQuotasJson: JSONObject? = null
    @Volatile var lastAccountVersion: Long = -1L

    @Synchronized fun get(key: List<Any?>): UsageViewData? = byQuery[key]
    @Synchronized fun put(key: List<Any?>, data: UsageViewData) { byQuery[key] = data }
    @Synchronized fun clearSummaries() { byQuery.clear() }
    @Synchronized fun clearQuotas() {
        codexLimits = emptyList()
        claudeLimits = emptyList()
        agentQuotasJson = null
        lastAccountVersion = -1L
    }
}

/** 切换、新增、回滚或移除任意 Agent 账号后清空全局额度快照，防止用量中心闪现旧账号额度。 */
internal fun invalidateUsageQuotaCache() {
    UsageScreenCache.clearQuotas()
}

internal fun trimUsageScreenCache() {
    UsageScreenCache.clearSummaries()
}

internal fun seedUsageQuotaCacheForTest(quotas: JSONObject?, accountVersion: Long) {
    UsageScreenCache.agentQuotasJson = quotas
    UsageScreenCache.lastAccountVersion = accountVersion
}

internal fun readUsageQuotaCacheForTest(): Pair<JSONObject?, Long> =
    UsageScreenCache.agentQuotasJson to UsageScreenCache.lastAccountVersion

@Composable
fun UsageScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenConversation: ((ConversationKey) -> Unit)? = null,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboard.current

    var period by rememberSaveable { mutableStateOf("7d") } // "today" | "24h" | "7d" | "30d" | "all"
    var mainTab by rememberSaveable { mutableStateOf("overview") } // "overview" | "requests" | "sessions" | "context"
    var breakdownTab by rememberSaveable { mutableStateOf("provider") } // "provider" | "agent" | "model"
    var chartMetric by rememberSaveable { mutableStateOf("tokens") } // "tokens" | "cost" | "requests"
    var filterAgent by remember { mutableStateOf<String?>(null) }
    var filterProviderId by remember { mutableStateOf<String?>(null) }
    var filterProviderLabel by remember { mutableStateOf<String?>(null) }
    var filterModel by remember { mutableStateOf<String?>(null) }
    var filterDay by remember { mutableStateOf<String?>(null) }
    var filterSessionId by remember { mutableStateOf<String?>(null) }
    var filterSessionLabel by remember { mutableStateOf<String?>(null) }
    var filterSource by remember { mutableStateOf<String?>(null) } // null | "gateway" | "direct"
    var failedOnly by remember { mutableStateOf(false) }
    var searchInput by remember { mutableStateOf("") }
    var debouncedSearch by remember { mutableStateOf("") }

    val accountVersion by app.conversations.hub.accountSwitchVersion.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    var manualRefresh by remember { mutableIntStateOf(0) }
    fun queryFor(tab: String): List<Any?> = listOf(
        tab, period, filterAgent, filterProviderId, filterModel, filterDay,
        filterSessionId, filterSource, failedOnly, debouncedSearch, runtime.ready,
    )
    val query = queryFor(mainTab)
    val tabResults = remember {
        mutableStateMapOf<String, UsageViewData>().apply {
            listOf("overview", "requests", "sessions", "context").forEach { tab ->
                UsageScreenCache.get(queryFor(tab))?.let { put(tab, it) }
            }
        }
    }
    val tabErrors = remember { mutableStateMapOf<String, String?>() }
    val initialCached = UsageScreenCache.get(query) ?: tabResults[mainTab]
    var loading by remember { mutableStateOf(runtime.ready && initialCached == null) }
    var codexLimits by remember { mutableStateOf(if (UsageScreenCache.lastAccountVersion == accountVersion) UsageScreenCache.codexLimits else emptyList()) }
    var claudeLimits by remember { mutableStateOf(if (UsageScreenCache.lastAccountVersion == accountVersion) UsageScreenCache.claudeLimits else emptyList()) }
    var agentQuotasJson by remember { mutableStateOf(if (UsageScreenCache.lastAccountVersion == accountVersion) UsageScreenCache.agentQuotasJson else null) }
    var confirmClear by remember { mutableStateOf(false) }
    var inspectRow by remember { mutableStateOf<UsageRequestRow?>(null) }
    var topMenuOpen by remember { mutableStateOf(false) }

    // 实时推送监听：任意 Agent（直连或网关跨进程）每完成单次 API 请求立即触发非饥饿节流刷新（不再等整轮结束）
    LaunchedEffect(app, runtime.ready) {
        if (!runtime.ready) return@LaunchedEffect
        var lastRefreshMs = 0L
        var initialized = false
        app.conversations.hub.usageLedgerVersion.collect {
            if (!initialized) {
                initialized = true
                return@collect
            }
            val now = android.os.SystemClock.uptimeMillis()
            val waitMs = (350L - (now - lastRefreshMs)).coerceAtLeast(0L)
            if (waitMs > 0L) delay(waitMs)
            lastRefreshMs = android.os.SystemClock.uptimeMillis()
            tick++
        }
    }
    LaunchedEffect(searchInput) {
        delay(220)
        debouncedSearch = searchInput.trim()
    }

    val hasAnyFilter = filterAgent != null || filterProviderId != null || filterModel != null ||
        filterDay != null || filterSessionId != null || filterSource != null || failedOnly || debouncedSearch.isNotEmpty()

    var lastManualRefreshHandled by remember { mutableIntStateOf(0) }

    LaunchedEffect(query, tick, manualRefresh) {
        if (!runtime.ready) return@LaunchedEffect
        val targetTab = mainTab
        val isManual = manualRefresh != lastManualRefreshHandled
        lastManualRefreshHandled = manualRefresh
        val cached = UsageScreenCache.get(query)
        if (cached != null) {
            tabResults[targetTab] = cached
        }
        val showSpinner = (cached == null && tabResults[targetTab] == null) || isManual
        if (showSpinner) loading = true
        tabErrors.remove(targetTab)
        try {
            val response = app.conversations.hub.queryUsageSummary(
                view = targetTab, period = period, agent = filterAgent, providerId = filterProviderId,
                model = filterModel, day = filterDay, sessionId = filterSessionId,
                source = filterSource, failedOnly = failedOnly, search = debouncedSearch.ifBlank { null },
            )
            val parsed = withContext(Dispatchers.Default) { UsageViewData(response) }
            UsageScreenCache.put(query, parsed)
            tabResults[targetTab] = parsed
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            tabErrors[targetTab] = failure.localizedMessage ?: "读取用量失败"
        } finally {
            loading = false
        }
    }
    // 额度双阶段刷新：先毫秒级读取本地缓存与内存账本 5h/7d 统计，再并行异步刷新 Codex 与 Antigravity 云端配额，绝不卡住首屏；
    // 一旦检测到账号切换（accountVersion 变化），立即清掉旧账号快照并强制拉取云端实时配额。
    LaunchedEffect(runtime.ready, mainTab, tick, manualRefresh, accountVersion) {
        if (!runtime.ready || mainTab != "overview") return@LaunchedEffect
        if (UsageScreenCache.lastAccountVersion != accountVersion) {
            UsageScreenCache.clearQuotas()
            agentQuotasJson = null
            codexLimits = emptyList()
            claudeLimits = emptyList()
        }
        runCatching {
            app.conversations.hub.refreshAccountQuotas(fast = true).optJSONObject("quotas")
        }.getOrNull()?.let { fastQuotas ->
            UsageScreenCache.agentQuotasJson = fastQuotas
            agentQuotasJson = fastQuotas
        }
    }
    val codexConnected = runtime.engineInfo?.has("codex") == true
    val claudeConnected = runtime.engineInfo?.has("claude") == true
    LaunchedEffect(runtime.ready, mainTab, manualRefresh, accountVersion, codexConnected, claudeConnected) {
        if (!runtime.ready || mainTab != "overview") return@LaunchedEffect
        val accountChanged = UsageScreenCache.lastAccountVersion != accountVersion
        val forceLive = manualRefresh > 0 || accountChanged
        kotlinx.coroutines.coroutineScope {
            if (codexConnected) launch {
                try {
                    val limits = app.conversations.codex.rateLimits()
                    UsageScreenCache.codexLimits = limits
                    codexLimits = limits
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {}
            }
            if (claudeConnected) launch {
                try {
                    val claudeKey = app.conversations.conversations.value.keys.firstOrNull { it.engine == EngineKind.CLAUDE }
                        ?: app.conversations.summaries.value.firstOrNull { it.key.engine == EngineKind.CLAUDE }?.key
                    if (claudeKey != null) {
                        val rep = app.conversations.claude.usageReport(claudeKey)
                        if (rep.windows.isNotEmpty()) {
                            UsageScreenCache.claudeLimits = rep.windows
                            claudeLimits = rep.windows
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {}
            }
            launch {
                try {
                    val liveQuotas = app.conversations.hub.refreshAccountQuotas(
                        fast = false,
                        force = forceLive,
                    ).optJSONObject("quotas")
                    if (liveQuotas != null) {
                        UsageScreenCache.agentQuotasJson = liveQuotas
                        UsageScreenCache.lastAccountVersion = accountVersion
                        agentQuotasJson = liveQuotas
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {}
            }
        }
    }
    val activeData = UsageScreenCache.get(query)
        ?: tabResults[mainTab]
        ?: tabResults["overview"]
        ?: emptyUsage
    val liveSessions by remember(app) {
        app.conversations.conversations.map { states ->
            states.mapValues { (_, state) ->
                LiveUsageSession(state.summary, state.model, state.running, state.tokenUsage)
            }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }.collectAsState(initial = emptyMap())

    fun clearFilters() {
        filterAgent = null; filterProviderId = null; filterProviderLabel = null
        filterModel = null; filterDay = null; filterSessionId = null; filterSessionLabel = null
        filterSource = null; failedOnly = false; searchInput = ""
    }

    SubPageScaffold(
        title = "用量与费用",
        onBack = onBack,
        snackbar = snackbar,
        loading = loading,
        scrollable = false,
        actions = {
            if (runtime.ready) {
                IconButton(enabled = !loading, onClick = { manualRefresh++ }) {
                    SolIcon(GaliaisIcons.Refresh, contentDescription = "刷新用量", tint = if (!loading) G.inkMuted else G.inkSubtle, modifier = Modifier.size(20.dp))
                }
                if (activeData.totals.requests > 0) {
                    Box {
                        IconButton(onClick = { topMenuOpen = true }) {
                            SolIcon(GaliaisIcons.MoreHoriz, contentDescription = "更多用量操作", tint = G.inkMuted, modifier = Modifier.size(20.dp))
                        }
                        GaliaisDropdownMenu(expanded = topMenuOpen, onDismissRequest = { topMenuOpen = false }) {
                            Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                GaliaisMenuRow(title = "导出 CSV 报表", icon = GaliaisIcons.Download, onClick = {
                                    topMenuOpen = false
                                    scope.launch {
                                        runCatching {
                                            app.conversations.hub.exportUsageCsv(
                                                period = period,
                                                agent = filterAgent,
                                                providerId = filterProviderId,
                                                model = filterModel,
                                                day = filterDay,
                                                sessionId = filterSessionId,
                                                source = filterSource,
                                                failedOnly = failedOnly,
                                                search = debouncedSearch.ifBlank { null },
                                            )
                                        }.onSuccess { res ->
                                            val csv = res.optString("csv")
                                            val count = res.optInt("count")
                                            val fname = res.optString("filename", "$APP_NAME-usage.csv").replace(Regex("[^a-zA-Z0-9._-]"), "_")
                                            if (csv.length <= 128_000) {
                                                clipboard.setClipEntry(ClipData.newPlainText(fname, csv).toClipEntry())
                                            }
                                            runCatching {
                                                val csvFile = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                    val exportDir = java.io.File(context.cacheDir, "exports").apply { mkdirs() }
                                                    java.io.File(exportDir, fname).also { it.writeText(csv, Charsets.UTF_8) }
                                                }
                                                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", csvFile)
                                                val share = Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/csv"
                                                    putExtra(Intent.EXTRA_SUBJECT, fname)
                                                    putExtra(Intent.EXTRA_STREAM, uri)
                                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                                }
                                                context.startActivity(Intent.createChooser(share, "导出用量 CSV · $count 条记录"))
                                            }.onSuccess {
                                                app.conversations.notify("已生成 CSV 文件 · $count 条记录")
                                            }.onFailure { err ->
                                                app.conversations.notify("文件分享失败：${err.message}")
                                            }
                                        }.onFailure { app.conversations.notify("导出失败：${it.message}") }
                                    }
                                })
                                GaliaisMenuRow(title = "清空用量账本", tintOverride = G.danger, onClick = {
                                    topMenuOpen = false
                                    confirmClear = true
                                })
                            }
                        }
                    }
                }
            }
        },
    ) {
        SegmentedPillBar(
            options = listOf("overview" to "概览", "requests" to "请求", "sessions" to "会话", "context" to "上下文"),
            selected = mainTab,
            onSelect = { mainTab = it },
        )

        val spacing = D.space(10.dp)
        AnimatedExpandable(expanded = mainTab != "context") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(D.space(8.dp)),
            ) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items(
                        listOf("today" to "今天", "24h" to "24h", "7d" to "7天", "30d" to "30天", "all" to "全部"),
                        key = { it.first },
                        contentType = { "period-chip" },
                    ) { (key, label) ->
                        SelectableChip(text = label, selected = period == key, onClick = { period = key; filterDay = null })
                    }
                }

                AnimatedExpandable(expanded = hasAnyFilter) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        filterDay?.let { d -> CompactActionButton(text = "日期 $d ✕", tonal = true, onClick = { filterDay = null }) }
                        filterAgent?.let { a -> CompactActionButton(text = "Agent: ${displayAgentName(a)} ✕", tonal = true, onClick = { filterAgent = null }) }
                        filterProviderId?.let { CompactActionButton(text = "服务商: ${filterProviderLabel ?: it} ✕", tonal = true, onClick = { filterProviderId = null; filterProviderLabel = null }) }
                        filterModel?.let { m -> CompactActionButton(text = "模型: $m ✕", tonal = true, onClick = { filterModel = null }) }
                        filterSessionId?.let { CompactActionButton(text = "会话: ${filterSessionLabel ?: it.take(8)} ✕", tonal = true, onClick = { filterSessionId = null; filterSessionLabel = null }) }
                        filterSource?.let { s -> CompactActionButton(text = "来源: ${if (s == "direct") "官方直连" else "本地网关"} ✕", tonal = true, onClick = { filterSource = null }) }
                        if (failedOnly) CompactActionButton(text = "仅看异常 ✕", danger = true, onClick = { failedOnly = false })
                        CompactActionButton(text = "清除全部筛选", onClick = ::clearFilters)
                    }
                }

                if (!runtime.ready) {
                    CrispCard {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                "启动运行环境后可查看用量记录。",
                                style = SolTheme.typography.bodySmall,
                                color = G.inkMuted,
                                modifier = Modifier.weight(1f),
                            )
                            if (!runtime.busy && runtime.bound) {
                                TagPill("启动环境", fg = G.onAccent, bg = G.accent, onClick = app.runtime::start)
                            }
                        }
                    }
                }
            }
        }

        KeepAliveTabHost(
            activeTab = mainTab,
            tabOrder = listOf("overview", "requests", "sessions", "context"),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { tab ->
            val listState = rememberLazyListState()
            val tabQuery = queryFor(tab)
            val tabResult = UsageScreenCache.get(tabQuery) ?: tabResults[tab]
            val tabData = tabResult ?: emptyUsage
            val tabError = tabErrors[tab]
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().solLazyListEdgeFade(listState),
                verticalArrangement = Arrangement.spacedBy(spacing),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                tabError?.let { reason ->
                    item(key = "usage-error-$tab") {
                        CrispCard(verticalSpacing = SolSpacing.Sm) {
                            Text("用量读取失败 · $reason", style = SolTheme.typography.bodySmall, color = G.danger)
                            CompactActionButton("重试", onClick = { tick++ })
                        }
                    }
                }
                if ((runtime.ready || tab == "context") &&
                    (tabResult != null || tab == "requests" || tab == "sessions" || tab == "context")) {
                    when (tab) {
                        "overview" -> usageOverview(
                            totals = tabData.totals,
                            codexLimits = codexLimits,
                            claudeLimits = claudeLimits,
                            agentQuotas = agentQuotasJson,
                            heatmap = tabData.heatmap,
                            daily = tabData.daily,
                            filterDay = filterDay,
                            chartMetric = chartMetric,
                            onChartMetricChange = { chartMetric = it },
                            onSelectDay = { day ->
                                filterDay = if (filterDay == day) null else day
                                if (filterDay != null) { period = "all"; mainTab = "requests" }
                            },
                            breakdownTab = breakdownTab,
                            onBreakdownTabChange = { breakdownTab = it },
                            byProvider = tabData.byProvider,
                            byAgent = tabData.byAgent,
                            byModel = tabData.byModel,
                            onDrillProvider = { row ->
                                filterProviderId = row.id; filterProviderLabel = row.name; mainTab = "requests"
                            },
                            onDrillAgent = { row ->
                                filterAgent = row.id; mainTab = "requests"
                            },
                            onDrillModel = { row ->
                                filterModel = row.id; mainTab = "requests"
                            },
                        )
                        "requests" -> usageRequests(
                            rows = tabData.recent,
                            totalMatched = tabData.totalMatched,
                            search = searchInput,
                            onSearchChange = { searchInput = it },
                            failedOnly = failedOnly,
                            onToggleFailed = { failedOnly = !failedOnly },
                            selectedSource = filterSource,
                            onSelectSource = { src -> filterSource = if (filterSource == src) null else src },
                            facetAgents = tabData.facetAgents,
                            selectedAgent = filterAgent,
                            onSelectAgent = { filterAgent = if (filterAgent == it) null else it },
                            facetProviders = tabData.facetProviders,
                            selectedProviderId = filterProviderId,
                            onSelectProvider = { id, label ->
                                if (filterProviderId == id) { filterProviderId = null; filterProviderLabel = null }
                                else { filterProviderId = id; filterProviderLabel = label }
                            },
                            facetModels = tabData.facetModels,
                            selectedModel = filterModel,
                            onSelectModel = { filterModel = if (filterModel == it) null else it },
                            onInspect = { inspectRow = it },
                            showEmpty = tabResult != null,
                        )
                        "sessions" -> usageSessions(
                            sessions = tabData.bySession,
                            liveById = liveSessions.values.associateBy { it.summary.key.id },
                            onDrillSession = { sid, label ->
                                filterSessionId = sid; filterSessionLabel = label; mainTab = "requests"
                            },
                            onOpenConversation = onOpenConversation,
                            showEmpty = tabResult != null,
                        )
                        else -> usageContext(
                            conversations = liveSessions,
                            ledgerSessions = tabData.bySession,
                            totals = tabData.totals,
                            runtimeReady = runtime.ready,
                            onCompact = { key -> app.conversations.compact(key) },
                            onOpenConversation = onOpenConversation,
                        )
                    }
                }
            }
        }
    }
    inspectRow?.let { row ->
        UsageRequestDetailSheet(row = row, onDismiss = { inspectRow = null }, onCopyJson = {
            scope.launch {
                val json = withContext(Dispatchers.Default) { row.rawJson.toString(2) }
                clipboard.setClipEntry(ClipData.newPlainText("usage-record", json).toClipEntry())
                app.conversations.notify("已复制单条请求 JSON 详情")
            }
        })
    }

    if (confirmClear) {
        val canClearFiltered = hasAnyFilter || period != "all"
        GaliaisAlertDialog(
            title = "清空本地用量账本？",
            titleColor = G.danger,
            onDismissRequest = { confirmClear = false },
            confirmButton = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (canClearFiltered) {
                        CompactActionButton(text = "仅清当前筛选", danger = true, onClick = {
                            confirmClear = false
                            scope.launch {
                                runCatching {
                                    app.conversations.hub.clearUsageLedger(
                                        agent = filterAgent,
                                        providerId = filterProviderId,
                                        model = filterModel,
                                        day = filterDay,
                                        sessionId = filterSessionId,
                                        source = filterSource,
                                        period = period,
                                        failedOnly = failedOnly,
                                        search = debouncedSearch.ifBlank { null },
                                    )
                                }.onSuccess { res -> UsageScreenCache.clearSummaries(); tabResults.clear(); tabErrors.clear(); clearFilters(); tick++; app.conversations.notify("已清除 ${res.optInt("removed")} 条筛选记录") }
                                    .onFailure { app.conversations.notify("清除失败：${it.message}") }
                            }
                        })
                    }
                    CompactActionButton(text = "清空全部", danger = true, onClick = {
                        confirmClear = false
                        scope.launch {
                            runCatching { app.conversations.hub.clearUsageLedger() }
                                .onSuccess { UsageScreenCache.clearSummaries(); tabResults.clear(); tabErrors.clear(); clearFilters(); tick++; app.conversations.notify("已清空全部本地用量账本") }
                                .onFailure { app.conversations.notify("清空失败：${it.message}") }
                        }
                    })
                }
            },
            dismissButton = { CompactActionButton(text = "取消", ghost = true, onClick = { confirmClear = false }) },
        ) {
            Text(
                if (canClearFiltered) "可仅清除当前筛选命中的记录，或清空全部历史账本，不可撤销。"
                else "将清空全部历史 Token、耗时与费用记录，不可撤销。",
                style = SolTheme.typography.bodyMedium,
                color = G.inkMuted,
            )
        }
    }
}

private fun LazyListScope.usageOverview(
    totals: UsageTotals,
    codexLimits: List<RateLimitSummary>,
    claudeLimits: List<RateLimitSummary> = emptyList(),
    agentQuotas: JSONObject?,
    heatmap: List<UsageHeatmapCell>,
    daily: List<UsageGroupRow>,
    filterDay: String?,
    chartMetric: String,
    onChartMetricChange: (String) -> Unit,
    onSelectDay: (String) -> Unit,
    breakdownTab: String,
    onBreakdownTabChange: (String) -> Unit,
    byProvider: List<UsageGroupRow>,
    byAgent: List<UsageGroupRow>,
    byModel: List<UsageGroupRow>,
    onDrillProvider: (UsageGroupRow) -> Unit,
    onDrillAgent: (UsageGroupRow) -> Unit,
    onDrillModel: (UsageGroupRow) -> Unit,
) {
    item {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UsageKpiCard(
                title = "总 Token",
                value = fmtCompactTokens(totals.totalTokens),
                subtitle = "入 ${fmtCompactTokens(totals.inputTokens)} · 出 ${fmtCompactTokens(totals.outputTokens)}",
                modifier = Modifier.weight(1f),
            )
            UsageKpiCard(
                title = "预估费用",
                value = fmtUsd(totals.costUsd),
                subtitle = "网关 ${totals.gatewayCount} · 直连 ${totals.directCount}" +
                    if (totals.estimatedCount > 0) " · 估 ${totals.estimatedCount}" else "",
                modifier = Modifier.weight(1f),
            )
        }
    }
    item {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UsageKpiCard(
                title = "缓存命中率",
                value = if (totals.inputTokens > 0L) fmtRatePct(totals.cacheHitRate) else "—",
                subtitle = "读 ${fmtCompactTokens(totals.cacheReadTokens)} · 写 ${fmtCompactTokens(totals.cacheWriteTokens)}",
                modifier = Modifier.weight(1f),
            )
            UsageKpiCard(
                title = "请求 / 成功率",
                value = "${totals.requests} · ${fmtRatePct(totals.successRate)}",
                subtitle = buildString {
                    append("成功 ${totals.succeeded}")
                    if (totals.errors > 0) append(" · 错 ${totals.errors}")
                    if (totals.cancelled > 0) append(" · 停 ${totals.cancelled}")
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
    item {
        CrispCard(padding = PaddingValues(12.dp)) {
            val perfSummary = buildString {
                append("吞吐与延迟详情")
                if (totals.avgTps > 0.0) append(" · ${String.format(Locale.US, "%.1f", totals.avgTps)} tok/s")
                if (totals.avgTtftMs > 0) append(" · TTFT ${fmtDurationMs(totals.avgTtftMs)}")
            }
            Collapsible(title = perfSummary, initiallyOpen = false) {
                Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        UsageKpiCard(
                            title = "纯解码吞吐",
                            value = if (totals.avgTps > 0.0) "${String.format(Locale.US, "%.1f", totals.avgTps)} tok/s" else "—",
                            subtitle = if (totals.tpsSampleCount > 0)
                                "中位 ${String.format(Locale.US, "%.1f", totals.medianTps)} · 峰 ${String.format(Locale.US, "%.1f", totals.peakTps)}"
                            else "需流式生成 ≥100ms",
                            modifier = Modifier.weight(1f),
                        )
                        UsageKpiCard(
                            title = "端到端速率",
                            value = if (totals.e2eAvgTps > 0.0) "${String.format(Locale.US, "%.1f", totals.e2eAvgTps)} tok/s" else "—",
                            subtitle = "总输出量 / API 总耗时，含首字等待",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        UsageKpiCard(
                            title = "首字延迟 TTFT",
                            value = fmtDurationMs(totals.avgTtftMs),
                            subtitle = if (totals.ttftSampleCount > 0)
                                "P50 ${fmtDurationMs(totals.p50TtftMs)} · P95 ${fmtDurationMs(totals.p95TtftMs)}"
                            else "暂无流式首字样本",
                            modifier = Modifier.weight(1f),
                        )
                        UsageKpiCard(
                            title = "API 响应延迟",
                            value = fmtDurationMs(totals.avgLatencyMs),
                            subtitle = if (totals.p50LatencyMs > 0)
                                "P50 ${fmtDurationMs(totals.p50LatencyMs)} · P95 ${fmtDurationMs(totals.p95LatencyMs)}"
                            else "暂无延迟样本",
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
    if (totals.totalTokens > 0L) {
        item {
            CrispCard(padding = PaddingValues(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Token 构成", style = SolTheme.typography.labelMedium, color = G.ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text("${fmtExactTokens(totals.totalTokens)} tokens", style = SolTextRole.Code.style(), color = G.accent, fontWeight = FontWeight.SemiBold)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        TagPill("未缓存入 ${fmtExactTokens(totals.uncachedInputTokens)}", fg = G.ink, bg = G.surfaceSubtle)
                        TagPill("缓存读 ${fmtExactTokens(totals.cacheReadTokens)}", fg = G.success, bg = G.successTint)
                        if (totals.cacheWriteTokens > 0L) TagPill("缓存写 ${fmtExactTokens(totals.cacheWriteTokens)}", fg = G.warning, bg = G.warningTint)
                        TagPill("总输出 ${fmtExactTokens(totals.outputTokens)}", fg = G.accent, bg = G.accentContainer)
                        if (totals.reasoningTokens > 0L) TagPill("含推理用量 ${fmtExactTokens(totals.reasoningTokens)}", fg = G.claude, bg = G.claudeTint)
                        if (totals.uniqueSessions > 0) TagPill("覆盖 ${totals.uniqueSessions} 会话", fg = G.inkMuted, bg = G.surfaceSubtle)
                    }
                }
            }
        }
    }
    if (agentQuotas != null || codexLimits.isNotEmpty() || claudeLimits.isNotEmpty()) {
        item {
            SectionLabel("三 Agent 实时额度与窗口消耗")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf(
                        Triple("antigravity", "Antigravity", G.accent),
                        Triple("claude", "Claude Code", G.claude),
                        Triple("codex", "Codex", G.codex),
                    ).forEachIndexed { idx, (agId, agLabel, agColor) ->
                        if (idx > 0) Hairline()
                        val q = agentQuotas?.optJSONObject(agId)
                        val fivePct = if (q != null && q.has("fiveHourUsedPercent") && !q.isNull("fiveHourUsedPercent")) q.optInt("fiveHourUsedPercent", -1) else -1
                        val weekPct = if (q != null && q.has("weeklyUsedPercent") && !q.isNull("weeklyUsedPercent")) q.optInt("weeklyUsedPercent", -1) else -1
                        val fiveTok = q?.optLong("fiveHourTokens", 0L) ?: 0L
                        val fiveReq = q?.optInt("fiveHourRequests", 0) ?: 0
                        val weekTok = q?.optLong("weeklyTokens", 0L) ?: 0L
                        val weekReq = q?.optInt("weeklyRequests", 0) ?: 0
                        val qEmail = q?.let { obj -> if (obj.isNull("email")) null else obj.optString("email").trim().takeIf { it.isNotEmpty() && !it.equals("null", true) && !it.equals("undefined", true) } }
                        val qTier = accountTierLabel(q?.let { obj -> if (obj.isNull("tier")) null else obj.optString("tier") })
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    if (qEmail != null) "$agLabel · $qEmail" else agLabel,
                                    style = SolTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = G.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (qTier.isNotEmpty()) {
                                    val (tierFg, tierBg) = when (accountTierTone(qTier)) {
                                        AccountTierTone.PREMIUM -> G.warning to G.warningTint
                                        AccountTierTone.PAID -> agColor to G.surfaceSubtle
                                        AccountTierTone.STANDARD -> G.inkMuted to G.surfaceSubtle
                                    }
                                    TagPill(qTier, fg = tierFg, bg = tierBg)
                                }
                                Text(
                                    "近 5 小时 · ${fmtCompactTokens(fiveTok)} · $fiveReq 次 | 近 7 天 · ${fmtCompactTokens(weekTok)} · $weekReq 次",
                                    style = SolTextRole.CodeCaption.style(),
                                    color = G.inkMuted,
                                )
                            }
                            val quotaWindows = com.galiais.agent.engine.parseAntigravityUsageWindows(q)
                            val liveAgentLimits = when (agId) {
                                "codex" -> codexLimits
                                "claude" -> claudeLimits
                                else -> emptyList()
                            }
                            if (liveAgentLimits.isNotEmpty()) {
                                liveAgentLimits.forEach { rl ->
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(rl.label, style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                                            Text(rl.formattedPercent() + (rl.resetsAt?.let { " · 重置 $it" } ?: ""), style = SolTextRole.CodeCaption.style(), color = if (rl.usedPercent >= 85) G.danger else G.inkMuted)
                                        }
                                        SolLinearProgress(
                                            progress = rl.progressFraction(),
                                            modifier = Modifier.fillMaxWidth(),
                                            color = if (rl.usedPercent >= 85) G.danger else if (rl.usedPercent >= 65) G.warning else agColor,
                                            trackColor = G.surfaceSubtle,
                                            height = 5.dp,
                                            shape = CircleShape,
                                        )
                                    }
                                }
                            } else if (quotaWindows.isNotEmpty()) {
                                quotaWindows.forEach { rl ->
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(rl.label, style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                                            Text(
                                                rl.formattedPercent() + (rl.resetsAt?.let { " · 重置 $it" } ?: ""),
                                                style = SolTextRole.CodeCaption.style(),
                                                color = if (rl.usedPercent >= 85) G.danger else G.inkMuted,
                                            )
                                        }
                                        SolLinearProgress(
                                            progress = rl.progressFraction(),
                                            modifier = Modifier.fillMaxWidth(),
                                            color = if (rl.usedPercent >= 85) G.danger else if (rl.usedPercent >= 65) G.warning else agColor,
                                            trackColor = G.surfaceSubtle,
                                            height = 5.dp,
                                            shape = CircleShape,
                                        )
                                    }
                                }
                            } else if (fivePct >= 0 || weekPct >= 0) {
                                val pct = if (fivePct >= 0) fivePct else weekPct
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(if (fivePct >= 0) "5h 实时配额已用" else "周配额已用", style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                                    Text("$pct% · 剩余 ${100 - pct}%", style = SolTextRole.CodeCaption.style(), color = if (pct >= 85) G.danger else G.inkMuted)
                                }
                                SolLinearProgress(
                                    progress = (pct / 100f).coerceIn(0f, 1f),
                                    modifier = Modifier.fillMaxWidth(),
                                    color = if (pct >= 85) G.danger else if (pct >= 65) G.warning else agColor,
                                    trackColor = G.surfaceSubtle,
                                    height = 5.dp,
                                    shape = CircleShape,
                                )
                            }
                            val g1Obj = if (agId == "antigravity") q?.optJSONObject("g1Credits") else null
                            if (g1Obj != null) {
                                val parts = buildList {
                                    if (g1Obj.has("availablePromptCredits") && !g1Obj.isNull("availablePromptCredits")) {
                                        add("Prompt ${g1Obj.optLong("availablePromptCredits")}")
                                    }
                                    if (g1Obj.has("availableFlowCredits") && !g1Obj.isNull("availableFlowCredits")) {
                                        add("Flow ${g1Obj.optLong("availableFlowCredits")}")
                                    }
                                    if (g1Obj.has("availableFlexCredits") && !g1Obj.isNull("availableFlexCredits")) {
                                        add("Flex ${g1Obj.optLong("availableFlexCredits")}")
                                    }
                                }
                                if (parts.isNotEmpty()) {
                                    Text(
                                        "Google One AI 积分：${parts.joinToString(" · ")}",
                                        style = SolTextRole.CodeCaption.style(),
                                        color = G.inkMuted,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (heatmap.isNotEmpty()) {
        item {
            UsageHeatmapCard(cells = heatmap, selectedDay = filterDay, onSelectDay = onSelectDay)
        }
    }
    if (daily.isNotEmpty()) {
        item {
            var dailyVizMode by remember { mutableStateOf("line") }
            SectionHeader(
                title = "每日趋势 · 近 ${daily.size} 天",
                modifier = Modifier.padding(bottom = D.space(SolSpacing.Xs)),
            ) {
                SelectableChip("Token", selected = chartMetric == "tokens", onClick = { onChartMetricChange("tokens") })
                SelectableChip("费用", selected = chartMetric == "cost", onClick = { onChartMetricChange("cost") })
                SelectableChip("请求", selected = chartMetric == "requests", onClick = { onChartMetricChange("requests") })
            }
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SegmentedPillBar(
                        options = listOf("line" to "折线趋势", "bar" to "柱状图", "list" to "明细列表"),
                        selected = dailyVizMode,
                        onSelect = { dailyVizMode = it },
                        compact = true,
                    )
                    val recent = remember(daily) { daily.takeLast(14) }
                    val chartColor = when (chartMetric) { "cost" -> G.claude; "requests" -> G.codex; else -> G.accent }
                    val chartUnit = when (chartMetric) { "cost" -> "$"; "requests" -> "次"; else -> "" }
                    val chartSeries = remember(recent, chartMetric, chartColor) {
                        listOf(
                            NativeChartSeries(
                                name = when (chartMetric) { "cost" -> "费用"; "requests" -> "请求"; else -> "Token" },
                                values = recent.map { d ->
                                    when (chartMetric) {
                                        "cost" -> d.costUsd
                                        "requests" -> d.requests.toDouble()
                                        else -> d.totalTokens.toDouble()
                                    }
                                },
                                color = chartColor,
                            ),
                        )
                    }
                    val chartLabels = remember(recent) { recent.map { it.id.takeLast(5) } }
                    AnimatedTabContent(
                        targetState = dailyVizMode,
                        tabOrder = listOf("line", "bar", "list"),
                        modifier = Modifier.fillMaxWidth(),
                        label = "usageDailyViz",
                    ) { vizMode ->
                        when (vizMode) {
                            "line" -> NativeLineAreaChart(
                                labels = chartLabels,
                                series = chartSeries,
                                unit = chartUnit,
                                filled = true,
                                onSelectIndex = { idx -> recent.getOrNull(idx)?.let { onSelectDay(it.id) } },
                            )
                            "bar" -> NativeBarChart(
                                labels = chartLabels,
                                series = chartSeries,
                                unit = chartUnit,
                                onSelectIndex = { idx -> recent.getOrNull(idx)?.let { onSelectDay(it.id) } },
                            )
                            else -> {
                                val maxVal = when (chartMetric) {
                                    "cost" -> daily.maxOf { it.costUsd }.coerceAtLeast(0.0001)
                                    "requests" -> daily.maxOf { it.requests.toDouble() }.coerceAtLeast(1.0)
                                    else -> daily.maxOf { it.totalTokens.toDouble() }.coerceAtLeast(1.0)
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    daily.takeLast(12).reversed().forEach { d ->
                                        val curVal = when (chartMetric) {
                                            "cost" -> d.costUsd
                                            "requests" -> d.requests.toDouble()
                                            else -> d.totalTokens.toDouble()
                                        }
                                        val frac = (curVal / maxVal).toFloat().coerceIn(0.03f, 1f)
                                        val activeDay = filterDay == d.id
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .clip(D.shape(6.dp))
                                                .background(if (activeDay) G.accentContainer.copy(alpha = 0.55f) else androidx.compose.ui.graphics.Color.Transparent)
                                                .clickable { onSelectDay(d.id) }
                                                .padding(horizontal = 4.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                d.id.takeLast(5),
                                                style = SolTextRole.CodeCaption.style(),
                                                color = if (activeDay) G.accent else G.inkMuted,
                                                fontWeight = if (activeDay) FontWeight.Bold else FontWeight.Normal,
                                                maxLines = 1,
                                                modifier = Modifier.width(40.dp),
                                            )
                                            Box(Modifier.weight(1f).height(10.dp).clip(CircleShape).background(G.surfaceSubtle)) {
                                                Box(Modifier.fillMaxWidth(frac).height(10.dp).clip(CircleShape).background(chartColor))
                                            }
                                            val rightText = when (chartMetric) {
                                                "requests" -> "${d.requests} 次" + if (d.errors > 0) " · 错误 ${d.errors} 次" else ""
                                                else -> "${fmtCompactTokens(d.totalTokens)} · ${fmtUsd(d.costUsd)}"
                                            }
                                            Text(
                                                rightText,
                                                style = SolTextRole.CodeCaption.style(),
                                                color = G.ink,
                                                maxLines = 1,
                                                textAlign = TextAlign.End,
                                                modifier = Modifier.widthIn(min = 84.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    item(key = "overview-breakdown-tabs") {
        SegmentedPillBar(
            options = listOf("provider" to "按服务商", "agent" to "按 Agent", "model" to "按模型"),
            selected = breakdownTab,
            onSelect = onBreakdownTabChange,
        )
    }
    item(key = "overview-breakdown-card") {
        KeepAliveTabHost(
            activeTab = breakdownTab,
            tabOrder = listOf("provider", "agent", "model"),
            modifier = Modifier.fillMaxWidth(),
        ) { activeBreakdown ->
            when (activeBreakdown) {
                "agent" -> UsageBreakdownCard("按 Agent 统计", byAgent, onDrillAgent)
                "model" -> UsageBreakdownCard("按模型统计", byModel, onDrillModel)
                else -> UsageBreakdownCard("按服务商统计", byProvider, onDrillProvider)
            }
        }
    }
}
@Composable
internal fun UsageKpiCard(title: String, value: String, subtitle: String, modifier: Modifier = Modifier) {
    CrispCard(modifier = modifier, padding = PaddingValues(11.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(value, style = SolTextRole.CodeHeading.style(), fontWeight = FontWeight.Bold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = SolTheme.typography.labelSmall, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun UsageHeatmapCard(
    cells: List<UsageHeatmapCell>,
    selectedDay: String?,
    onSelectDay: (String) -> Unit,
) {
    val activeDays = remember(cells) { cells.count { it.requests > 0 } }
    val weeks = remember(cells) { cells.chunked(7) }
    var inspectedCell by remember(cells, selectedDay) {
        mutableStateOf(cells.firstOrNull { it.day == selectedDay })
    }
    val rowWeekdays = remember(cells) {
        val cal = java.util.Calendar.getInstance()
        val labels = arrayOf("日", "一", "二", "三", "四", "五", "六")
        (0 until 7).map { idx ->
            val dayStr = cells.getOrNull(idx)?.day
            if (dayStr.isNullOrBlank()) ""
            else UiTimeFormat.parseDateIso(dayStr)?.let { d ->
                cal.time = d
                labels[(cal.get(java.util.Calendar.DAY_OF_WEEK) - 1).coerceIn(0, 6)]
            }.orEmpty()
        }
    }
    SectionLabel("近 12 周活跃热力图 · $activeDays 天活跃")
    CrispCard(padding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val colCount = weeks.size.coerceAtLeast(1)
                val axisW = 16.dp
                val axisGap = 6.dp
                val cellGap = 4.dp
                val gridAvailW = (maxWidth - axisW - axisGap).coerceAtLeast(120.dp)
                val rawCellSize = (gridAvailW - cellGap * (colCount - 1)) / colCount
                val useFixedSpread = rawCellSize > 26.dp
                val cellSize = rawCellSize.coerceIn(10.dp, 26.dp)
                val cellRadius = if (cellSize >= 20.dp) 5.dp else 4.dp
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(axisGap),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.width(axisW),
                        verticalArrangement = Arrangement.spacedBy(cellGap),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        for (r in 0 until 7) {
                            Box(modifier = Modifier.height(cellSize), contentAlignment = Alignment.Center) {
                                if (r == 0 || r == 2 || r == 4 || r == 6) {
                                    Text(
                                        text = rowWeekdays.getOrElse(r) { "" },
                                        style = SolTextRole.Metadata.style(),
                                        color = G.inkSubtle,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = if (useFixedSpread) Arrangement.SpaceBetween else Arrangement.spacedBy(cellGap),
                    ) {
                        weeks.forEach { week ->
                            val colMod = if (useFixedSpread) Modifier.width(cellSize) else Modifier.weight(1f)
                            Column(modifier = colMod, verticalArrangement = Arrangement.spacedBy(cellGap)) {
                                for (r in 0 until 7) {
                                    val cell = week.getOrNull(r)
                                    if (cell == null) {
                                        Spacer(Modifier.fillMaxWidth().aspectRatio(1f))
                                    } else {
                                        val isSelected = selectedDay == cell.day || inspectedCell?.day == cell.day
                                        val bg = when (cell.level) {
                                            0 -> G.surfaceSubtle
                                            1 -> G.accent.copy(alpha = 0.22f)
                                            2 -> G.accent.copy(alpha = 0.45f)
                                            3 -> G.accent.copy(alpha = 0.72f)
                                            else -> G.accent
                                        }
                                        Surface(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .aspectRatio(1f)
                                                .clip(RoundedCornerShape(cellRadius))
                                                .clickable {
                                                    inspectedCell = if (inspectedCell?.day == cell.day) null else cell
                                                },
                                            shape = RoundedCornerShape(cellRadius),
                                            color = bg,
                                            border = if (isSelected) BorderStroke(D.borderFocused, G.ink) else if (cell.errors > 0 && cell.requests > 0) BorderStroke(D.borderWidth, G.danger.copy(alpha = 0.6f)) else null,
                                        ) {}
                                    }
                                }
                            }
                        }
                    }
                }
            }
            inspectedCell?.let { cell ->
                Surface(Modifier.fillMaxWidth(), shape = D.shape(9.dp), color = G.surfaceSubtle) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "${cell.day} · ${cell.requests} 次 · ${fmtCompactTokens(cell.tokens)} · ${fmtUsd(cell.costUsd)}",
                            style = SolTextRole.CodeCaption.style(),
                            color = G.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (cell.requests > 0) {
                            CompactActionButton(text = "查看请求 ▸", tonal = true, onClick = { onSelectDay(cell.day) })
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(cells.firstOrNull()?.day?.takeLast(5).orEmpty(), style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
                Spacer(Modifier.weight(1f))
                Text("少", style = SolTheme.typography.labelSmall, color = G.inkSubtle)
                listOf(0, 1, 2, 3, 4).forEach { lv ->
                    val c = when (lv) {
                        0 -> G.surfaceSubtle
                        1 -> G.accent.copy(alpha = 0.22f)
                        2 -> G.accent.copy(alpha = 0.45f)
                        3 -> G.accent.copy(alpha = 0.72f)
                        else -> G.accent
                    }
                    Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(c))
                }
                Text("多", style = SolTheme.typography.labelSmall, color = G.inkSubtle)
                Spacer(Modifier.weight(1f))
                Text(cells.lastOrNull()?.day?.takeLast(5).orEmpty(), style = SolTextRole.CodeCaption.style(), color = G.inkSubtle)
            }
        }
    }
}
