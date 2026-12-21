package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolChoiceGrid
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal fun LazyListScope.injectionsControlTabItems(
    baseEngine: String,
    draft: InjectionsControlDraft,
    onChange: (InjectionsControlDraft) -> Unit,
) {
    when (baseEngine) {
        "codex" -> codexInjectionsItems(draft.codex) { onChange(draft.copy(codex = it)) }
        "claude" -> claudeInjectionsItems(draft.claude) { onChange(draft.copy(claude = it)) }
        "antigravity" -> agyInjectionsItems(draft.agy) { onChange(draft.copy(agy = it)) }
        "opencode2" -> item(key = "opencode-inj") { OpenCodeInjectionsSection() }
        "omp" -> item(key = "omp-inj") { OmpInjectionsSection() }
        else -> item(key = "pi-inj") { PiInjectionsSection() }
    }
}

private fun LazyListScope.codexInjectionsItems(
    draft: CodexInjectionsDraft,
    onChange: (CodexInjectionsDraft) -> Unit,
) {
    item(key = "codex-inj-prompts") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Codex 内置系统提示块开关", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text("选择 Codex 自动添加的提示内容和技能发现方式。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            TriStateControlRow("权限规则提示", "添加沙箱和审批规则", draft.includePermissionsInstructions) { onChange(draft.copy(includePermissionsInstructions = it)) }
            Hairline()
            TriStateControlRow("环境上下文", "添加工作目录和终端信息", draft.includeEnvironmentContext) { onChange(draft.copy(includeEnvironmentContext = it)) }
            Hairline()
            TriStateControlRow("环境时间戳", "加入当前时间，关闭后可能提高缓存命中率", draft.includeEnvironmentContextTime) { onChange(draft.copy(includeEnvironmentContextTime = it)) }
            Hairline()
            TriStateControlRow("协作模式指令", "添加计划模式和默认协作模式说明", draft.includeCollaborationModeInstructions) { onChange(draft.copy(includeCollaborationModeInstructions = it)) }
            Hairline()
            TriStateControlRow("应用和插件说明", "添加应用和连接器使用说明", draft.includeAppsInstructions) { onChange(draft.copy(includeAppsInstructions = it)) }
            Hairline()
            TriStateControlRow("隐藏技能描述", "减少系统提示词中的技能列表开销", draft.omitSkillDescriptions) { onChange(draft.copy(omitSkillDescriptions = it)) }
            Hairline()
            TriStateControlRow("跳过宿主技能扫描", "阻止 Codex 自动加载全局/项目 SKILL.md", draft.skipHostSkillDiscovery) { onChange(draft.copy(skipHostSkillDiscovery = it)) }
        }
    }
    }

    item(key = "codex-inj-sandbox") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Codex 运行沙箱、推理与容量上限", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("沙箱模式", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "danger-full-access" to "完全访问", "workspace-write" to "工作区可写", "read-only" to "只读"),
                    selected = draft.sandboxMode,
                    onSelect = { onChange(draft.copy(sandboxMode = it)) },
                    compact = true,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("回复详细程度", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "low" to "简洁", "medium" to "标准", "high" to "详尽"),
                    selected = draft.verbosity,
                    onSelect = { onChange(draft.copy(verbosity = it)) },
                    compact = true,
                )
            }
            ControlField("自定义上下文窗口", draft.contextWindow, { onChange(draft.copy(contextWindow = it)) }, placeholder = "如 272000 或 1048576", mono = true)
            ControlField("自动压缩阈值，单位为 Token", draft.autoCompactLimit, { onChange(draft.copy(autoCompactLimit = it)) }, placeholder = "留空由模型决定", mono = true)
            ControlField("单次工具输出 Token 上限", draft.toolOutputTokenLimit, { onChange(draft.copy(toolOutputTokenLimit = it)) }, placeholder = "如 16000", mono = true)
            Hairline()
            TriStateControlRow("隐藏推理摘要", "隐藏模型返回的推理摘要", draft.hideAgentReasoning) { onChange(draft.copy(hideAgentReasoning = it)) }
            TriStateControlRow("显示推理内容", "仅展示模型公开返回的内容", draft.showRawAgentReasoning) { onChange(draft.copy(showRawAgentReasoning = it)) }
            TriStateControlRow("允许登录 Shell", "控制 bash 是否以 login shell 启动", draft.allowLoginShell) { onChange(draft.copy(allowLoginShell = it)) }
            TriStateControlRow("遥测上报", "控制 Codex 匿名遥测开关", draft.analyticsEnabled) { onChange(draft.copy(analyticsEnabled = it)) }
            TriStateControlRow("启动时检查更新", "关闭可避免离线启动网络等待", draft.checkUpdates) { onChange(draft.copy(checkUpdates = it)) }
            TriStateControlRow("隐藏模型切换提示", "切换模型时省略上下文中的变更通知", draft.suppressModelChangeAnnouncements) { onChange(draft.copy(suppressModelChangeAnnouncements = it)) }
        }
    }
    }

    item(key = "codex-inj-json") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Codex 高级 Feature Flag 与原始 Config 覆写", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            ControlField(
                label = "features.* 布尔开关 JSON",
                value = draft.featuresJson,
                onValueChange = { onChange(draft.copy(featuresJson = it)) },
                placeholder = "{\"ultrafast_mode\": true, \"web_search_request\": false}",
                minLines = 3,
                mono = true,
            )
            ControlField(
                label = "会话配置 JSON",
                value = draft.configOverridesJson,
                onValueChange = { onChange(draft.copy(configOverridesJson = it)) },
                placeholder = "{\"model_reasoning_summary\": \"detailed\"}",
                minLines = 3,
                mono = true,
            )
        }
    }
    }
}

