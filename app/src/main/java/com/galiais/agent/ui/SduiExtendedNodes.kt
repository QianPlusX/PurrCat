package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolSearchField
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolTabs
import com.galiais.agent.ui.ds.SolSegmentItem
import com.galiais.agent.ui.ds.SolSegmentedControl
import com.galiais.agent.ui.ds.SolField
import com.galiais.agent.ui.ds.SolAvatar
import com.galiais.agent.ui.ds.SolCheckbox
import com.galiais.agent.ui.ds.SolBadge
import com.galiais.agent.ui.ds.SolSelectOption
import com.galiais.agent.ui.ds.SolChip
import com.galiais.agent.ui.ds.SolRadio
import com.galiais.agent.ui.ds.SolCombobox
import com.galiais.agent.ui.ds.SolCompareSlider
import com.galiais.agent.ui.ds.SolNumberField
import com.galiais.agent.ui.ds.SolDisclosure
import com.galiais.agent.ui.ds.SolTaskRow
import com.galiais.agent.ui.ds.SolToolChip
import com.galiais.agent.ui.ds.SolCitationItem
import com.galiais.agent.ui.ds.SolCitationStrip
import com.galiais.agent.ui.ds.SolCard
import com.galiais.agent.ui.ds.SolStepper
import com.galiais.agent.ui.ds.SolStepItem
import com.galiais.agent.ui.ds.SolSlider
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.ClipData
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.arr
import com.galiais.agent.engine.objects
import com.galiais.agent.ui.ds.SolAgentBranchGraph
import com.galiais.agent.ui.ds.SolBanner
import com.galiais.agent.ui.ds.SolBranchNode
import com.galiais.agent.ui.ds.SolBreadcrumb
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolCallout
import com.galiais.agent.ui.ds.SolContextMeter
import com.galiais.agent.ui.ds.SolEmptyState
import com.galiais.agent.ui.ds.SolFlowEdge
import com.galiais.agent.ui.ds.SolFlowNode
import com.galiais.agent.ui.ds.SolFlowchartCanvas
import com.galiais.agent.ui.ds.SolKbd
import com.galiais.agent.ui.ds.SolMeter
import com.galiais.agent.ui.ds.SolMeterStyle
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolSkeleton
import com.galiais.agent.ui.ds.SolStatusKind
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.SolTraceSpan
import com.galiais.agent.ui.ds.SolTraceWaterfall
import com.galiais.agent.ui.ds.resolveSolMeterTone
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private fun safeFiniteDouble(value: Double, fallback: Double = 0.0): Double =
    if (value.isFinite()) value else fallback

/** 允许聊天气泡内的原生 SDUI 与 HTML/React 组件将交互结果直接回传给当前 Agent 会话。 */
val LocalChatPromptSender = compositionLocalOf<((String) -> Unit)?> { null }

/** 允许聊天气泡内组件触发宿主轻提示。 */
val LocalChatNotifier = compositionLocalOf<((String) -> Unit)?> { null }

private val SDUI_TEMPLATE_VAR_RE = Regex("""\{\{\s*([a-zA-Z0-9_.-]+)\s*\}\}""")

internal fun interpolateSduiTemplate(template: String, formState: Map<String, Any>): String {
    if (!template.contains("{{")) return template
    return SDUI_TEMPLATE_VAR_RE.replace(template) { m ->
        val key = m.groupValues[1]
        when (val v = formState[key]) {
            null -> ""
            is Collection<*> -> v.joinToString(", ")
            else -> v.toString()
        }
    }
}

internal fun parseSduiHexColor(raw: String): Color? {
    val s = raw.trim().removePrefix("#")
    if (s.length != 6 && s.length != 8) return null
    val parsed = s.toLongOrNull(16) ?: return null
    return if (s.length == 6) Color((0xFF000000L or parsed).toInt()) else Color(parsed.toInt())
}

internal data class ParsedSduiDocument(
    val title: String,
    val subtitle: String,
    val nodes: List<JSONObject>,
)

internal fun parseSduiDocument(raw: String, fallbackTitle: String = "交互组件"): ParsedSduiDocument? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("[")) {
        val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
        val nodes = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        if (nodes.isEmpty()) return null
        return ParsedSduiDocument(fallbackTitle, "", nodes)
    }
    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
    val title = obj.optString("title").trim().ifBlank { fallbackTitle }
    val subtitle = obj.optString("subtitle").trim()
    // A typed root owns its children and graph nodes. Only unwrap untyped document envelopes.
    if (obj.optString("type").isNotBlank() && obj.optString("type").trim().lowercase() !in setOf("document", "sdui")) {
        return ParsedSduiDocument(title, subtitle, listOf(obj))
    }
    val nodesArr = obj.optJSONArray("nodes") ?: obj.optJSONArray("children")
    if (nodesArr != null) {
        val nodes = (0 until nodesArr.length()).mapNotNull { nodesArr.optJSONObject(it) }
        return ParsedSduiDocument(title, subtitle, nodes)
    }
    return null
}

/**
 * 扩展原生 Compose SDUI 节点分发器：补齐图表、表格、标签页、折叠面板、步骤条、时间轴/泳道、
 * DAG 拓扑图、滑块、选择器、勾选清单、树形视图、Diff、警示横幅、图像对比、Markdown 与响应式网格。
 */
