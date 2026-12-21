package com.galiais.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.ui.ds.*
import kotlin.math.roundToInt

/** Samples only receive local state. They cannot dispatch workspace or plugin actions. */
@Composable
internal fun SolComponentGallery(config: ThemeConfig, onBack: () -> Unit, handleRootBack: Boolean = true) {
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("") }
    var layerCode by rememberSaveable { mutableStateOf("") }
    var detailPath by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val layer = SolComponentLayer.entries.find { it.code == layerCode }
    val catalogState = rememberSaveableStateHolder()
    val details = rememberSaveableStateHolder()
    val detail = detailPath.lastOrNull()?.let(SolComponentRegistry::find)
    val focus = LocalFocusManager.current
    val back: () -> Unit = {
        if (detail == null) onBack() else {
            details.removeState(detail.id)
            detailPath = detailPath.dropLast(1)
        }
    }
    BackHandler(enabled = handleRootBack && detail == null && LocalPageAnimationsActive.current, onBack = back)
    val parent = if (detail == null) null else detailPath.getOrNull(detailPath.lastIndex - 1).orEmpty()
    val catalog: @Composable () -> Unit = {
        val matches = remember(query, layer) {
            SolComponentRegistry.search(query).filter { layer == null || it.layer == layer }
        }
        fun resultsFor(code: String) = if (code.isEmpty()) matches else matches.filter { it.category.code == code }
        val results = remember(matches, category) { resultsFor(category) }
        val categories = remember {
            listOf(SolSegmentItem("", "全部")) + SolComponentCategory.entries.map { SolSegmentItem(it.code, it.label) }
        }
        SubPageScaffold(
            title = "组件库",
            onBack = back,
            scrollable = false,
            contentPadding = PaddingValues(top = SolLayoutSpec.RowGap),
            actions = {
                LayerFilter(layer) { code ->
                    focus.clearFocus()
                    layerCode = code
                }
                SolBadge("${results.size} 项", tabularNumbers = true)
            },
        ) {
            SolSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索名称、用途或插件节点",
                modifier = Modifier.padding(horizontal = SolLayoutSpec.PageGutter),
            )
            CategoryFilter(categories, category, onSelect = { code ->
                focus.clearFocus()
                category = code
            })
            catalogState.SaveableStateProvider("results") {
                AnimatedTabContent(
                    targetState = category,
                    tabOrder = remember(categories) { categories.map { it.value } },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    animateSize = false,
                    label = "catalogCategory",
                ) { page ->
                    val rows = if (page == category) results else remember(page, matches) { resultsFor(page) }
                    if (rows.isEmpty()) {
                        SolEmptyState("未找到组件", icon = GaliaisIcons.Search, action = {
                            SolButton("清除筛选", onClick = {
                                focus.clearFocus()
                                category = ""
                                layerCode = ""
                                query = ""
                            })
                        })
                    } else {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            val scale = LocalDensity.current.fontScale
                            val columns = SolLayoutSpec.catalogColumns(maxWidth.value.roundToInt().dp, scale)
                            val stacked = columns > 1 || scale >= SolLayoutSpec.LargeFontScale || maxWidth - SolLayoutSpec.PageGutter * 2 < 320.dp
                            val decoration = catalogDecoration()
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(columns),
                                state = key(query, layerCode) { rememberLazyGridState() },
                                modifier = Modifier.fillMaxSize().testTag("component-catalog"),
                                horizontalArrangement = Arrangement.spacedBy(SolSpacing.Xl),
                                contentPadding = PaddingValues(
                                    start = SolLayoutSpec.PageGutter, end = SolLayoutSpec.PageGutter, bottom = SolSpacing.Lg,
                                ),
                            ) {
                                itemsIndexed(rows, key = { _, spec -> spec.id }, contentType = { _, _ -> "component" }) { index, spec ->
                                    ComponentEntry(spec, decoration, stacked, divider = index >= columns) {
                                        focus.clearFocus()
                                        detailPath = listOf(spec.id)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    LocalPageStack(detail?.id.orEmpty(), parent, back, depth = detailPath.size) { page ->
        val spec = SolComponentRegistry.find(page)
        if (spec != null) {
            details.SaveableStateProvider(spec.id) {
                ComponentDetail(spec, config, back, showDependency = { id -> detailPath = detailPath + id })
            }
        } else {
            catalog()
        }
    }
}

// Draw the repeated decorations without creating separate layout nodes or click targets.
private class CatalogDecoration(val divider: Modifier, val arrow: Modifier)

@Composable
private fun catalogDecoration(): CatalogDecoration {
    val painter = rememberVectorPainter(themedVector(GaliaisIcons.ChevronRight))
    val colors = G
    val thickness = D.hairline
    return remember(painter, colors, thickness) {
        val line = colors.hairlineColor
        val tint = ColorFilter.tint(colors.inkMuted)
        val icon = 16.dp
        val divider = Modifier.drawBehind {
            val w = thickness.toPx()
            drawLine(line, Offset(0f, w / 2), Offset(size.width, w / 2), w)
        }.padding(top = thickness)
        val arrow = Modifier.drawBehind {
            val side = icon.roundToPx().toFloat()
            val x = if (layoutDirection == LayoutDirection.Ltr) size.width - side else 0f
            translate(x, ((size.height - side) / 2).roundToInt().toFloat()) {
                with(painter) { draw(Size(side, side), colorFilter = tint) }
            }
        }.padding(end = icon + SolLayoutSpec.RowGap)
        CatalogDecoration(divider, arrow)
    }
}

@Composable
private fun ComponentEntry(spec: SolComponentSpec, decoration: CatalogDecoration, stacked: Boolean, divider: Boolean, onClick: () -> Unit) {
    val metadata = "${spec.layer.shortCode} · ${spec.category.label}"
    val cell = Modifier.fillMaxWidth()
        .then(if (divider) decoration.divider else Modifier)
        .clickable(role = Role.Button, onClick = onClick)
        .then(decoration.arrow)
        .padding(vertical = SolLayoutSpec.RowPadding)
    if (stacked) {
        Column(cell, verticalArrangement = Arrangement.spacedBy(SolSpacing.Xxs)) {
            SolText(spec.title, SolTextRole.Title)
            SolText(spec.summary, SolTextRole.Supporting)
            SolText(metadata, SolTextRole.Metadata)
        }
    } else {
        Row(cell, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(SolLayoutSpec.RowGap)) {
            SolLabelBlock(
                spec.title, Modifier.weight(1f), subtitle = spec.summary, gap = SolSpacing.Xxs,
                titleLines = Int.MAX_VALUE, subtitleLines = Int.MAX_VALUE,
            )
            SolBadge(metadata)
        }
    }
}

@Composable
private fun CategoryFilter(items: List<SolSegmentItem<String>>, selected: String, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = SolLayoutSpec.PageGutter), verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val gap = SolSpacing.Xxs
            val slot = SolControlSpec.TabMinWidth * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val visible = ((maxWidth + gap) / (slot + gap)).toInt().coerceIn(1, items.size)
            val width = ((maxWidth + gap) / visible - gap).coerceAtMost(96.dp)
            SolTabs(items, selected, onSelect, minTabWidth = width)
        }
        Box {
            SolIconButton(GaliaisIcons.ChevronDown, "全部分类", { open = true })
            if (open) SolMenu(
                expanded = true, onDismissRequest = { open = false },
                items = items.map { item ->
                    SolMenuAction(item.value.ifEmpty { "all" }, item.label, checked = item.value == selected) {
                        onSelect(item.value)
                    }
                },
            )
        }
    }
}

@Composable
private fun LayerFilter(selected: SolComponentLayer?, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        CompactActionButton(
            selected?.label ?: "全部层级", onClick = { open = true },
            modifier = Modifier.testTag("catalog-layer"), ghost = true,
        )
        if (open) {
            val choices = listOf(null) + SolComponentLayer.entries
            SolMenu(
                expanded = true,
                onDismissRequest = { open = false },
                items = choices.map { layer ->
                    val code = layer?.code.orEmpty()
                    SolMenuAction(
                        id = code.ifEmpty { "all" },
                        label = if (layer == null) "全部层级" else "${layer.shortCode} · ${layer.label}",
                        checked = selected == layer,
                    ) {
                        open = false
                        onSelect(code)
                    }
                },
            )
        }
    }
}

@Composable
private fun ComponentDetail(
    spec: SolComponentSpec,
    config: ThemeConfig,
    back: () -> Unit,
    showDependency: (String) -> Unit,
) {
    val dark = G.dark
    val reduced = LocalReducedMotion.current
    val sampleConfig = remember(config) { config.copy(fontScale = 1f) }
    var previewDark by rememberSaveable { mutableStateOf(dark) }
    var previewReduced by rememberSaveable { mutableStateOf(false) }
    var fontScale by rememberSaveable { mutableFloatStateOf(0f) }
    var narrow by rememberSaveable { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    SubPageScaffold(
        title = spec.title,
        onBack = back,
        actions = { CompactActionButton("重置预览", ghost = true, onClick = {
            previewDark = dark
            previewReduced = false
            fontScale = 0f
            narrow = false
            generation++
        }) },
    ) {
        SolText(spec.summary, SolTextRole.Body)
        SolActionStrip(wrap = true) {
            SolChip("深色", selected = previewDark, role = Role.Checkbox, onClick = { previewDark = !previewDark })
            SolChip("大字", selected = fontScale > 0f, role = Role.Checkbox,
                onClick = { fontScale = if (fontScale > 0f) 0f else SolLayoutSpec.LargeFontScale })
            SolChip("减弱动效", selected = reduced || previewReduced, role = Role.Checkbox, enabled = !reduced,
                onClick = { previewReduced = !previewReduced })
        }
        SolActionStrip(wrap = true) {
            SolChip("窄屏预览", { narrow = !narrow }, selected = narrow, role = Role.Checkbox)
            if (fontScale > 0f) {
                listOf(SolLayoutSpec.LargeFontScale, 1.5f, 2f).forEach { scale ->
                    SolChip("${scale} 倍", { fontScale = scale }, selected = scale == fontScale, role = Role.RadioButton)
                }
            }
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            val width = if (narrow) Modifier.widthIn(max = 280.dp) else Modifier
            val density = LocalDensity.current
            val previewDensity = if (fontScale > 0f) Density(density.density, fontScale) else density
            CompositionLocalProvider(LocalDensity provides previewDensity) {
                GaliaisTheme(sampleConfig, dark = previewDark, reducedMotion = reduced || previewReduced) {
                    Box(
                        width.fillMaxWidth().background(G.canvas, D.cardShape).padding(SolSpacing.Md),
                        contentAlignment = Alignment.Center,
                    ) {
                        key(generation) { SolComponentSample(spec.id) }
                    }
                }
            }
        }
        SolText("示例操作仅在预览中生效", SolTextRole.Supporting)
        Hairline()
        DesignRule("窄屏", spec.narrowScreenRule)
        DesignRule("无障碍", spec.accessibilityRule)
        DesignRule("焦点", spec.focusRule)
        DesignRule("替代方式", spec.fallbackRule)
        DesignRule("减弱动效", spec.reducedMotionRule)
        Hairline()
        DesignRule("层级", "${spec.layer.shortCode} · ${spec.layer.label}")
        DesignRule("适用范围", if (spec.scope == "S0") "应用窗口" else "应用内容")
        DesignRule("输入方式", spec.inputModes.joinToString(" · ") {
            when (it) {
                "presentation" -> "仅展示"
                "touch" -> "触控"
                "pen" -> "手写笔"
                "mouse" -> "鼠标"
                "keyboard" -> "键盘"
                "assistive" -> "辅助技术"
                else -> it
            }
        })
        DesignRule("平台实现", spec.platformAdapters.entries.groupBy { it.value }.map { (renderer, ports) ->
            val names = ports.joinToString("、") {
                when (it.key) {
                    "android" -> "Android"
                    "macos" -> "macOS"
                    "linux" -> "Linux"
                    "windows" -> "Windows"
                    else -> it.key
                }
            }
            val kind = when (renderer) {
                "compose" -> "Compose"
                "web-clipboard" -> "网页剪贴板"
                "css" -> "CSS"
                else -> "网页参考实现"
            }
            "$names · $kind"
        }.joinToString("\n"))
        if (spec.dependencies.isNotEmpty()) {
            SolText("直接依赖", SolTextRole.ActionLarge, Modifier.semantics { heading() })
            SolActionStrip(wrap = true) {
                spec.dependencies.forEach { id ->
                    SolComponentRegistry.find(id)?.let { dependency ->
                        SolChip(dependency.title, { showDependency(id) }, Modifier.testTag("dependency:$id"))
                    }
                }
            }
        }
        val dependents = remember(spec.id) { SolComponentRegistry.dependentsOf(spec.id) }
        if (dependents.isNotEmpty()) DesignRule("使用此组件", dependents.joinToString(" · ") { it.title })
        DesignRule("组件", spec.name)
        DesignRule("标识", spec.id)
        if (spec.variants.isNotEmpty()) DesignRule("样式与状态", spec.variants.joinToString(" · "))
        if (spec.sizes.isNotEmpty()) DesignRule("尺寸", spec.sizes.joinToString(" · "))
        if (spec.slots.isNotEmpty()) DesignRule("内容插槽", spec.slots.joinToString(" · "))
        DesignRule("插件节点", spec.sduiNodeTypes.joinToString(" · ").ifEmpty { "未开放插件节点" })
    }
}

@Composable
private fun DesignRule(title: String, value: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        SolText(title, SolTextRole.ActionLarge, Modifier.semantics { heading() })
        SolText(value, SolTextRole.Body, color = G.inkMuted)
    }
}