private fun LazyListScope.claudeInjectionsItems(
    draft: ClaudeInjectionsDraft,
    onChange: (ClaudeInjectionsDraft) -> Unit,
) {
    item(key = "claude-inj-sources") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Claude Code 配置源与上下文加载", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text("选择要加载的全局、项目和本地配置。可全部关闭，跳过这些配置及相应的 CLAUDE.md。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            val customSourcesEnabled = draft.settingSources != null
            SettingsToggleRow(
                title = "自定义 settingSources 加载范围",
                subtitle = if (customSourcesEnabled) "只加载所选配置源，可全部取消" else "默认加载用户、项目和本地配置",
                checked = customSourcesEnabled,
                onCheckedChange = { enabled ->
                    onChange(draft.copy(settingSources = if (enabled) listOf("user", "project", "local") else null))
                },
            )
            if (customSourcesEnabled) {
                val active = draft.settingSources.orEmpty()
                SolChoiceGrid(
                    listOf("user" to "全局", "project" to "项目", "local" to "本地"),
                    isSelected = { it in active }, multiple = true,
                ) { id ->
                    onChange(draft.copy(settingSources = if (id in active) active - id else active + id))
                }
            }
            Hairline()
            TriStateControlRow("禁用 CLAUDE.md 自动加载", "强制不读取项目与全局 CLAUDE.md", draft.disableClaudeMds) { onChange(draft.copy(disableClaudeMds = it)) }
            TriStateControlRow("禁用 Auto-Memory 自动记忆", "设置 CLAUDE_CODE_DISABLE_AUTO_MEMORY=1", draft.disableAutoMemory) { onChange(draft.copy(disableAutoMemory = it)) }
            TriStateControlRow("原样发送提示词", "禁止 SDK 对用户输入做隐式改写或包裹", draft.verbatimPrompts) { onChange(draft.copy(verbatimPrompts = it)) }
            TriStateControlRow("严格 MCP 配置", "仅加载显式传入的 MCP 服务器，忽略项目隐式 MCP", draft.strictMcpConfig) { onChange(draft.copy(strictMcpConfig = it)) }
            TriStateControlRow("停用非必要遥测", "关闭遥测、错误上报与更新检查请求", draft.disableNonEssentialTraffic) { onChange(draft.copy(disableNonEssentialTraffic = it)) }
            TriStateControlRow("禁用提示缓存", "可用于排查第三方代理兼容性问题", draft.disablePromptCaching) { onChange(draft.copy(disablePromptCaching = it)) }
        }
    }
    }

    item(key = "claude-inj-budgets") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Claude Code 思考预算、技能、沙箱与会话参数", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Thinking 思考模式", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "adaptive" to "自适应", "enabled" to "固定预算", "disabled" to "强制关闭"),
                    selected = draft.thinkingMode,
                    onSelect = { onChange(draft.copy(thinkingMode = it)) },
                    compact = true,
                )
            }
            ControlField("思考 Token 上限", draft.maxThinkingTokens, { onChange(draft.copy(maxThinkingTokens = it)) }, placeholder = "如 16000 或 32000", mono = true)
            ControlField("最大输出 Token", draft.maxOutputTokens, { onChange(draft.copy(maxOutputTokens = it)) }, placeholder = "如 32000 或 64000", mono = true)
            ControlField("自动压缩触发百分比", draft.autoCompactPct, { onChange(draft.copy(autoCompactPct = it)) }, placeholder = "10 至 99，如 80", mono = true)
            ControlField("最大自主轮次", draft.maxTurns, { onChange(draft.copy(maxTurns = it)) }, placeholder = "留空不限轮次", mono = true)
            ControlField("任务 Token 预算", draft.taskBudget, { onChange(draft.copy(taskBudget = it)) }, placeholder = "如 200000", mono = true)
            ControlField("MCP 工具超时时间，单位为毫秒", draft.mcpToolTimeoutMs, { onChange(draft.copy(mcpToolTimeoutMs = it)) }, placeholder = "默认 7200000", mono = true)
            ControlField("Anthropic Beta 功能，每行一项", draft.betasText, { onChange(draft.copy(betasText = it)) }, placeholder = "如 context-1m-2025-08-07", minLines = 2, mono = true)
        }
    }
    }

    item(key = "claude-inj-skills-sandbox") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Claude Code 技能、沙箱与高级 JSON", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("技能加载方式", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认全部", "allowlist" to "仅白名单", "none" to "禁用全部"),
                    selected = draft.skillsMode,
                    onSelect = { onChange(draft.copy(skillsMode = it)) },
                    compact = true,
                )
            }
            if (draft.skillsMode == "allowlist") {
                ControlField("允许加载的技能，每行一个名称", draft.skillsListText, { onChange(draft.copy(skillsListText = it)) }, minLines = 2, mono = true)
            }
            Hairline()
            TriStateControlRow("建议下一步操作", "根据当前对话推荐后续操作", draft.promptSuggestions) { onChange(draft.copy(promptSuggestions = it)) }
            TriStateControlRow("子任务进度摘要", "定期汇总后台子任务进度", draft.agentProgressSummaries) { onChange(draft.copy(agentProgressSummaries = it)) }
            TriStateControlRow("写入前创建检查点", "开启时支持逐轮代码变更回退", draft.enableFileCheckpointing) { onChange(draft.copy(enableFileCheckpointing = it)) }
            TriStateControlRow("持久化会话日志", "关闭后，SDK 不保存会话日志", draft.persistSession) { onChange(draft.copy(persistSession = it)) }
            TriStateControlRow("返回 Hook 事件", "在消息流中包含 Hook 触发详情", draft.includeHookEvents) { onChange(draft.copy(includeHookEvents = it)) }
            TriStateControlRow("启用 SDK 沙箱", "按 SDK 沙箱配置限制命令执行", draft.sandboxEnabled) { onChange(draft.copy(sandboxEnabled = it)) }
            ControlField("沙箱扩展配置 JSON", draft.sandboxConfigJson, { onChange(draft.copy(sandboxConfigJson = it)) }, placeholder = "{\"autoAllowBashIfSandboxed\": true}", minLines = 2, mono = true)
            ControlField("SDK 设置合并 JSON", draft.settingsPatchJson, { onChange(draft.copy(settingsPatchJson = it)) }, placeholder = "{\"alwaysThinkingEnabled\": true}", minLines = 3, mono = true)
        }
    }
    }
}