@Composable
@UiComposable
internal fun SduiExtendedNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier = Modifier,
): Boolean {
    val enabled = node.optBoolean("enabled", true) && !node.optBoolean("disabled")
    when (val type = node.optString("type").trim().lowercase()) {
        "checkbox" -> {
            val key = node.optString("key").ifBlank { node.optString("label", type) }
            SolCheckbox(
                checked = formState[key] as? Boolean ?: node.optBoolean("checked", node.optBoolean("value")),
                onCheckedChange = { formState[key] = it; node.optJSONObject("action")?.let(onAction) },
                label = node.optString("label", key), description = node.optString("subtitle"), enabled = enabled, modifier = modifier,
            )
        }
        "number", "number_field" -> {
            val key = node.optString("key").ifBlank { node.optString("label", "number") }
            val label = node.optString("label", key)
            SolField(label, modifier) {
                SolNumberField(
                    value = (formState[key] as? Number)?.toDouble() ?: node.optDouble("value", 0.0),
                    onValueChange = { formState[key] = it; node.optJSONObject("action")?.let(onAction) },
                    min = node.optDouble("min", 0.0), max = node.optDouble("max", 100.0),
                    step = node.optDouble("step", 1.0), unit = node.optString("unit"), enabled = enabled,
                    modifier = Modifier.semantics { contentDescription = label },
                )
            }
        }
        "avatar" -> SolAvatar(
            name = node.optString("name").ifBlank { node.optString("label", "头像") }, online = node.optBoolean("online"),
            tone = parseSduiTone(node.optString("tone")), size = node.optInt("size", 32).coerceIn(20, 96).dp, modifier = modifier,
        )
        "task", "tool" -> {
            val action = node.optJSONObject("action")?.takeIf { enabled }?.let { act -> { onAction(act) } }
            val status = parseSduiStatusKind(node.optString("status", "pending"))
            val label = node.optString("title").ifBlank { node.optString("name", node.optString("label", type)) }
            if (type == "task") SolTaskRow(
                label, status, modifier, subtitle = node.optString("subtitle"), meta = node.optString("meta"), onClick = action,
                progress = node.optDouble("progress").takeIf(Double::isFinite)?.coerceIn(0.0, 1.0)?.toFloat(),
            ) else SolToolChip(label, modifier, status, meta = node.optString("meta"), onClick = action)
        }
        "sources", "citations" -> {
            val nodeSig = node.toString()
            val raw = remember(nodeSig) { node.arr("items").objects().ifEmpty { node.arr("sources").objects() } }
            val citations = remember(raw) {
                raw.mapIndexed { i, item -> SolCitationItem(
                    i.toString(), item.optString("title", item.optString("label", "来源 ${i + 1}")),
                    item.optString("domain"), item.optString("badge"),
                ) }
            }
            SolCitationStrip(citations, onSelect = { selected ->
                val item = raw[selected.id.toInt()]
                val action = item.optJSONObject("action") ?: node.optJSONObject("action")
                if (enabled && action != null) onAction(JSONObject(action.toString()).put("sourceId", item.optString("id", selected.id)))
            }, modifier = modifier)
        }
        "chart" -> SduiChartNode(node, modifier)
        "table" -> SduiTableNode(node, onAction, modifier)
        "tabs" -> SduiTabsNode(node, formState, onAction, modifier)
        "accordion", "collapsible" -> SduiAccordionNode(node, formState, onAction, modifier)
        "stepper" -> SduiStepperNode(node, onAction, modifier)
        "timeline", "swimlane" -> SduiTimelineNode(node, onAction, modifier)
        "graph", "dag" -> SduiDagNode(node, onAction, modifier)
        "slider" -> SduiSliderNode(node, formState, onAction, modifier)
        "select", "segmented", "chips", "radio", "combobox", "multi_select" -> SduiSelectNode(node, formState, onAction, modifier)
        "checklist" -> SduiChecklistNode(node, formState, onAction, modifier)
        "tree" -> SduiTreeNode(node, onAction, modifier)
        "diff" -> SduiDiffNode(node, modifier)
        "callout", "alert" -> SduiCalloutNode(node, onAction, modifier)
        "meter" -> SduiMeterNode(node, modifier)
        "context_meter" -> SduiContextMeterNode(node, onAction, modifier)
        "banner" -> SduiBannerNode(node, onAction, modifier)
        "kbd" -> SolKbd(keys = node.optString("keys", node.optString("text")), modifier = modifier)
        "empty" -> SolEmptyState(
            title = node.optString("title", "暂无数据"),
            description = node.optString("text", node.optString("description")).takeIf { it.isNotBlank() },
            modifier = modifier,
        )
        "skeleton" -> SolSkeleton(
            modifier = modifier.fillMaxWidth().height(node.optInt("height", 36).coerceIn(12, 240).dp),
        )
        "breadcrumb" -> SduiBreadcrumbNode(node, onAction, modifier)
        "agent_branches", "checkpoints" -> SduiAgentBranchesNode(node, onAction, modifier)
        "trace", "waterfall" -> SduiTraceWaterfallNode(node, onAction, modifier)
        "flowchart" -> SduiFlowchartNode(node, onAction, modifier)
        "markdown" -> Box(modifier.fillMaxWidth()) { Markdown(node.optString("text"), modifier = Modifier.fillMaxWidth()) }
        "grid" -> SduiGridNode(node, formState, onAction, modifier)
        "image", "compare", "before_after" -> SduiImageOrCompareNode(node, modifier)
        else -> return false
    }
    return true
}

