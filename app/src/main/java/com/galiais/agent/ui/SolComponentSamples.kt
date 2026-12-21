package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.ds.*
import kotlin.math.roundToInt

private val sampleTabs = listOf("计划", "执行", "验收").mapIndexed { i, label -> SolSegmentItem(i, label) }
private val sampleOptions = listOf(SolSelectOption("a", "文档"), SolSelectOption("b", "代码"), SolSelectOption("c", "图片"))

@Composable
internal fun SolComponentSample(id: String) = key(id) {
    var result by remember { mutableStateOf("") }
    val report: (String) -> Unit = { result = it }
    Column(
        modifier = Modifier.fillMaxWidth().testTag("sample:$id"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (id) {
            "sol-copy-action" -> SolCopyAction("复制示例") { report("已复制示例到预览") }
            "sol-action-state", "sol-text", "sol-progress-arc", "sol-label-block", "sol-card-header",
            "sol-settings-link", "sol-settings-toggle", "sol-search-field", "sol-workspace-frame",
            "sol-page-frame" -> FoundationSample(id, report)
            "sol-tokens" -> SolActionStrip(wrap = true) {
                SolTone.entries.zip(listOf("常规", "强调", "成功", "警告", "危险", "信息")).forEach { (tone, name) ->
                    SolBadge(name, tone = tone)
                }
            }
            "sol-single-line-text" -> SolSingleLineText("运行记录 · 2026-12-12 · 12,468 个输入词元", tabularNumbers = true)
            "sol-adaptive-action-row", "sol-action-strip" -> {
                val actions: @Composable RowScope.() -> Unit = {
                    listOf("查看详情", "复制路径", "比较版本", "导出记录").forEach { label ->
                        SolButton(label, { report(label) }, size = SolSize.Sm, variant = SolButtonVariant.Tonal)
                    }
                }
                if (id == "sol-action-strip") SolActionStrip(content = actions)
                else SolAdaptiveActionRow(wrap = true, content = actions)
            }
            "sol-surface" -> SolSurface(contentPadding = PaddingValues(16.dp)) { SolSingleLineText("工作区") }
            "sol-button" -> SolActionStrip(wrap = true) {
                SolButtonVariant.entries.zip(listOf("实心", "柔色", "描边", "透明")).forEach { (variant, label) ->
                    SolButton(label, { report("已选择$label") }, variant = variant)
                }
                SolButton("保存中", {}, loading = true)
                SolButton("不可用", {}, enabled = false)
            }
            "sol-icon-button" -> SolIconButton(GaliaisIcons.Add, "添加一项", { report("已添加一项") })
            "sol-hold-primitive", "sol-hold-action-button" -> SolHoldActionButton(
                "长按 3 秒确认", holdingText = "继续按住", onHoldComplete = { report("已确认") },
                onTap = { report("轻按未确认") },
            )
            "sol-badge" -> SolBadge("已完成", tone = SolTone.Success, leadingIcon = GaliaisIcons.CheckCircle)
            "sol-card" -> SolCard {
                SolCardHeader("项目摘要", subtitle = "3 份文件", trailing = { SolBadge("已同步", tone = SolTone.Success) })
                SolCardFooter { SolButton("查看详情", { report("共更新 12 行") }, size = SolSize.Sm) }
            }
            "sol-disclosure", "sol-disclosure-state" -> SolDisclosure("构建详情") { SolSingleLineText("已完成 8 项检查") }
            "sol-callout" -> SolCallout("存储空间不足", body = "请清理临时文件后重试。", tone = SolTone.Warning)
            "sol-kbd" -> SolKbd("Ctrl + K")
            "sol-empty-state" -> SolEmptyState("暂无搜索结果", description = "请尝试其他关键词。", icon = GaliaisIcons.Search)
            "sol-scroll-edge-fade" -> {
                val scroll = rememberScrollState()
                Column(Modifier.height(88.dp).solVerticalScrollFade(scroll, 12.dp, 12.dp).verticalScroll(scroll)) {
                    repeat(8) { SolSingleLineText("第 ${it + 1} 条记录", modifier = Modifier.padding(6.dp)) }
                }
            }
            "sol-avatar" -> SolAvatarGroup(listOf("设计", "开发", "测试", "验收", "发布").mapIndexed { i, name ->
                SolAvatarSpec(name, name, online = i == 0)
            })
            "sol-skeleton" -> {
                SolSkeleton(Modifier.fillMaxWidth().height(14.dp))
                SolSkeleton(Modifier.fillMaxWidth(0.62f).height(14.dp))
            }
            "sol-banner" -> SolBanner("同步已暂停", tone = SolTone.Warning, actionLabel = "继续", onAction = { report("已继续") })
            "sol-switch", "sol-checkbox", "sol-radio", "sol-chip", "sol-selection-state", "sol-segmented-control",
            "sol-tabs", "sol-stepper", "sol-breadcrumb", "sol-text-input", "sol-field", "sol-number-field", "sol-otp-field",
            "sol-combobox", "sol-slider", "sol-linear-progress", "sol-meter", "sol-context-meter" -> InputSample(id, report)
            "sol-popover", "sol-dialog-frame", "sol-sheet-frame", "sol-menu", "sol-toast-stack", "sol-command-palette",
            "sol-swipe-reveal-row", "sol-sortable-list", "sol-compare-slider" -> InteractionSample(id, report)
            else -> AgentSample(id, report)
        }
        if (result.isNotBlank()) Text(result, color = G.inkMuted, style = SolTheme.typography.bodySmall)
    }
}

@Composable
private fun InputSample(id: String, report: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    var checked by remember { mutableStateOf(true) }
    val choice = rememberSolSelectionState(0)
    var level by remember { mutableFloatStateOf(0.6f) }
    when (id) {
        "sol-switch" -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SolSingleLineText("显示详情", Modifier.weight(1f))
            SolSwitch(checked, { checked = it }, Modifier.semantics { contentDescription = "显示详情" })
        }
        "sol-checkbox" -> SolCheckbox(checked, { checked = it }, label = "包含子目录", description = "搜索下级目录中的文件")
        "sol-radio", "sol-selection-state" -> Column(Modifier.selectableGroup()) {
            sampleTabs.forEach { item -> SolRadio(choice.isSelected(item.value), { choice.select(item.value) }, label = item.label) }
        }
        "sol-chip" -> SolChip("只看未读", { checked = !checked }, selected = checked, role = Role.Checkbox)
        "sol-segmented-control" -> SolSegmentedControl(sampleTabs, choice.selected, choice::select)
        "sol-tabs" -> SolTabs(sampleTabs, choice.selected, choice::select)
        "sol-stepper" -> SolStepper(sampleTabs.map { SolStepItem(it.value.toString(), it.label) }, choice.selected,
            onStepClick = { index, _ -> choice.select(index) })
        "sol-breadcrumb" -> SolBreadcrumb(listOf("工作区", "项目", "源码", "界面"), { _, label -> report(label) })
        "sol-text-input" -> SolTextInput(text, { text = it }, placeholder = "输入示例文本", clearable = true)
        "sol-field" -> SolField("项目名称", required = true, helperText = "最多 12 个字符",
            errorText = if (text.length > 12) "名称过长" else null) {
            SolTextInput(text, { text = it }, placeholder = "输入名称", isError = text.length > 12)
        }
        "sol-number-field" -> {
            var number by remember { mutableDoubleStateOf(1.25) }
            SolNumberField(number, { number = it }, min = 0.25, max = 3.0, step = 0.25, unit = "倍")
        }
        "sol-otp-field" -> {
            SolSingleLineText("请使用示例数字")
            SolOtpField(text, { text = it }, masked = true)
        }
        "sol-combobox" -> {
            var selection by remember { mutableStateOf(setOf("a")) }
            SolCombobox(sampleOptions, selection, { selection = it }, multiSelect = true)
        }
        "sol-context-meter" -> SolContextMeter(84000, 100000, onCompactClick = { report("已选择压缩") })
        "sol-slider", "sol-linear-progress", "sol-meter" -> {
            val value = "${(level * 100).roundToInt()}%"
            when (id) {
                "sol-linear-progress" -> { SolLinearProgress(level); SolLinearProgress() }
                "sol-meter" -> {
                    SolMeter(level, label = "存储用量", valueText = value)
                    SolMeter(level, style = SolMeterStyle.Ring, valueText = value, ringSize = 56.dp)
                }
                else -> SolSingleLineText("音量 · $value", tabularNumbers = true)
            }
            SolSlider(level, { level = it }, modifier = Modifier.semantics { contentDescription = "调节示例值" }, steps = 9)
        }
    }
}

