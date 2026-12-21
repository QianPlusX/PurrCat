package com.galiais.agent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSize

internal fun LazyListScope.promptControlTabItems(
    baseEngine: String,
    draft: PromptControlDraft,
    capture: WireCaptureSnapshot?,
    defaultArtifactsPrompt: String,
    onChange: (PromptControlDraft) -> Unit,
    onRefreshCapture: () -> Unit,
    onBlockTool: (String) -> Unit,
) {
    item(key = "prompt-mode") {
        val defaultFile = remember(baseEngine) { defaultSystemPromptFileFor(baseEngine) }
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("系统提示词接管模式", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text(
                when (baseEngine) {
                    "codex" -> "通过 baseInstructions / developerInstructions 配置；开启请求改写后支持正则替换与移除 XML 块"
                    "claude" -> "支持自定义、追加或清空系统提示词，可关闭内置产物提示与计费头"
                    "antigravity" -> "追加直接生效；替换、前置、清空或移除标签需启用本地路由或自定义网关"
                    "pi", "omp" -> "通过 --append-system-prompt 注入，自定义服务商支持网关级改写"
                    "opencode2" -> "写入会话级 instructions 规则，自定义服务商支持网关级改写"
                    else -> "设置系统提示词与本地网关改写规则"
                },
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
            SegmentedPillBar(
                options = listOf(
                    "default" to "默认",
                    "append" to "追加",
                    "prepend" to "前置",
                    "replace" to "替换",
                    "empty" to "清空",
                ),
                selected = draft.mode,
                onSelect = { onChange(draft.copy(mode = it)) },
                compact = true,
            )
            if (draft.mode != "default" && draft.mode != "empty") {
                ControlField(
                    label = "自定义系统提示词正文",
                    value = draft.customSystemPrompt,
                    onValueChange = { onChange(draft.copy(customSystemPrompt = it)) },
                    placeholder = "留空时读取 $defaultFile",
                    minLines = 4,
                    mono = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        ControlField(
                            label = "或外部提示词文件路径",
                            value = draft.customSystemPromptFile,
                            onValueChange = { onChange(draft.copy(customSystemPromptFile = it)) },
                            placeholder = defaultFile,
                            mono = true,
                        )
                    }
                    TagPill(
                        text = "填默认",
                        fg = G.accent,
                        bg = G.accentContainer,
                        onClick = { onChange(draft.copy(customSystemPromptFile = defaultFile)) },
                    )
                }
            }
        }
    }
    }

    item(key = "prompt-aux") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("辅助指令与特殊模式提示词", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            ControlField(
                label = "开发者补充指令",
                value = draft.developerInstructions,
                onValueChange = { onChange(draft.copy(developerInstructions = it)) },
                placeholder = "输入要附加到系统提示词的指令",
                minLines = 2,
                mono = true,
            )
            if (baseEngine == "codex" || baseEngine == "claude") {
                ControlField(
                    label = "计划模式自定义指令",
                    value = draft.planModeInstructions,
                    onValueChange = { onChange(draft.copy(planModeInstructions = it)) },
                    placeholder = "覆盖内置 Plan 模式系统指令",
                    minLines = 2,
                    mono = true,
                )
            }
            ControlField(
                label = "上下文压缩提示词",
                value = draft.compactPrompt,
                onValueChange = { onChange(draft.copy(compactPrompt = it)) },
                placeholder = "覆盖 Codex compact_prompt 与网关 /compact 指令",
                minLines = 2,
                mono = true,
            )
        }
    }
    }

    if (baseEngine == "claude") {
        item(key = "prompt-claude-artifacts") {
            CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Claude Code 提示词设置", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                SettingsToggleRow(
                    title = "添加 Artifact Studio 渲染提示词",
                    subtitle = "关闭后不再自动追加 <antArtifact> 与跨会话读取指令",
                    checked = draft.includeGaliaisArtifactsPrompt,
                    onCheckedChange = { onChange(draft.copy(includeGaliaisArtifactsPrompt = it)) },
                )
                if (draft.includeGaliaisArtifactsPrompt) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "自定义产物提示词，留空使用内置模板",
                            style = SolTheme.typography.labelMedium,
                            color = G.inkMuted,
                            modifier = Modifier.weight(1f),
                        )
                        if (defaultArtifactsPrompt.isNotBlank()) {
                            TagPill(
                                text = "载入内置模板",
                                fg = G.accent,
                                bg = G.accentContainer,
                                onClick = { onChange(draft.copy(galiaisArtifactsPromptOverride = defaultArtifactsPrompt)) },
                            )
                        }
                    }
                    ControlField(
                        label = "自定义 Artifact 提示词",
                        value = draft.galiaisArtifactsPromptOverride,
                        onValueChange = { onChange(draft.copy(galiaisArtifactsPromptOverride = it)) },
                        placeholder = "留空保持默认；填入文本即可完全自定义",
                        minLines = 3,
                        mono = true,
                    )
                }
                Hairline()
                SettingsToggleRow(
                    title = "移除 x-anthropic-billing-header 计费标记",
                    subtitle = "移除 Claude Code 2.1 自动添加的首段计费提示",
                    checked = draft.stripBillingHeader,
                    onCheckedChange = { onChange(draft.copy(stripBillingHeader = it)) },
                )
            }
        }
        }
    }

    item(key = "prompt-xml-strip") {
        var customTagInput by remember { mutableStateOf("") }
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("移除 CLI 内置 XML 提示块", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text(
                "可从 Codex、Claude 和 Antigravity 的内置提示词中移除指定 XML 区块。",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
            val allTags = remember(draft.stripXmlBlocks) {
                (COMMON_XML_STRIP_TAGS + draft.stripXmlBlocks).distinct()
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                allTags.forEach { tag ->
                    val selected = tag in draft.stripXmlBlocks
                    SelectableChip(
                        text = "<$tag>",
                        selected = selected,
                        onClick = {
                            val next = if (selected) draft.stripXmlBlocks - tag else draft.stripXmlBlocks + tag
                            onChange(draft.copy(stripXmlBlocks = next))
                        },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    ControlField(
                        label = "新增自定义标签名",
                        value = customTagInput,
                        onValueChange = { customTagInput = it },
                        placeholder = "如 cli_overrides",
                        mono = true,
                    )
                }
                SolButton(
                    text = "添加",
                    size = SolSize.Sm,
                    variant = SolButtonVariant.Tonal,
                    enabled = customTagInput.trim().isNotEmpty(),
                    onClick = {
                        val clean = customTagInput.trim().removePrefix("<").removeSuffix(">")
                        if (clean.isNotEmpty() && clean !in draft.stripXmlBlocks) {
                            onChange(draft.copy(stripXmlBlocks = draft.stripXmlBlocks + clean))
                        }
                        customTagInput = ""
                    },
                )
            }
        }
    }
    }

    item(key = "prompt-patches") {
        PromptPatchesCard(
            patches = draft.promptPatches,
            onChange = { onChange(draft.copy(promptPatches = it)) },
        )
    }

    item(key = "prompt-capture") {
        WireCaptureInspectorCard(
            capture = capture,
            onRefresh = onRefreshCapture,
            onAdoptAsReplace = { capturedPrompt ->
                onChange(draft.copy(mode = "replace", customSystemPrompt = capturedPrompt))
            },
            onBlockTool = onBlockTool,
        )
    }
}