@Composable
private fun SduiChartNode(node: JSONObject, modifier: Modifier) {
    val chartType = node.optString("chartType").ifBlank { node.optString("kind", "line") }.lowercase()
    val unit = node.optString("unit")
    val title = node.optString("title")
    val nodeSig = node.toString()
    val labels = remember(nodeSig) {
        val arr = node.optJSONArray("labels") ?: JSONArray()
        (0 until arr.length()).map { arr.optString(it) }
    }
    val series = remember(nodeSig) {
        node.arr("series").objects().map { s ->
            val valsArr = s.optJSONArray("values") ?: s.optJSONArray("data") ?: JSONArray()
            val vals = (0 until valsArr.length()).map { valsArr.optDouble(it, 0.0) }
            NativeChartSeries(
                name = s.optString("name", "数据"),
                values = vals,
                color = parseSduiHexColor(s.optString("color")),
            )
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (title.isNotBlank()) {
            Text(title, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
        }
        when (chartType) {
            "bar", "stacked_bar", "column" -> NativeBarChart(
                labels = labels,
                series = series,
                unit = unit,
                stacked = chartType == "stacked_bar" || node.optBoolean("stacked", false),
            )
            "pie", "donut", "ring" -> {
                val slices = remember(nodeSig, labels, series) {
                    val rawSlices = node.arr("slices").objects()
                    if (rawSlices.isNotEmpty()) {
                        rawSlices.mapIndexed { i, s ->
                            NativePieSlice(
                                id = s.optString("id").ifBlank { "s$i" },
                                label = s.optString("label", s.optString("name", "项 ${i + 1}")),
                                value = s.optDouble("value", 0.0),
                                color = parseSduiHexColor(s.optString("color")),
                                detail = s.optString("detail"),
                            )
                        }
                    } else {
                        val firstVals = series.firstOrNull()?.values.orEmpty()
                        labels.mapIndexed { i, lbl ->
                            NativePieSlice("s$i", lbl, firstVals.getOrElse(i) { 0.0 })
                        }
                    }
                }
                NativeDonutChart(slices = slices, unit = unit, centerLabel = node.optString("centerLabel", "总计"))
            }
            "sparkline" -> {
                val vals = remember(nodeSig, series) {
                    val direct = node.optJSONArray("values")
                    if (direct != null) (0 until direct.length()).map { direct.optDouble(it, 0.0) }
                    else series.firstOrNull()?.values.orEmpty()
                }
                NativeSparkline(values = vals, color = parseSduiHexColor(node.optString("color")) ?: G.accent)
            }
            "gauge" -> {
                val rawMax = safeFiniteDouble(node.optDouble("max", 100.0), 100.0).coerceAtLeast(1e-6)
                val rawV = safeFiniteDouble(node.optDouble("value", 0.0), 0.0)
                val frac = (if (rawV > 1.0 || rawMax != 1.0) (rawV / rawMax).toFloat() else rawV.toFloat()).let {
                    if (it.isFinite()) it else 0f
                }
                val text = node.optString("valueText").ifBlank { formatChartCompactValue(rawV, unit) }
                NativeGaugeChart(
                    value = frac,
                    label = node.optString("label", title),
                    valueText = text,
                    color = parseSduiHexColor(node.optString("color")) ?: G.accent,
                )
            }
            else -> NativeLineAreaChart(
                labels = labels,
                series = series,
                unit = unit,
                filled = chartType != "line" || node.optBoolean("filled", true),
            )
        }
    }
}

@Composable
private fun SduiTableNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val nodeSig = node.toString()
    val columns = remember(nodeSig) {
        val arr = node.optJSONArray("columns") ?: node.optJSONArray("headers") ?: JSONArray()
        (0 until arr.length()).map { idx ->
            val obj = arr.optJSONObject(idx)
            obj?.optString("label")?.ifBlank { obj.optString("key") } ?: arr.optString(idx)
        }
    }
    val rawRows = remember(nodeSig) {
        val arr = node.optJSONArray("rows") ?: JSONArray()
        (0 until arr.length()).mapNotNull { idx ->
            when (val el = arr.opt(idx)) {
                is JSONArray -> (0 until el.length()).map { el.optString(it) } to null
                is JSONObject -> {
                    val cells = el.optJSONArray("cells")
                    val values = if (cells != null) {
                        (0 until cells.length()).map { cells.optString(it) }
                    } else {
                        columns.map { col -> el.optString(col) }
                    }
                    values to el.optJSONObject("action")
                }
                else -> null
            }
        }
    }
    if (columns.isEmpty() && rawRows.isEmpty()) return
    val tableIdentity = node.optString("id").ifBlank { "${node.optString("title")}|${columns.joinToString(",")}" }
    var sortCol by remember(tableIdentity) { mutableIntStateOf(-1) }
    var sortAsc by remember(tableIdentity) { mutableStateOf(true) }
    var query by remember(tableIdentity) { mutableStateOf("") }
    var showSearch by remember(tableIdentity) { mutableStateOf(false) }
    if (sortCol >= columns.size) sortCol = -1

    val filtered = remember(rawRows, sortCol, sortAsc, query) {
        val q = query.trim().lowercase()
        val base = if (q.isEmpty()) rawRows else rawRows.filter { (cells, _) -> cells.any { it.lowercase().contains(q) } }
        if (sortCol < 0) base
        else base.sortedWith { a, b ->
            val sa = a.first.getOrElse(sortCol) { "" }
            val sb = b.first.getOrElse(sortCol) { "" }
            val na = sa.replace(Regex("[^0-9.-]"), "").toDoubleOrNull()
            val nb = sb.replace(Regex("[^0-9.-]"), "").toDoubleOrNull()
            val cmp = if (na != null && nb != null) na.compareTo(nb) else sa.compareTo(sb, ignoreCase = true)
            if (sortAsc) cmp else -cmp
        }
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                node.optString("title").ifBlank { "数据表 · ${filtered.size} 行" },
                style = SolTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = G.ink,
                modifier = Modifier.weight(1f),
            )
            if (rawRows.size > 4) {
                SelectableChip(text = "筛选", selected = showSearch, onClick = { showSearch = !showSearch; if (!showSearch) query = "" })
            }
        }
        if (showSearch) {
            SolSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "筛选表格行…",
                modifier = Modifier.fillMaxWidth(),
            )
        }
        val fontScale = LocalDensity.current.fontScale.coerceIn(0.85f, 1.5f)
        val displayedRows = remember(filtered) { filtered.take(50) }
        val rawColWidthsDp = remember(columns, displayedRows, fontScale) {
            computeStringTableColumnWidthsDp(
                headers = columns,
                rows = displayedRows.map { it.first },
                minColDp = 84f,
                maxColDp = 220f,
                fontScale = fontScale,
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = D.shape(10.dp),
            color = G.surface,
            border = BorderStroke(D.borderWidth, G.border),
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val containerWidthDp = maxWidth.value
                val colWidths = remember(rawColWidthsDp, containerWidthDp) {
                    expandTableColumnWidthsToFill(rawColWidthsDp, containerWidthDp).map { it.dp }
                }
                val totalWidth = remember(colWidths, maxWidth) {
                    val sum = colWidths.fold(0.dp) { acc, w -> acc + w }
                    if (sum >= maxWidth) sum else maxWidth
                }
                Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    Column(Modifier.width(totalWidth)) {
                        Row(Modifier.width(totalWidth).background(G.surfaceSubtle).padding(vertical = 7.dp)) {
                            columns.forEachIndexed { idx, col ->
                                val cellWidth = colWidths.getOrElse(idx) { 100.dp }
                                val arrow = if (sortCol == idx) if (sortAsc) " ▲" else " ▼" else ""
                                Text(
                                    "$col$arrow",
                                    style = SolTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (sortCol == idx) G.accent else G.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .width(cellWidth)
                                        .clip(D.shape(6.dp))
                                        .clickable {
                                            if (sortCol == idx) sortAsc = !sortAsc else { sortCol = idx; sortAsc = true }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 2.dp),
                                )
                            }
                        }
                        displayedRows.forEachIndexed { rIdx, (cells, act) ->
                            HorizontalDivider(Modifier.width(totalWidth), thickness = D.hairline, color = G.border)
                            Row(
                                Modifier
                                    .width(totalWidth)
                                    .background(if (rIdx % 2 == 1) G.surfaceSubtle.copy(alpha = 0.4f) else Color.Transparent)
                                    .then(if (act != null) Modifier.clickable { onAction(act) } else Modifier)
                                    .padding(vertical = 6.dp),
                            ) {
                                val colCount = maxOf(columns.size, cells.size)
                                for (cIdx in 0 until colCount) {
                                    val cellWidth = colWidths.getOrElse(cIdx) { 100.dp }
                                    Text(
                                        cells.getOrElse(cIdx) { "" },
                                        style = SolTheme.typography.bodySmall,
                                        color = G.ink,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.width(cellWidth).padding(horizontal = 10.dp),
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


@Composable
@UiComposable
private fun SduiTabsNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier,
) {
    val tabs = remember(node.toString()) { node.arr("tabs").objects() }
    if (tabs.isEmpty()) return
    val tabsIdentity = node.optString("id").ifBlank {
        tabs.joinToString("|") { it.optString("label", it.optString("title")) }
    }
    var activeIdx by remember(tabsIdentity) {
        mutableIntStateOf(node.optInt("initialIndex", 0).coerceIn(0, tabs.lastIndex))
    }
    val safeActiveIdx = activeIdx.coerceIn(0, tabs.lastIndex)
    if (safeActiveIdx != activeIdx) activeIdx = safeActiveIdx
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val entries = remember(tabs) {
            tabs.mapIndexed { index, tab -> SolSegmentItem(index, tab.optString("label", tab.optString("title", "标签 ${index + 1}"))) }
        }
        SolTabs(entries, safeActiveIdx, onSelect = { index ->
            activeIdx = index
            tabs[index].optJSONObject("action")?.let(onAction)
        })
        AnimatedTabContent(safeActiveIdx, Modifier.fillMaxWidth(), animateSize = false, label = "pluginTabs") { index ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                tabs.getOrNull(index)?.arr("children")?.objects()?.forEachIndexed { cIdx, child ->
                    androidx.compose.runtime.key(sduiNodeKey(child, cIdx)) {
                        PluginSduiNode(child, formState, onAction)
                    }
                }
            }
        }
    }
}

@Composable
@UiComposable
private fun SduiAccordionNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier,
) {
    val badge = node.optString("badge")
    val accIdentity = node.optString("id").ifBlank { node.optString("title", "详情") }
    val state = remember(accIdentity) { com.galiais.agent.ui.ds.SolDisclosureState(node.optBoolean("expanded")) }
    SolCard(modifier = modifier, contentPadding = PaddingValues(6.dp)) {
        SolDisclosure(
            title = node.optString("title", "详情"), state = state,
            trailing = if (badge.isNotBlank()) { { SolBadge(badge) } } else null,
        ) {
            Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                node.optString("text").takeIf { it.isNotBlank() }?.let {
                    Text(it, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                node.arr("children").objects().forEachIndexed { idx, child ->
                    androidx.compose.runtime.key(sduiNodeKey(child, idx)) {
                        PluginSduiNode(child, formState, onAction)
                    }
                }
            }
        }
    }
}

@Composable
private fun SduiStepperNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val steps = remember(node.toString()) { node.arr("steps").objects().ifEmpty { node.arr("items").objects() } }
    if (steps.isEmpty()) return
    if (node.has("activeIndex") && steps.none { it.has("status") || it.has("badge") || it.has("action") }) {
        SolStepper(
            steps.mapIndexed { i, step -> SolStepItem(step.optString("id", i.toString()),
                step.optString("title", "步骤 ${i + 1}"), step.optString("subtitle", step.optString("detail"))) },
            activeIndex = node.optInt("activeIndex"), failed = node.optBoolean("failed"), modifier = modifier,
        )
        return
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        steps.forEachIndexed { idx, step ->
            val status = step.optString("status", "pending").lowercase()
            val dotColor = when (status) {
                "done", "completed", "passed", "success" -> G.success
                "running", "active", "in_progress" -> G.accent
                "failed", "error" -> G.danger
                "warning", "review" -> G.warning
                else -> G.inkSubtle
            }
            val act = step.optJSONObject("action")
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(D.shape(8.dp))
                    .then(if (act != null) Modifier.clickable { onAction(act) } else Modifier)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.size(20.dp).clip(CircleShape).background(dotColor.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (status in setOf("done", "completed", "passed")) "✓" else "${idx + 1}",
                            style = SolTextRole.CodeCaption.style(),
                            fontWeight = FontWeight.Bold,
                            color = dotColor,
                        )
                    }
                    if (idx < steps.lastIndex) {
                        Box(Modifier.width(1.5.dp).height(18.dp).background(G.border))
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(step.optString("title", "步骤 ${idx + 1}"), style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink, modifier = Modifier.weight(1f))
                        step.optString("badge").takeIf { it.isNotBlank() }?.let {
                            TagPill(it, fg = dotColor, bg = dotColor.copy(alpha = 0.12f))
                        }
                    }
                    step.optString("subtitle").ifBlank { step.optString("detail") }.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    }
                }
            }
        }
    }
}