@Composable
private fun InteractionSample(id: String, report: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val dismiss: () -> Unit = { open = false }
    when (id) {
        "sol-toast-stack" -> {
            val controller = rememberSolToastController()
            SolButton("显示通知", { controller.show(SolToastItem("saved", "已保存", tone = SolTone.Success)) })
            SolToastStack(controller)
        }
        "sol-swipe-reveal-row" -> SolSwipeRevealRow(
            listOf(SolSwipeAction("pin", "置顶") { report("已置顶") }, SolSwipeAction("hide", "隐藏") { report("已隐藏") }),
        ) {
            SolSingleLineText("滑动查看操作", modifier = Modifier.fillMaxWidth().background(G.surface).padding(18.dp))
        }
        "sol-sortable-list" -> {
            var order by remember { mutableStateOf(listOf("文档", "代码", "图片")) }
            SolSortableList(order, { it }, { from, to -> order = reorderSolList(order, from, to) }) { _, name, _ ->
                SolSingleLineText(name)
            }
        }
        "sol-compare-slider" -> SolCompareSlider(
            before = { Box(Modifier.fillMaxSize().background(G.surfaceFilled)) },
            after = { Box(Modifier.fillMaxSize().background(G.accentContainer)) },
            modifier = Modifier.height(144.dp),
        )
        else -> Box {
            SolButton("打开示例", { open = true }, modifier = when (id) {
                "sol-menu" -> Modifier.solContextTrigger { open = true }
                "sol-command-palette" -> Modifier.solShortcut(androidx.compose.ui.input.key.Key.K) { open = true }
                else -> Modifier
            })
            when (id) {
                "sol-popover" -> SolPopover(open, dismiss) { SolSingleLineText("点击外部即可关闭", Modifier.padding(16.dp)) }
                "sol-menu" -> SolMenu(open, dismiss, sampleTabs.map { item ->
                    SolMenuAction(item.value.toString(), item.label, checked = item.value == 0) { report(item.label) }
                })
                "sol-command-palette" -> SolCommandPalette(open, sampleTabs.map { item ->
                    SolCommandItem(item.value.toString(), item.label) { report(item.label) }
                }, dismiss)
                "sol-dialog-frame" -> if (open) SolDialogFrame("示例对话框", dismiss,
                    body = { SolSingleLineText("内容可滚动") }, footer = { SolButton("完成", dismiss) })
                "sol-sheet-frame" -> if (open) SolSheetFrame("示例抽屉", dismiss) { SolButton("完成", dismiss) }
            }
        }
    }
}