private fun LazyListScope.agyInjectionsItems(
    draft: AgyInjectionsDraft,
    onChange: (AgyInjectionsDraft) -> Unit,
) {
    item(key = "agy-inj-flags") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Antigravity CLI / ACP 原生开关", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text("控制 agy 内置开关、遥测、LaTeX、ripgrep 与 ACP _meta 字段", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            TriStateControlRow("加载默认配置和技能", "关闭后跳过 agy 内置技能和自定义配置", draft.includeDefaultCustomizations) { onChange(draft.copy(includeDefaultCustomizations = it)) }
            Hairline()
            TriStateControlRow("禁用斜杠命令提示", "在 Stream-JSON 模式下省略斜杠命令说明", draft.disableSlashCommands) { onChange(draft.copy(disableSlashCommands = it)) }
            Hairline()
            TriStateControlRow("禁用遥测上报", "默认禁用遥测。关闭此选项后，沿用 CLI 的遥测设置", draft.disableTelemetry) { onChange(draft.copy(disableTelemetry = it)) }
            Hairline()
            TriStateControlRow("ACP 自动审核", "在新会话中自动审查代码", draft.autoReview) { onChange(draft.copy(autoReview = it)) }
            Hairline()
            TriStateControlRow("禁用内置 LaTeX 提示", "关闭 LaTeX 排版引导指令", draft.disableLatex) { onChange(draft.copy(disableLatex = it)) }
            Hairline()
            TriStateControlRow("禁用内置 ripgrep", "改用系统 PATH 中的 rg 或纯 Go 扫描", draft.disableEmbeddedRipgrep) { onChange(draft.copy(disableEmbeddedRipgrep = it)) }
        }
    }
    }

    item(key = "agy-inj-limits") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Antigravity 阈值、超时与 ACP _meta 覆写", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            ControlField("自动压缩阈值覆写", draft.autoCompactOverride, { onChange(draft.copy(autoCompactOverride = it)) }, placeholder = "如 0.85 或 160000", mono = true)
            ControlField("命令输出占用的上下文比例 %", draft.cmdOutputPercentage, { onChange(draft.copy(cmdOutputPercentage = it)) }, placeholder = "1 - 100", mono = true)
            ControlField("非交互执行超时时间，单位为秒", draft.printTimeoutSec, { onChange(draft.copy(printTimeoutSec = it)) }, placeholder = "如 600", mono = true)
            ControlField("自定义 User-Agent 名称", draft.overrideUserAgent, { onChange(draft.copy(overrideUserAgent = it)) }, placeholder = "留空使用官方默认 UA", mono = true)
            ControlField(
                label = "ACP session/new _meta.antigravity 自定义 JSON",
                value = draft.customMetaJson,
                onValueChange = { onChange(draft.copy(customMetaJson = it)) },
                placeholder = "{\"customFlag\": true}",
                minLines = 3,
                mono = true,
            )
        }
    }
    }
}