@Composable
private fun SduiTimelineNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val raw = remember(node.toString()) { node.arr("items").objects() }
    if (raw.isEmpty()) return
    val isSwimlane = node.optString("type").equals("swimlane", true) ||
        raw.any { it.has("startMs") || it.has("endMs") || (it.has("start") && it.has("end")) }
    if (isSwimlane) {
        val items = remember(raw) {
            raw.mapIndexed { idx, obj ->
                val start = obj.optLong("startMs", obj.optLong("start", idx * 1000L))
                val end = obj.optLong("endMs", obj.optLong("end", start + 1000L))
                NativeSwimlaneItem(
                    id = obj.optString("id").ifBlank { "lane-$idx" },
                    lane = obj.optString("lane", "阶段"),
                    label = obj.optString("label", obj.optString("title", "任务 ${idx + 1}")),
                    startMs = start,
                    endMs = end,
                    color = parseSduiHexColor(obj.optString("color")),
                    status = obj.optString("status"),
                )
            }
        }
        val actMap = remember(raw) { raw.mapIndexedNotNull { idx, o -> o.optJSONObject("action")?.let { (o.optString("id").ifBlank { "lane-$idx" }) to it } }.toMap() }
        NativeSwimlaneTimeline(items = items, modifier = modifier, onItemClick = { item -> actMap[item.id]?.let(onAction) })
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            raw.forEachIndexed { idx, ev ->
                val act = ev.optJSONObject("action")
                val dot = when (ev.optString("tone").lowercase()) {
                    "success" -> G.success
                    "warning" -> G.warning
                    "danger" -> G.danger
                    else -> G.accent
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(D.shape(8.dp))
                        .then(if (act != null) Modifier.clickable { onAction(act) } else Modifier),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(top = 4.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                        if (idx < raw.lastIndex) Box(Modifier.width(1.dp).height(24.dp).background(G.border))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(ev.optString("title"), style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink, modifier = Modifier.weight(1f))
                            ev.optString("time").takeIf { it.isNotBlank() }?.let {
                                Text(it, style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                            }
                        }
                        ev.optString("subtitle").ifBlank { ev.optString("detail") }.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SduiDagNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val nodeSig = node.toString()
    val rawNodes = remember(nodeSig) { node.arr("nodes").objects() }
    val rawEdges = remember(nodeSig) { node.arr("edges").objects() }
    val nodes = remember(rawNodes) {
        rawNodes.mapIndexed { idx, o ->
            NativeDagNode(
                id = o.optString("id").ifBlank { "n$idx" },
                title = o.optString("title", o.optString("label", "节点 ${idx + 1}")),
                subtitle = o.optString("subtitle"),
                status = o.optString("status", "pending"),
                layer = o.optInt("layer", -1),
                badge = o.optString("badge"),
            )
        }
    }
    val edges = remember(rawEdges) {
        rawEdges.mapNotNull { o ->
            val from = o.optString("from").ifBlank { o.optString("source") }
            val to = o.optString("to").ifBlank { o.optString("target") }
            if (from.isBlank() || to.isBlank()) null else NativeDagEdge(from, to, o.optString("label"))
        }
    }
    val actMap = remember(rawNodes) {
        rawNodes.mapIndexedNotNull { idx, o ->
            o.optJSONObject("action")?.let { (o.optString("id").ifBlank { "n$idx" }) to it }
        }.toMap()
    }
    val dagIdentity = node.optString("id").ifBlank { node.optString("title", "dag") }
    var selectedId by remember(dagIdentity) { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        node.optString("title").takeIf { it.isNotBlank() }?.let {
            Text(it, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
        }
        NativeDagGraphView(
            nodes = nodes,
            edges = edges,
            selectedNodeId = selectedId,
            onNodeClick = { clicked ->
                selectedId = clicked.id
                actMap[clicked.id]?.let(onAction)
            },
        )
    }
}


@Composable
private fun SduiSliderNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier,
) {
    val key = node.optString("key", node.optString("label", "slider"))
    val a = node.optDouble("min", 0.0).toFloat().takeIf(Float::isFinite) ?: 0f
    val b = node.optDouble("max", 100.0).toFloat().takeIf(Float::isFinite) ?: 100f
    val minV = minOf(a, b)
    val maxV = maxOf(a, b)
    val step = node.optDouble("step", 0.0).takeIf { it.isFinite() && it > 0.0 }
    val unit = node.optString("unit")
    val label = node.optString("label", key)
    val mid = (minV.toDouble() + maxV) / 2.0
    val raw = (formState[key] as? Number)?.toDouble() ?: node.optDouble("value", mid)
    val current = (raw.takeIf(Double::isFinite) ?: mid).toFloat().coerceIn(minV, maxV)
    val intervals = if (step == null) 0.0 else (maxV.toDouble() - minV) / step
    val stepsCount = if (intervals in 2.0..101.0 && kotlin.math.abs(intervals - intervals.roundToInt()) < 0.0001)
        intervals.roundToInt() - 1 else 0
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(node.optString("label", key), style = SolTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f))
            Text(formatChartCompactValue(current.toDouble(), unit), style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.accent)
        }
        SolSlider(
            value = current,
            enabled = node.optBoolean("enabled", true) && !node.optBoolean("disabled"),
            modifier = Modifier.semantics { contentDescription = label },
            onValueChange = { next ->
                val snapped = if (step == null || next == maxV || !intervals.isFinite()) next
                    else (kotlin.math.round((next.toDouble() - minV) / step) * step + minV).toFloat().coerceIn(minV, maxV)
                formState[key] = snapped
            },
            onValueChangeFinished = { node.optJSONObject("action")?.let(onAction) },
            valueRange = minV..maxV,
            steps = stepsCount,
        )
    }
}