@Composable
private fun AgentSample(id: String, report: (String) -> Unit) {
    when (id) {
        "sol-ai-effect-policy" -> {
            var seconds by remember { mutableFloatStateOf(2f) }
            val level = SolAiEffectPolicy.resolve((seconds * 1000).toLong(), true, LocalReducedMotion.current)
            Box(Modifier.fillMaxWidth().solBorderBeam(level == SolAiEffectLevel.BORDER_BEAM).padding(14.dp)) {
                if (level == SolAiEffectLevel.THINKING_INDICATOR) SolThinkingIndicator("等待响应", true, elapsedMs = (seconds * 1000).toLong())
                else SolSingleLineText("等待响应 · ${seconds.roundToInt()} 秒")
            }
            SolSlider(seconds, { seconds = it }, valueRange = 0f..5f, steps = 4)
        }
        "sol-thinking-indicator" -> SolThinkingIndicator("正在分析项目", true, elapsedMs = 2400L)
        "sol-border-beam" -> SolSingleLineText("正在生成预览", Modifier.fillMaxWidth().solBorderBeam(true).padding(16.dp))
        "sol-tool-chip" -> SolToolChip("读取文件", meta = "README.md", onClick = { report("已读取 48 行") })
        "sol-task-row" -> SolTaskRow("检查依赖", SolStatusKind.Running, progress = 0.6f, meta = "3 / 5")
        "sol-approval-frame" -> SolApprovalFrame("确认变更", body = { SolSingleLineText("更新示例文件") }, footer = {
            SolButton("允许", { report("已选择允许") }, size = SolSize.Sm)
            SolButton("拒绝", { report("已选择拒绝") }, size = SolSize.Sm, variant = SolButtonVariant.Outline)
        })
        "sol-citation-strip" -> SolCitationStrip(listOf(SolCitationItem("a", "设计规范"), SolCitationItem("b", "发布记录")), { report(it.title) })
        "sol-agent-branch-graph" -> SolAgentBranchGraph(listOf(
            SolBranchNode("a", "规划", isCheckpoint = true), SolBranchNode("b", "执行", lane = 1, parentId = "a"),
            SolBranchNode("c", "验收", parentId = "b"),
        ), onSelectNode = { report(it.label) }, onRewindCheckpoint = { report("已选择检查点") })
        "sol-trace-waterfall" -> SolTraceWaterfall(listOf(
            SolTraceSpan("a", "构建", 0, 2400), SolTraceSpan("b", "编译", 300, 1400, depth = 1),
            SolTraceSpan("c", "打包", 1800, 600, depth = 1),
        ))
        "sol-flowchart-canvas" -> SolFlowchartCanvas(listOf(
            SolFlowNode("a", "输入", x = 8f, y = 12f), SolFlowNode("b", "输出", x = 112f, y = 104f),
        ), listOf(SolFlowEdge("a", "b")), heightDp = 200, onSelectNode = { report(it.title) })
        "sol-fluid-orb" -> SolFluidOrb(SolOrbPhase.Thinking)
        "sol-voice-ring" -> SolVoiceRing(SolOrbPhase.Listening, 0.6f)
        "sol-liquid-sheen" -> SolSingleLineText("同步中", Modifier.fillMaxWidth().solLiquidSheen().padding(18.dp))
        "sol-grid-reveal", "sol-gooey-indicator" -> {
            var value by remember { mutableFloatStateOf(0.5f) }
            if (id == "sol-grid-reveal") SolGridReveal(value) {
                Box(Modifier.fillMaxWidth().height(120.dp).background(G.accentContainer), contentAlignment = Alignment.Center) {
                    SolSingleLineText("预览内容", color = G.onAccentContainer)
                }
            } else SolGooeyIndicator(5, value * 4)
            SolSlider(value, { value = it })
        }
        "sol-sound-kit" -> CompositionLocalProvider(LocalSolSoundEnabled provides true) {
            val sound = rememberSolSoundKit()
            SolButton("试听确认音", { sound.play(SolSoundCue.Confirm) })
        }
        else -> SolEmptyState("暂无示例")
    }
}