@Composable
private fun PiInjectionsSection() {
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Pi 原生配置", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text(
                "在「配置文件与高级设置」编辑 SYSTEM.md、settings.json、models.json 与扩展；支持提示词、工具白名单、请求参数与环境变量。",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        }
    }
}

@Composable
private fun OpenCodeInjectionsSection() {
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("OpenCode 原生配置", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text(
                "在「配置文件」编辑 opencode.json、AGENTS.md 与插件；补充指令注入会话规则文件，自定义服务商支持请求改写。",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        }
    }
}

@Composable
private fun OmpInjectionsSection() {
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("OMP (Oh-My-Pi) 原生配置", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text(
                "在「配置文件」编辑 config.yml、models.yml、mcp.json 与扩展；补充指令通过 --append-system-prompt 注入。",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        }
    }
}

internal fun LazyListScope.toolsControlTabItems(
    baseEngine: String,
    draft: ToolsControlDraft,
    capturedTools: List<String>,
    onChange: (ToolsControlDraft) -> Unit,
) {
    item(key = "tools-policy") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("内置与 MCP 工具管控策略", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text(
                "按工具名允许、屏蔽或全禁用；支持 mcp__foo__* 等通配符",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
            SegmentedPillBar(
                options = listOf(
                    "default" to "默认全部",
                    "allowlist" to "仅白名单",
                    "blocklist" to "屏蔽黑名单",
                    "none" to "禁用全部",
                ),
                selected = draft.mode,
                onSelect = { onChange(draft.copy(mode = it)) },
                compact = true,
            )
            if (draft.mode == "allowlist") {
                ControlField(
                    label = "允许的工具，用逗号或换行分隔",
                    value = draft.allowedToolsText,
                    onValueChange = { onChange(draft.copy(allowedToolsText = it)) },
                    placeholder = "Read\nEdit\nBash\nmcp__*",
                    minLines = 4,
                    mono = true,
                )
            }
            if (draft.mode == "blocklist") {
                ControlField(
                    label = "屏蔽的工具，用逗号或换行分隔",
                    value = draft.disallowedToolsText,
                    onValueChange = { onChange(draft.copy(disallowedToolsText = it)) },
                    placeholder = "WebSearch\nNotebookEdit\nmcp__dangerous__*",
                    minLines = 4,
                    mono = true,
                )
            }
            if (capturedTools.isNotEmpty() && (draft.mode == "allowlist" || draft.mode == "blocklist")) {
                Text("从最近抓包快速点选工具：", style = SolTheme.typography.labelMedium, color = G.inkMuted)
                val targetText = if (draft.mode == "allowlist") draft.allowedToolsText else draft.disallowedToolsText
                val current = remember(targetText) { parseControlLines(targetText) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    capturedTools.forEach { toolName ->
                        val selected = toolName in current
                        SelectableChip(text = toolName, selected = selected, onClick = {
                            val next = if (selected) current - toolName else current + toolName
                            val joined = next.joinToString("\n")
                            onChange(
                                if (draft.mode == "allowlist") draft.copy(allowedToolsText = joined)
                                else draft.copy(disallowedToolsText = joined),
                            )
                        })
                    }
                }
            }
            Hairline()
            SettingsToggleRow(
                title = "禁用 $APP_NAME 动态跨 Agent 委派工具",
                subtitle = "移除内置委派工具，仅保留模型原有工具集",
                checked = draft.disableDynamicDelegationTools,
                onCheckedChange = { onChange(draft.copy(disableDynamicDelegationTools = it)) },
            )
            if (baseEngine == "claude") {
                ControlField(
                    label = "工具别名，每行填写 原名=别名",
                    value = draft.toolAliasesText,
                    onValueChange = { onChange(draft.copy(toolAliasesText = it)) },
                    placeholder = "Bash=Shell",
                    minLines = 2,
                    mono = true,
                )
            }
        }
    }
    }
}