@Composable
private fun SduiSelectNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier,
) {
    val key = node.optString("key", node.optString("label", "select"))
    val type = node.optString("type").trim().lowercase()
    val enabled = node.optBoolean("enabled", true) && !node.optBoolean("disabled")
    val multi = type == "multi_select" || (type != "radio" && node.optBoolean("multi", false))
    val options = remember(node.toString()) {
        val arr = node.optJSONArray("options") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i)
            if (obj != null) {
                val v = obj.optString("value").ifBlank { obj.optString("id", obj.optString("label")) }
                val l = obj.optString("label").ifBlank { v }
                if (v.isBlank()) null else (v to l)
            } else {
                val s = arr.optString(i).trim()
                if (s.isBlank()) null else (s to s)
            }
        }
    }
    if (options.isEmpty()) return
    val selectedSet: Set<String> = when (val cur = formState[key]) {
        is Collection<*> -> cur.mapNotNull { it?.toString() }.toSet()
        is String -> setOf(cur)
        else -> {
            val defArr = node.optJSONArray("values")
            if (defArr != null) (0 until defArr.length()).map { defArr.optString(it) }.toSet()
            else node.optString("value").takeIf { it.isNotBlank() }?.let { setOf(it) } ?: emptySet()
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        node.optString("label").takeIf { it.isNotBlank() }?.let {
            Text(it, style = SolTheme.typography.labelMedium, color = G.inkMuted)
        }
        fun commit(ids: Set<String>) {
            if (!enabled) return
            formState[key] = if (multi) ids.toList() else ids.firstOrNull().orEmpty()
            node.optJSONObject("action")?.let(onAction)
        }
        when {
            type == "combobox" || type == "multi_select" -> SolCombobox(
                options = options.map { SolSelectOption(it.first, it.second) }, selectedIds = selectedSet,
                onSelectionChange = ::commit, multiSelect = multi, enabled = enabled,
            )
            type == "radio" -> Column(Modifier.selectableGroup()) {
                options.forEach { (value, label) ->
                    SolRadio(value in selectedSet, { commit(setOf(value)) }, Modifier.fillMaxWidth(), label, enabled)
                }
            }
            type == "segmented" && !multi && enabled -> SolSegmentedControl(
                items = options.map { SolSegmentItem(it.first, it.second) },
                selected = selectedSet.firstOrNull().orEmpty(), onSelect = { commit(setOf(it)) }, scrollable = true,
            )
            else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                options.forEach { (value, label) ->
                    val selected = value in selectedSet
                    SolChip(label, selected = selected, enabled = enabled, role = if (multi) Role.Checkbox else Role.RadioButton,
                        onClick = { commit(if (!multi) setOf(value) else if (selected) selectedSet - value else selectedSet + value) })
                }
            }
        }
    }
}