@Composable
private fun FoundationSample(id: String, report: (String) -> Unit) {
    when (id) {
        "sol-action-state" -> {
            var busy by remember { mutableStateOf(false) }
            val state = SolActionState(enabled = true, loading = busy)
            SolSettingsToggle("加载中", "加载期间禁止重复提交", busy, { busy = it })
            SolButton(if (busy) "保存中" else "保存", { report("已保存") }, enabled = state.enabled, loading = state.loading)
        }
        "sol-text" -> {
            SolText("运行记录", SolTextRole.Heading)
            SolText("已完成 3 项检查", SolTextRole.Body)
            SolText("刚刚更新", SolTextRole.Caption)
            SolText("build.log", SolTextRole.Code)
        }
        "sol-progress-arc" -> {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                listOf(0f, 0.5f, 1f, null).forEach { value ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SolProgressArc(size = 24.dp, progress = value)
                        SolText(value?.let { "${(it * 100).toInt()}%" } ?: "等待", SolTextRole.Caption)
                    }
                }
            }
        }
        "sol-label-block" -> SolLabelBlock("项目文件", subtitle = "共 8 份文件，最近更新于今天")
        "sol-card-header" -> SolCardHeader("构建结果", subtitle = "所有检查已通过", trailing = { SolBadge("成功", tone = SolTone.Success) })
        "sol-settings-link" -> SolSettingsLink("外观", "选择主题和字体", GaliaisIcons.Gear, { report("已选择外观") })
        "sol-settings-toggle" -> {
            var checked by remember { mutableStateOf(true) }
            SolSettingsToggle("自动换行", "长文本在行末换行", checked, { checked = it })
        }
        "sol-search-field" -> {
            var query by remember { mutableStateOf("") }
            SolSearchField(query, { query = it }, "搜索文件")
            val matches = listOf("设计规范", "使用说明", "更新记录").filter { it.contains(query) }
            SolText(matches.joinToString(" · ").ifEmpty { "未找到文件" }, SolTextRole.Supporting)
        }
        "sol-workspace-frame" -> SolWorkspaceFrame(Modifier.fillMaxWidth().height(144.dp), header = {
            SolText("文件", SolTextRole.Title)
        }) {
            SolSurface(Modifier.fillMaxWidth().weight(1f), role = SolSurfaceRole.Code, contentPadding = PaddingValues(12.dp)) {
                SolText("README.md", SolTextRole.Code)
            }
        }
        "sol-page-frame" -> SolPageFrame(Modifier.fillMaxWidth().height(156.dp), contentPadding = PaddingValues(8.dp)) {
            repeat(8) { SolText("项目 ${it + 1}", SolTextRole.Body) }
        }
    }
}