@Composable
private fun PromptPatchesCard(
    patches: List<PromptPatchDraft>,
    onChange: (List<PromptPatchDraft>) -> Unit,
) {
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("提示词查找/正则修补规则", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text("按顺序替换系统提示词，支持文本和正则匹配", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                CompactActionButton(
                    text = "新增规则", icon = GaliaisIcons.Add, tonal = true,
                    onClick = { onChange(patches + PromptPatchDraft()) },
                )
            }
            if (patches.isEmpty()) {
                Text("暂无规则，可新增规则修改或删除部分内置指令。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            patches.forEachIndexed { idx, patch ->
                if (idx > 0) Hairline()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("规则 #${idx + 1}", style = SolTheme.typography.labelMedium, color = G.ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        SelectableChip(
                            text = if (patch.isRegex) "正则" else "纯文本",
                            selected = patch.isRegex,
                            onClick = {
                                val next = patches.toMutableList()
                                next[idx] = patch.copy(isRegex = !patch.isRegex)
                                onChange(next)
                            },
                        )
                        SelectableChip(
                            text = if (patch.enabled) "启用" else "停用",
                            selected = patch.enabled,
                            onClick = {
                                val next = patches.toMutableList()
                                next[idx] = patch.copy(enabled = !patch.enabled)
                                onChange(next)
                            },
                        )
                        TagPill(
                            text = "删除",
                            fg = G.danger,
                            bg = G.danger.copy(alpha = 0.12f),
                            onClick = { onChange(patches.filterIndexed { i, _ -> i != idx }) },
                        )
                    }
                    ControlField(
                        label = if (patch.isRegex) "正则表达式" else "查找文本",
                        value = patch.find,
                        onValueChange = { v ->
                            val next = patches.toMutableList()
                            next[idx] = patch.copy(find = v)
                            onChange(next)
                        },
                        placeholder = "要匹配或删除的内置片段",
                        mono = true,
                    )
                    ControlField(
                        label = "替换内容，留空即删除",
                        value = patch.replace,
                        onValueChange = { v ->
                            val next = patches.toMutableList()
                            next[idx] = patch.copy(replace = v)
                            onChange(next)
                        },
                        placeholder = "留空则直接删除匹配内容",
                        minLines = 2,
                        mono = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun WireCaptureInspectorCard(
    capture: WireCaptureSnapshot?,
    onRefresh: () -> Unit,
    onAdoptAsReplace: (String) -> Unit,
    onBlockTool: (String) -> Unit,
) {
    var showEffective by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("查看实际请求", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text("记录发送给模型的提示词和工具清单", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                TagPill(text = "刷新", fg = G.accent, bg = G.accentContainer, onClick = onRefresh)
            }
            if (capture == null) {
                Text(
                    "暂无记录。开启记录后，通过本机网关发送消息即可查看。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            } else {
                Text(
                    "协议：${capture.protocol.ifBlank { "-" }} · 模型：${capture.model.ifBlank { "-" }} · ${if (capture.mutated) "已应用覆写" else "原始未改写"}",
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                    fontFamily = Mono,
                )
                SegmentedPillBar(
                    options = listOf(false to "内置提示词 · ${capture.originalSystemPrompt.length} 字", true to "生效提示词 · ${capture.effectiveSystemPrompt.length} 字"),
                    selected = showEffective,
                    onSelect = { showEffective = it },
                    compact = true,
                )
                val activeText = if (showEffective) capture.effectiveSystemPrompt else capture.originalSystemPrompt
                val preview = if (expanded || activeText.length <= 600) activeText else activeText.take(600) + "\n共 ${activeText.length} 个字符，点按展开"
                Surface(
                    color = G.surfaceSubtle,
                    shape = D.shape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = preview.ifBlank { "暂无提示词" },
                        style = SolTheme.typography.bodySmall,
                        color = G.ink,
                        fontFamily = Mono,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (activeText.length > 600) {
                        SolButton(
                            text = if (expanded) "收起正文" else "展开全文",
                            size = SolSize.Sm,
                            variant = SolButtonVariant.Tonal,
                            onClick = { expanded = !expanded },
                        )
                    }
                    if (capture.originalSystemPrompt.isNotBlank()) {
                        SolButton(
                            text = "复制为自定义替换模板",
                            size = SolSize.Sm,
                            variant = SolButtonVariant.Tonal,
                            onClick = { onAdoptAsReplace(capture.originalSystemPrompt) },
                        )
                    }
                }
                if (capture.originalToolNames.isNotEmpty()) {
                    Hairline()
                    Text(
                        "内置工具 ${capture.effectiveToolNames.size}/${capture.originalToolNames.size}，点按可屏蔽",
                        style = SolTheme.typography.labelMedium,
                        color = G.inkMuted,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        capture.originalToolNames.forEach { name ->
                            val kept = name in capture.effectiveToolNames
                            TagPill(
                                text = if (kept) name else "✕ $name",
                                fg = if (kept) G.ink else G.danger,
                                bg = if (kept) G.surfaceSubtle else G.danger.copy(alpha = 0.12f),
                                onClick = { onBlockTool(name) },
                            )
                        }
                    }
                }
            }
        }
    }
}
