package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_CAPPED
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_FULL
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MAX_DP
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MAX_PERCENT
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MIN_DP
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MIN_PERCENT
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_UNIT_DP
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_UNIT_PERCENT
import com.galiais.agent.engine.STREAM_ANIM_INSTANT
import com.galiais.agent.engine.STREAM_ANIM_SMOOTH_FADE
import com.galiais.agent.engine.STREAM_SPEED_BALANCED
import com.galiais.agent.engine.STREAM_SPEED_FAST
import com.galiais.agent.engine.STREAM_SPEED_GENTLE
import com.galiais.agent.engine.USER_RENDER_ALWAYS_PLAIN
import com.galiais.agent.engine.USER_RENDER_ALWAYS_RICH
import com.galiais.agent.engine.USER_RENDER_FOLLOW_EDITOR
import com.galiais.agent.engine.setChatExpandedHeightMode
import com.galiais.agent.engine.setChatExpandedHeightUnit
import com.galiais.agent.engine.setChatExpandedHeightValue

/** 对话输入、消息渲染和会话列表偏好。 */
@Composable
fun GeneralSettingsScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    var confirmReset by remember { mutableStateOf(false) }

    SubPageScaffold(title = "对话与输入", onBack = onBack, snackbar = snackbar) {
        // 1. 输入框与编辑器
        SectionLabel("输入框与编辑器", Modifier.settingsAnchor(SettingsTarget.EDITOR))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsToggleRow(
                    title = "启用纯文本编辑器",
                    subtitle = "关闭高亮、预览、工具栏与补全",
                    checked = settings.plainTextEditor,
                    onCheckedChange = app.settings::setPlainTextEditor,
                )

                Column(Modifier.fillMaxWidth()) {
                    AnimatedExpandable(expanded = !settings.plainTextEditor) {
                        Column(
                            modifier = Modifier.padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Hairline()
                            SettingsToggleRow(
                                title = "输入语法高亮",
                                subtitle = "高亮 Markdown、代码、公式与命令",
                                checked = settings.editorSyntaxHighlight,
                                onCheckedChange = app.settings::setEditorSyntaxHighlight,
                            )
                            Hairline()
                            SettingsToggleRow(
                                title = "自动预览",
                                subtitle = "输入公式、图表或 Markdown 时预览",
                                checked = settings.editorAutoPreview,
                                onCheckedChange = app.settings::setEditorAutoPreview,
                            )
                            Hairline()
                            SettingsToggleRow(
                                title = "显示快捷格式工具栏",
                                subtitle = "在输入框上方显示格式与全屏按钮",
                                checked = settings.editorFormatToolbar,
                                onCheckedChange = app.settings::setEditorFormatToolbar,
                            )
                            Hairline()
                            SettingsToggleRow(
                                title = "括号与引号自动配对",
                                subtitle = "自动补全成对括号与引号",
                                checked = settings.editorAutoPair,
                                onCheckedChange = app.settings::setEditorAutoPair,
                            )
                            Hairline()
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("长文本切换为纯文本", style = SolTheme.typography.titleSmall, color = G.ink)
                                Text(
                                    "超过所选字数时暂关格式渲染",
                                    style = SolTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                )
                                SegmentedPillBar(
                                    options = listOf(4000 to "4K 字", 8000 to "8K 字", 20000 to "20K 字", 0 to "不限制"),
                                    selected = settings.editorPlainFallbackThreshold,
                                    onSelect = app.settings::setEditorPlainFallbackThreshold,
                                )
                            }
                        }
                    }
                }

                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.MONOSPACE),
                    title = "输入框使用等宽字体",
                    subtitle = "对齐代码缩进、JSON 与表格",
                    checked = settings.editorMonospace,
                    onCheckedChange = app.settings::setEditorMonospace,
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.WORD_COUNT),
                    title = "显示字数与 Token 估算",
                    subtitle = "在输入框右上角显示字符数与估算 Token",
                    checked = settings.showComposerWordCount,
                    onCheckedChange = app.settings::setShowComposerWordCount,
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.ENTER),
                    title = "Enter 直接发送",
                    subtitle = "Enter 发送，Shift+Enter 换行",
                    checked = settings.enterToSend,
                    onCheckedChange = app.settings::setEnterToSend,
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.DRAFT),
                    title = "保留未发送草稿",
                    subtitle = "切换会话或重启后恢复未发送内容",
                    checked = settings.keepUnsentDrafts,
                    onCheckedChange = app.settings::setKeepUnsentDrafts,
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.SHADOW),
                    title = "输入框阴影",
                    subtitle = "在输入框边缘显示柔和阴影，需 Android 13 及以上版本",
                    checked = settings.progressiveGlassChrome,
                    onCheckedChange = app.settings::setProgressiveGlassChrome,
                )
            }
        }

        // 2. 消息与内容渲染
        SectionLabel("消息与内容渲染", Modifier.settingsAnchor(SettingsTarget.RENDER))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("用户消息渲染", style = SolTheme.typography.titleSmall, color = G.ink)
                    Text(
                        when (settings.userMessageRenderMode) {
                            USER_RENDER_ALWAYS_RICH -> "始终渲染 Markdown、代码块与公式"
                            USER_RENDER_ALWAYS_PLAIN -> "始终以纯文本显示"
                            else -> if (settings.plainTextEditor) {
                                "跟随编辑器 · 纯文本"
                            } else {
                                "跟随编辑器 · 自动渲染"
                            }
                        },
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                    SegmentedPillBar(
                        options = listOf(
                            USER_RENDER_FOLLOW_EDITOR to "跟随编辑器",
                            USER_RENDER_ALWAYS_RICH to "始终渲染",
                            USER_RENDER_ALWAYS_PLAIN to "始终纯文本",
                        ),
                        selected = settings.userMessageRenderMode,
                        onSelect = app.settings::setUserMessageRenderMode,
                    )
                }
                Hairline()
                Column(Modifier.fillMaxWidth().settingsAnchor(SettingsTarget.RICH_TEXT)) {
                    SettingsToggleRow(
                        title = "助手回复富文本渲染",
                        subtitle = "渲染 Markdown、表格与代码块",
                        checked = settings.assistantRichRender,
                        onCheckedChange = app.settings::setAssistantRichRender,
                    )
                    AnimatedExpandable(expanded = settings.assistantRichRender) {
                        Column(
                            modifier = Modifier.padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Hairline()
                            SettingsToggleRow(
                                title = "对话内联可视化组件",
                                subtitle = "在对话中直接显示图表、网页与公式",
                                checked = settings.inlineVisualArtifacts,
                                onCheckedChange = app.settings::setInlineVisualArtifacts,
                            )
                            Hairline()
                            SettingsToggleRow(
                                title = "自动渲染数学公式",
                                subtitle = "渲染 LaTeX 公式，讨论 Shell 变量时可关闭",
                                checked = settings.renderMathFormulas,
                                onCheckedChange = app.settings::setRenderMathFormulas,
                            )
                        }
                    }
                }
            }
        }

        // 3. 流式输出动效与流速
        SectionLabel("流式输出动效", Modifier.settingsAnchor(SettingsTarget.STREAM))
        CrispCard {
            val activeStreamOpt = remember(settings.streamAnimationStyle) {
                STREAM_ANIMATION_OPTIONS.firstOrNull { it.id == settings.streamAnimationStyle } ?: STREAM_ANIMATION_OPTIONS.first()
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("输出动画效果", style = SolTheme.typography.titleSmall, color = G.ink)
                    Text(
                        activeStreamOpt.subtitle,
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                }

                StreamingAnimationPreviewCard(
                    style = settings.streamAnimationStyle,
                    speed = settings.streamSpeed,
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    STREAM_ANIMATION_OPTIONS.chunked(2).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowItems.forEach { opt ->
                                val selected = opt.id == settings.streamAnimationStyle
                                val cardShape = D.shape(11.dp)
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(cardShape)
                                        .clickable { app.settings.setStreamAnimationStyle(opt.id) },
                                    shape = cardShape,
                                    color = if (selected) {
                                        G.accentContainer.copy(alpha = if (G.dark) 0.42f else 0.72f)
                                    } else {
                                        G.surfaceSubtle.copy(alpha = if (G.dark) 0.45f else 0.62f)
                                    },
                                    border = BorderStroke(
                                        width = if (selected) 1.25.dp else 0.75.dp,
                                        color = if (selected) G.accent else G.border,
                                    ),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                opt.title,
                                                style = SolTheme.typography.labelLarge,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                color = if (selected) G.accent else G.ink,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (selected) {
                                                SolIcon(
                                                    GaliaisIcons.Check,
                                                    contentDescription = "已选中",
                                                    tint = G.accent,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                            } else if (opt.id == STREAM_ANIM_SMOOTH_FADE) {
                                                Text(
                                                    "默认",
                                                    style = SolTheme.typography.labelSmall,
                                                    color = G.inkSubtle,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                        Text(
                                            opt.subtitle,
                                            style = SolTheme.typography.labelSmall,
                                            color = if (selected) G.ink.copy(alpha = 0.78f) else G.inkMuted,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Column(Modifier.fillMaxWidth()) {
                    AnimatedExpandable(expanded = settings.streamAnimationStyle != STREAM_ANIM_INSTANT) {
                        Column(
                            modifier = Modifier.padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Hairline()
                            Spacer(Modifier.height(2.dp))
                            Text("文字显示速度", style = SolTheme.typography.titleSmall, color = G.ink)
                            Text(
                                when (settings.streamSpeed) {
                                    STREAM_SPEED_GENTLE -> "逐步显示，方便跟读。"
                                    STREAM_SPEED_FAST -> "加快显示新收到的文字。"
                                    else -> "随输出量调整显示速度。"
                                },
                                style = SolTheme.typography.bodySmall,
                                color = G.inkMuted,
                            )
                            SegmentedPillBar(
                                options = listOf(
                                    STREAM_SPEED_GENTLE to "舒缓",
                                    STREAM_SPEED_BALANCED to "均衡",
                                    STREAM_SPEED_FAST to "迅捷",
                                ),
                                selected = settings.streamSpeed,
                                onSelect = app.settings::setStreamSpeed,
                            )
                        }
                    }
                }
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.HAPTICS),
                    title = "流式输出微触觉",
                    subtitle = "流式显示文字时提供轻微振动反馈",
                    checked = settings.streamingHaptics,
                    onCheckedChange = app.settings::setStreamingHaptics,
                )
            }
        }

        // 4. 对话与列表体验
        SectionLabel("对话与列表体验")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.settingsAnchor(SettingsTarget.FILTER), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("会话筛选方式", style = SolTheme.typography.titleSmall, color = G.ink)
                    Text(
                        if (settings.workspaceUiMode == com.galiais.agent.engine.WORKSPACE_UI_MODE_SWITCHER) {
                            "从下拉菜单选择分身或 Linux 环境"
                        } else {
                            "在列表顶部按分身或 Linux 环境筛选"
                        },
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                    SegmentedPillBar(
                        options = listOf(
                            com.galiais.agent.engine.WORKSPACE_UI_MODE_PILLS to "标签栏",
                            com.galiais.agent.engine.WORKSPACE_UI_MODE_SWITCHER to "下拉菜单",
                        ),
                        selected = settings.workspaceUiMode,
                        onSelect = app.settings::setWorkspaceUiMode,
                    )
                }
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.ANCHOR_TOP),
                    title = "提问置顶流式阅读",
                    subtitle = "发消息后置顶问题，随回复收缩留白",
                    checked = settings.anchorTopStreaming,
                    onCheckedChange = app.settings::setAnchorTopStreaming,
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.FOLLOW),
                    title = "自动跟随新消息",
                    subtitle = "接近底部时自动滚动到最新内容",
                    checked = settings.autoScroll,
                    onCheckedChange = app.settings::setAutoScroll,
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.THINKING),
                    title = "默认展开执行过程",
                    subtitle = "任务完成后展开执行记录和推理摘要",
                    checked = settings.expandThinking,
                    onCheckedChange = app.settings::setExpandThinking,
                )
                Hairline()
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.USAGE_RING),
                    title = "显示上下文用量环",
                    subtitle = "底栏显示上下文占用进度环",
                    checked = settings.showTokenUsage,
                    onCheckedChange = app.settings::setShowTokenUsage,
                )
            }
        }

        // 5. 聊天展开内容高度
        SectionLabel("聊天展开内容高度")
        val expandedUnit = settings.chatExpandedHeightUnit
        val expandedValue = settings.chatExpandedHeightValue
        var expandedInput by remember(expandedUnit) { mutableStateOf(expandedValue.toString()) }
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("展开模式", style = SolTheme.typography.titleSmall, color = G.ink)
                    Text(
                        if (settings.chatExpandedHeightMode == CHAT_EXPANDED_HEIGHT_FULL) {
                            "展开执行记录时完整显示全部内容"
                        } else {
                            "展开执行记录时收进定高容器，超出部分在容器内滚动"
                        },
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                    SegmentedPillBar(
                        options = listOf(
                            CHAT_EXPANDED_HEIGHT_FULL to "全部展开",
                            CHAT_EXPANDED_HEIGHT_CAPPED to "最大高度",
                        ),
                        selected = settings.chatExpandedHeightMode,
                        onSelect = app.settings::setChatExpandedHeightMode,
                    )
                }
                if (settings.chatExpandedHeightMode == CHAT_EXPANDED_HEIGHT_CAPPED) {
                    Hairline()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("最大高度单位", style = SolTheme.typography.titleSmall, color = G.ink)
                        SegmentedPillBar(
                            options = listOf(
                                CHAT_EXPANDED_HEIGHT_UNIT_DP to "具体高度值",
                                CHAT_EXPANDED_HEIGHT_UNIT_PERCENT to "页面高度百分比",
                            ),
                            selected = expandedUnit,
                            onSelect = { unit ->
                                app.settings.setChatExpandedHeightUnit(unit)
                                val next = chatExpandedHeightSaneValue(unit, expandedValue)
                                app.settings.setChatExpandedHeightValue(next)
                                expandedInput = next.toString()
                            },
                        )
                    }
                    Hairline()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (expandedUnit == CHAT_EXPANDED_HEIGHT_UNIT_DP) "最大高度" else "最大高度占比",
                            style = SolTheme.typography.titleSmall,
                            color = G.ink,
                        )
                        GaliaisTextField(
                            value = expandedInput,
                            onValueChange = { raw ->
                                val digits = raw.filter { it.isDigit() }.take(6)
                                expandedInput = digits
                                val parsed = digits.toIntOrNull()
                                if (parsed != null) {
                                    app.settings.setChatExpandedHeightValue(parsed)
                                }
                            },
                            label = { Text(if (expandedUnit == CHAT_EXPANDED_HEIGHT_UNIT_DP) "高度值（dp）" else "占页面高度百分比") },
                            suffix = { Text(if (expandedUnit == CHAT_EXPANDED_HEIGHT_UNIT_DP) "dp" else "%") },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                            ),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            supportingText = {
                                Text(
                                    if (expandedUnit == CHAT_EXPANDED_HEIGHT_UNIT_DP) {
                                        "可用范围 $CHAT_EXPANDED_HEIGHT_MIN_DP–$CHAT_EXPANDED_HEIGHT_MAX_DP dp"
                                    } else {
                                        "可用范围 $CHAT_EXPANDED_HEIGHT_MIN_PERCENT–$CHAT_EXPANDED_HEIGHT_MAX_PERCENT%（按聊天页实际高度换算）"
                                    },
                                )
                            },
                        )
                    }
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            SecondaryPillButton("恢复默认设置", onClick = { confirmReset = true })
        }
    }

    if (confirmReset) {
        GaliaisConfirmDialog(
            title = "恢复默认设置？",
            message = "将恢复对话输入、消息显示和会话筛选的默认设置。",
            confirmText = "确认恢复",
            danger = true,
            onConfirm = {
                confirmReset = false
                app.settings.resetGeneralSettings()
                app.conversations.notify("已恢复对话与输入设置")
            },
            onDismiss = { confirmReset = false },
        )
    }
}