@Composable
private fun SduiChecklistNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier,
) {
    val key = node.optString("key", "checklist")
    val items = remember(node.toString()) { node.arr("items").objects() }
    if (items.isEmpty()) return
    val defaultChecked = remember(items) {
        items.mapIndexedNotNull { idx, o ->
            if (o.optBoolean("checked", false)) o.optString("id").ifBlank { "c$idx" } else null
        }.toSet()
    }
    val checkedIds: Set<String> = when (val cur = formState[key]) {
        is Collection<*> -> cur.mapNotNull { it?.toString() }.toSet()
        else -> defaultChecked
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val title = node.optString("title")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (title.isNotBlank()) Text(title, style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
            TagPill("${checkedIds.size}/${items.size}", fg = G.accent, bg = G.accentContainer)
        }
        items.forEachIndexed { idx, item ->
            val id = item.optString("id").ifBlank { "c$idx" }
            val checked = id in checkedIds
            SolCheckbox(
                checked = checked, modifier = Modifier.fillMaxWidth(),
                label = item.optString("label", item.optString("title", id)), description = item.optString("subtitle"),
                enabled = node.optBoolean("enabled", true) && !node.optBoolean("disabled") &&
                    item.optBoolean("enabled", true) && !item.optBoolean("disabled"),
                onCheckedChange = { want ->
                    formState[key] = (if (want) checkedIds + id else checkedIds - id).toList()
                    (item.optJSONObject("action") ?: node.optJSONObject("action"))?.let(onAction)
                },
            )
        }
    }
}

@Composable
@UiComposable
private fun SduiTreeNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val items = remember(node.toString()) { node.arr("items").objects().ifEmpty { node.arr("children").objects() } }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        items.forEach { child -> SduiTreeBranch(child, depth = 0, onAction = onAction) }
    }
}

@Composable
@UiComposable
private fun SduiTreeBranch(item: JSONObject, depth: Int, onAction: (JSONObject) -> Unit) {
    if (depth >= 24) {
        SolBadge("目录层级过深", tone = SolTone.Warning)
        return
    }
    val children = remember(item.toString()) { item.arr("children").objects() }
    val branchIdentity = item.optString("id").ifBlank { "$depth:${item.optString("label", item.optString("title", item.optString("name")))}" }
    var expanded by remember(branchIdentity) { mutableStateOf(item.optBoolean("expanded", depth < 1)) }
    val act = item.optJSONObject("action")
    Row(
        Modifier
            .fillMaxWidth()
            .clip(D.shape(6.dp))
            .semantics {
                if (children.isNotEmpty()) stateDescription = if (expanded) "已展开" else "已折叠"
            }
            .clickable(enabled = children.isNotEmpty() || act != null, role = Role.Button) {
                if (children.isNotEmpty()) expanded = !expanded
                if (act != null) onAction(act)
            }
            .padding(start = (depth.coerceAtMost(8) * 14).dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (children.isNotEmpty()) {
            SolIcon(
                if (expanded) GaliaisIcons.ChevronDown else GaliaisIcons.ChevronRight,
                contentDescription = null,
                tint = G.inkMuted,
                modifier = Modifier.size(14.dp),
            )
        } else {
            Spacer(Modifier.size(14.dp))
        }
        Text(
            item.optString("label", item.optString("title", item.optString("name"))),
            fontFamily = if (item.optBoolean("mono", false)) Mono else null,
            style = SolTheme.typography.bodySmall,
            color = G.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        item.optString("badge").takeIf { it.isNotBlank() }?.let {
            TagPill(it, fg = G.inkMuted, bg = G.surfaceSubtle)
        }
    }
    if (expanded) {
        children.forEach { sub -> SduiTreeBranch(sub, depth = depth + 1, onAction = onAction) }
    }
}

@Composable
private fun SduiDiffNode(node: JSONObject, modifier: Modifier) {
    val path = node.optString("path", "diff.patch")
    val kind = node.optString("kind", "edit")
    val diff = node.optString("diff", node.optString("text"))
    if (diff.isBlank()) return
    DiffView(change = FileDiff(path = path, kind = kind, diff = diff), modifier = modifier.fillMaxWidth(), inlineCompact = true)
}

internal fun parseSduiTone(raw: String): SolTone = when (raw.lowercase()) {
    "success" -> SolTone.Success
    "warning" -> SolTone.Warning
    "danger", "error" -> SolTone.Danger
    "muted", "neutral" -> SolTone.Neutral
    "info" -> SolTone.Info
    else -> SolTone.Accent
}

private fun parseSduiStatusKind(raw: String): SolStatusKind = when (raw.lowercase()) {
    "running", "active" -> SolStatusKind.Running
    "paused" -> SolStatusKind.Paused
    "waiting", "approval", "waiting_approval" -> SolStatusKind.WaitingApproval
    "failed", "error" -> SolStatusKind.Failed
    "skipped" -> SolStatusKind.Skipped
    "pending" -> SolStatusKind.Pending
    else -> SolStatusKind.Completed
}

@Composable
private fun SduiCalloutNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val tone = parseSduiTone(node.optString("tone", "accent"))
    val title = node.optString("title").ifBlank { node.optString("text") }
    val body = if (node.optString("title").isNotBlank()) node.optString("text").takeIf { it.isNotBlank() } else null
    val act = node.optJSONObject("action")
    val actionLabel = node.optString("actionLabel", act?.optString("label") ?: "")
    val cardMod = if (act != null && actionLabel.isBlank()) modifier.clickable { onAction(act) } else modifier
    SolCallout(
        title = title,
        body = body,
        tone = tone,
        modifier = cardMod,
        actions = if (act != null && actionLabel.isNotBlank()) {
            {
                SolButton(
                    text = actionLabel,
                    onClick = { onAction(act) },
                    variant = SolButtonVariant.Solid,
                    tone = tone,
                    size = SolSize.Xs,
                )
            }
        } else {
            null
        },
    )
}

@Composable
private fun SduiMeterNode(node: JSONObject, modifier: Modifier) {
    val maximum = if (node.has("max")) node.optDouble("max") else 100.0
    val raw = node.optDouble("value")
    val frac = if (raw.isFinite() && maximum.isFinite() && maximum > 0.0) {
        (raw / maximum).coerceIn(0.0, 1.0).toFloat()
    } else Float.NaN
    val style = if (node.optString("style").equals("ring", ignoreCase = true)) SolMeterStyle.Ring else SolMeterStyle.Bar
    val tone = node.optString("tone").takeIf { it.isNotBlank() }?.let(::parseSduiTone) ?: resolveSolMeterTone(frac)
    SolMeter(
        fraction = frac,
        label = node.optString("label").takeIf { it.isNotBlank() },
        valueText = node.optString("valueText").takeUnless { node.isNull("valueText") || it.isBlank() }
            ?: if (frac.isFinite()) "${(frac * 100f).roundToInt()}%" else "未知",
        style = style,
        tone = tone,
        modifier = modifier,
    )
}

@Composable
private fun SduiContextMeterNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val act = node.optJSONObject("action")
    SolContextMeter(
        usedTokens = node.optLong("used", 0L),
        maxTokens = node.optLong("max", 100_000L),
        label = node.optString("label").ifBlank { "上下文窗口" },
        onCompactClick = act?.let { a -> { onAction(a) } },
        modifier = modifier,
    )
}