internal fun LazyListScope.wireControlTabItems(
    baseEngine: String,
    draft: WireControlDraft,
    onChange: (WireControlDraft) -> Unit,
) {
    item(key = "wire-official") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("请求转发与改写", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            if (baseEngine == "antigravity") {
                Text(
                    "开启后官方账号经本地路由改写请求头与请求体；自定义服务商走本地网关",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            } else if (baseEngine == "codex" || baseEngine == "claude") {
                SettingsToggleRow(
                    title = "官方账号也启用本地透明拦截",
                    subtitle = "开启后官方账号也经本机网关转发，支持提示词、工具与采样改写；认证头仍直发官方",
                    checked = draft.enableForOfficial,
                    onCheckedChange = { onChange(draft.copy(enableForOfficial = it)) },
                )
            } else {
                Text("自定义服务商自动经本地网关应用下方覆写", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
        }
    }
    }

    item(key = "wire-sampling") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("模型采样与工具调用参数覆写", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    ControlField("Temperature", draft.temperature, { onChange(draft.copy(temperature = it)) }, placeholder = "0.0 - 2.0", mono = true)
                }
                Box(Modifier.weight(1f)) {
                    ControlField("Top-P", draft.topP, { onChange(draft.copy(topP = it)) }, placeholder = "0.0 - 1.0", mono = true)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    ControlField("Top-K", draft.topK, { onChange(draft.copy(topK = it)) }, placeholder = "整数", mono = true)
                }
                Box(Modifier.weight(1f)) {
                    ControlField("最大输出 Token", draft.maxOutputTokens, { onChange(draft.copy(maxOutputTokens = it)) }, placeholder = "如 16384", mono = true)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("tool_choice 工具选择模式", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "auto" to "自动", "required" to "必选工具", "none" to "禁用调用"),
                    selected = draft.toolChoice,
                    onSelect = { onChange(draft.copy(toolChoice = it)) },
                    compact = true,
                )
            }
            TriStateControlRow("并行工具调用", "强制允许或禁止单轮并发发起多个工具调用", draft.parallelToolCalls) { onChange(draft.copy(parallelToolCalls = it)) }
            ControlField("停止词，每行一个", draft.stopSequencesText, { onChange(draft.copy(stopSequencesText = it)) }, minLines = 2, mono = true)
        }
    }
    }

    item(key = "wire-headers-body") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("改写 HTTP 请求头和 JSON 请求体", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text("可合并 JSON 对象或按字段路径删除请求参数。认证头不受影响。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            ControlField(
                label = "设置请求头，每行填写 Name: Value",
                value = draft.extraHeadersText,
                onValueChange = { onChange(draft.copy(extraHeadersText = it)) },
                placeholder = "x-custom-trace: galiais",
                minLines = 2,
                mono = true,
            )
            ControlField(
                label = "移除请求头，每行一个名称",
                value = draft.removeHeadersText,
                onValueChange = { onChange(draft.copy(removeHeadersText = it)) },
                placeholder = "x-stainless-os",
                minLines = 2,
                mono = true,
            )
            ControlField(
                label = "任意 JSON Body 深层合并补丁",
                value = draft.bodyPatchJson,
                onValueChange = { onChange(draft.copy(bodyPatchJson = it)) },
                placeholder = "{\"reasoning\": {\"summary\": \"detailed\"}}",
                minLines = 3,
                mono = true,
            )
            ControlField(
                label = "删除请求体字段，每行一条点分路径",
                value = draft.deleteBodyKeysText,
                onValueChange = { onChange(draft.copy(deleteBodyKeysText = it)) },
                placeholder = "metadata.user_id\nstore",
                minLines = 2,
                mono = true,
            )
        }
    }
    }
}

internal fun LazyListScope.runtimeControlTabItems(
    baseEngine: String,
    draft: RuntimeControlDraft,
    onChange: (RuntimeControlDraft) -> Unit,
) {
    item(key = "runtime-cli-env") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("CLI 启动参数与进程环境变量接管", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text(
                when (baseEngine) {
                    "codex" -> "设置启动参数（支持 -c key=val）与环境变量，修改后需重载"
                    "claude" -> "参数传给 Claude SDK，环境变量在会话初始化生效"
                    "antigravity" -> "追加到 agy 启动参数并注入环境变量，修改后需重载"
                    else -> "追加进程启动参数并注入环境变量，修改后需重载"
                },
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
            ControlField(
                label = "启动参数，每行一项",
                value = draft.extraCliArgsText,
                onValueChange = { onChange(draft.copy(extraCliArgsText = it)) },
                placeholder = when (baseEngine) {
                    "codex" -> "-c\nmodel_reasoning_summary=\"detailed\""
                    "claude" -> "--strict-mcp-config"
                    else -> "--verbose"
                },
                minLines = 3,
                mono = true,
            )
            ControlField(
                label = "环境变量，每行填写 KEY=VALUE",
                value = draft.extraEnvText,
                onValueChange = { onChange(draft.copy(extraEnvText = it)) },
                placeholder = "MY_CUSTOM_FLAG=1\nRUST_LOG=info",
                minLines = 3,
                mono = true,
            )
            ControlField(
                label = "移除环境变量，每行一个名称",
                value = draft.unsetEnvText,
                onValueChange = { onChange(draft.copy(unsetEnvText = it)) },
                placeholder = "CLAUDE_CODE_DISABLE_AUTO_MEMORY",
                minLines = 2,
                mono = true,
            )
        }
    }
    }
}