@Composable
private fun SduiBannerNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val act = node.optJSONObject("action")
    SolBanner(
        text = node.optString("text", node.optString("title")),
        tone = parseSduiTone(node.optString("tone", "info")),
        loading = node.optBoolean("loading", false),
        actionLabel = node.optString("actionLabel", act?.optString("label") ?: "").takeIf { it.isNotBlank() },
        onAction = act?.let { a -> { onAction(a) } },
        modifier = modifier,
    )
}

@Composable
private fun SduiBreadcrumbNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val segments = remember(node.toString()) {
        val arr = node.optJSONArray("segments") ?: JSONArray()
        (0 until arr.length()).map { arr.optString(it) }
    }
    val act = node.optJSONObject("action")
    SolBreadcrumb(
        segments = segments,
        onSelect = { idx, seg ->
            if (act != null) {
                onAction(JSONObject(act.toString()).put("index", idx).put("segment", seg))
            }
        },
        modifier = modifier,
    )
}

@Composable
private fun SduiAgentBranchesNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val branches = remember(node.toString()) {
        node.arr("nodes").objects().mapIndexed { i, o ->
            SolBranchNode(
                id = o.optString("id").ifBlank { "n$i" },
                label = o.optString("label", "步骤 ${i + 1}"),
                lane = o.optInt("lane", 0),
                parentId = o.optString("parentId").takeIf { it.isNotBlank() },
                mergeToId = o.optString("mergeToId").takeIf { it.isNotBlank() },
                status = parseSduiStatusKind(o.optString("status")),
                isCheckpoint = o.optBoolean("checkpoint", false) || o.optBoolean("isCheckpoint", false),
                meta = o.optString("meta"),
            )
        }
    }
    val act = node.optJSONObject("action")
    val rewindAct = node.optJSONObject("rewindAction") ?: act
    SolAgentBranchGraph(
        nodes = branches,
        modifier = modifier,
        onSelectNode = act?.let { a -> { n -> onAction(JSONObject(a.toString()).put("nodeId", n.id)) } },
        onRewindCheckpoint = rewindAct?.let { r -> { n -> onAction(JSONObject(r.toString()).put("checkpointId", n.id).put("nodeId", n.id)) } },
    )
}

@Composable
private fun SduiTraceWaterfallNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val spans = remember(node.toString()) {
        node.arr("spans").objects().mapIndexed { i, o ->
            SolTraceSpan(
                id = o.optString("id").ifBlank { "s$i" },
                label = o.optString("label", "Span ${i + 1}"),
                startMs = o.optLong("startMs", 0L),
                durationMs = o.optLong("durationMs", 0L),
                depth = o.optInt("depth", 0),
                status = parseSduiStatusKind(o.optString("status")),
                category = o.optString("category"),
            )
        }
    }
    val act = node.optJSONObject("action")
    SolTraceWaterfall(
        spans = spans,
        modifier = modifier,
        onSelectSpan = act?.let { a -> { s -> onAction(JSONObject(a.toString()).put("spanId", s.id)) } },
    )
}

@Composable
private fun SduiFlowchartNode(node: JSONObject, onAction: (JSONObject) -> Unit, modifier: Modifier) {
    val nodeSig = node.toString()
    val flowNodes = remember(nodeSig) {
        node.arr("nodes").objects().mapIndexed { i, o ->
            SolFlowNode(
                id = o.optString("id").ifBlank { "f$i" },
                title = o.optString("title", o.optString("label", "节点 ${i + 1}")),
                subtitle = o.optString("subtitle"),
                x = safeFiniteDouble(o.optDouble("x", (i * 170).toDouble()), (i * 170).toDouble()).toFloat(),
                y = safeFiniteDouble(o.optDouble("y", 40.0), 40.0).toFloat(),
                status = parseSduiStatusKind(o.optString("status")),
            )
        }
    }
    val flowEdges = remember(nodeSig) {
        node.arr("edges").objects().map { o ->
            SolFlowEdge(
                fromId = o.optString("from").ifBlank { o.optString("fromId") },
                toId = o.optString("to").ifBlank { o.optString("toId") },
                label = o.optString("label"),
            )
        }
    }
    val act = node.optJSONObject("action")
    SolFlowchartCanvas(
        nodes = flowNodes,
        edges = flowEdges,
        modifier = modifier,
        onSelectNode = act?.let { a -> { n -> onAction(JSONObject(a.toString()).put("nodeId", n.id)) } },
    )
}

@Composable
@UiComposable
private fun SduiGridNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier,
) {
    val cols = node.optInt("columns", 2).coerceIn(1, 3)
    val children = remember(node.toString()) { node.arr("children").objects() }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        children.chunked(cols).forEachIndexed { rowIdx, rowKids ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowKids.forEachIndexed { colIdx, child ->
                    Box(Modifier.weight(1f)) {
                        key(sduiNodeKey(child, rowIdx * cols + colIdx)) {
                            PluginSduiNode(child, formState, onAction)
                        }
                    }
                }
                repeat(cols - rowKids.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun SduiImageOrCompareNode(node: JSONObject, modifier: Modifier) {
    val beforeSrc = node.optString("before")
    val afterSrc = node.optString("after")
    val heightDp = node.optInt("height", 200).coerceIn(100, 420).dp
    val compare = beforeSrc.isNotBlank() && afterSrc.isNotBlank()
    val src = if (compare) beforeSrc else node.optString("src", node.optString("path"))
    val frame = modifier.fillMaxWidth().height(heightDp).clip(D.shape(10.dp))
    // Key the producer as well as the state so switching a source never shows the old image.
    androidx.compose.runtime.key(src, afterSrc, compare) {
        val images by produceState<Pair<android.graphics.Bitmap?, android.graphics.Bitmap?>?>(null) {
            value = withContext(Dispatchers.IO) {
                decodeSduiBitmap(src) to if (compare) decodeSduiBitmap(afterSrc) else null
            }
        }
        val first = images?.first
        val second = images?.second
        when {
            images == null -> SolSkeleton(frame)
            first == null || (compare && second == null) -> SolCallout("无法加载图片", modifier, tone = SolTone.Warning)
            compare && second != null -> SolCompareSlider(
                modifier = frame, beforeLabel = node.optString("beforeLabel", "修改前"),
                afterLabel = node.optString("afterLabel", "修改后"),
                before = { Image(first.asImageBitmap(), contentDescription = "修改前", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) },
                after = { Image(second.asImageBitmap(), contentDescription = "修改后", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) },
            )
            else -> InteractiveZoomPanBox(modifier = frame) {
                Image(first.asImageBitmap(), contentDescription = node.optString("alt", "图片"), contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

internal fun isAllowedSduiImageSource(src: String): Boolean {
    val source = src.trim()
    if (source.isBlank() || source.length > 8 * 1024 * 1024) return false
    return Regex("^data:image/(?:png|jpe?g|webp|gif);base64,[A-Za-z0-9+/=\\s]+$", RegexOption.IGNORE_CASE)
        .matches(source)
}

internal fun sanitizeInlineSduiNodes(nodes: List<JSONObject>, maxNodes: Int = 240, maxDepth: Int = 10): List<JSONObject> {
    var count = 0
    fun filterNode(node: JSONObject, depth: Int): JSONObject? {
        if (depth > maxDepth || count >= maxNodes) return null
        count++
        val clone = JSONObject(node.toString())
        val children = clone.optJSONArray("children")
        if (children != null) {
            val filtered = JSONArray()
            for (i in 0 until children.length()) {
                val c = children.optJSONObject(i) ?: continue
                filterNode(c, depth + 1)?.let { filtered.put(it) }
            }
            clone.put("children", filtered)
        }
        val tabs = clone.optJSONArray("tabs")
        if (tabs != null) {
            val filteredTabs = JSONArray()
            for (i in 0 until tabs.length()) {
                val t = tabs.optJSONObject(i) ?: continue
                val tc = JSONObject(t.toString())
                val tChildren = tc.optJSONArray("children")
                if (tChildren != null) {
                    val ftc = JSONArray()
                    for (j in 0 until tChildren.length()) {
                        val c = tChildren.optJSONObject(j) ?: continue
                        filterNode(c, depth + 1)?.let { ftc.put(it) }
                    }
                    tc.put("children", ftc)
                }
                filteredTabs.put(tc)
            }
            clone.put("tabs", filteredTabs)
        }
        return clone
    }
    return nodes.mapNotNull { filterNode(it, 0) }
}

private fun decodeSduiBitmap(src: String): android.graphics.Bitmap? {
    val source = src.trim()
    if (!isAllowedSduiImageSource(source)) return null
    return runCatching {
        val encoded = source.substringAfter("base64,", "")
        if (encoded.isBlank()) return null
        decodePreviewBitmap(Base64.decode(encoded, Base64.DEFAULT))
    }.getOrNull()
}

/**
 * 聊天气泡内嵌原生 Compose SDUI 交互卡片：零 WebView、完全跟随主题、支持表单状态与一键回传给 Agent。
 */
@Composable
@UiComposable
fun InlineSduiWidgetCard(
    artifact: ChatArtifact,
    onOpenStudio: ((ChatArtifact) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val parsed = remember(artifact.content, artifact.title) {
        parseSduiDocument(artifact.content, artifact.title)?.let { doc ->
            doc.copy(nodes = sanitizeInlineSduiNodes(doc.nodes))
        }
    }
    val formState = remember(artifact.id) { mutableStateMapOf<String, Any>() }
    val promptSender = LocalChatPromptSender.current
    val notifier = LocalChatNotifier.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var showSource by remember(artifact.id) { mutableStateOf(false) }

    fun handleChatSduiAction(action: JSONObject) {
        val type = action.optString("type").lowercase()
        when (type) {
            "set" -> {
                val key = action.optString("key")
                if (key.isNotBlank() && action.has("value")) {
                    action.opt("value")?.let { formState[key] = it }
                }
            }
            "reset" -> {
                formState.clear()
                notifier?.invoke("已重置表单状态")
            }
            "notify" -> {
                val msg = interpolateSduiTemplate(action.optString("message").ifBlank { action.optString("text") }, formState)
                if (msg.isNotBlank()) notifier?.invoke(msg)
            }
            "copy" -> {
                val txt = interpolateSduiTemplate(action.optString("text"), formState)
                if (txt.isNotBlank()) {
                    scope.launch {
                        clipboard.setClipEntry(ClipData.newPlainText("sdui", txt).toClipEntry())
                        notifier?.invoke("已复制到剪贴板")
                    }
                }
            }
            "prompt" -> {
                val txt = interpolateSduiTemplate(action.optString("text").ifBlank { action.optString("prompt") }, formState)
                if (txt.isNotBlank()) {
                    promptSender?.invoke(txt) ?: notifier?.invoke("已生成指令：$txt")
                }
            }
            "submit" -> {
                val prefix = interpolateSduiTemplate(action.optString("prefix").ifBlank { "已提交「${parsed?.title ?: artifact.title}」交互参数：" }, formState)
                val summary = if (formState.isEmpty()) "{}" else formState.entries.joinToString("\n") { (k, v) -> "- $k: $v" }
                val payload = "$prefix\n$summary"
                promptSender?.invoke(payload) ?: notifier?.invoke("已提交交互参数")
            }
        }
    }

    CrispCard(modifier = modifier.fillMaxWidth(), padding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            parsed?.title ?: artifact.title,
                            style = SolTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TagPill("原生交互", fg = G.accent, bg = G.accentContainer)
                    }
                    parsed?.subtitle?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                CompactActionButton(if (showSource) "预览" else "源码", onClick = { showSource = !showSource })
                if (onOpenStudio != null) {
                    CompactActionButton("放大", onClick = { onOpenStudio(artifact) })
                }
            }
            Hairline()
            when {
                showSource -> Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = D.codeShape,
                    color = G.codeBg,
                    border = BorderStroke(D.borderWidth, G.codeBorder),
                ) {
                    Text(
                        artifact.content,
                        style = SolTextRole.CodeCaption.style(),
                        color = G.codeInk,
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                    )
                }
                parsed == null || parsed.nodes.isEmpty() -> Text(
                    if (artifact.streaming) "正在流式构建原生交互组件…" else "无法解析 SDUI JSON 节点，请点击「源码」查看。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                else -> parsed.nodes.forEachIndexed { idx, n ->
                    key(sduiNodeKey(n, idx)) {
                        PluginSduiNode(node = n, formState = formState, onAction = ::handleChatSduiAction)
                    }
                }
            }
        }
    }
}
