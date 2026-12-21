package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.galiais.agent.BuildConfig
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.R
import com.galiais.agent.engine.DEFAULT_WORKSPACE
import com.galiais.agent.engine.delegationDefaults
import com.galiais.agent.engine.formatDelegationRouteSummary

/** 默认目录、文件编辑和 Agent 协作设置。 */
@Composable
fun WorkspaceSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val settings by app.settings.state.collectAsState()
    var cwdDraft by remember(settings.defaultCwd) { mutableStateOf(settings.defaultCwd) }
    var showDelegationConfig by remember { mutableStateOf(false) }
    if (showDelegationConfig) DelegationConfigSheet(
        app, "默认子代理配置", settings.delegationDefaults(),
        onDismiss = { showDelegationConfig = false },
        onSave = { override, _ ->
            app.settings.setDelegationDefaults(override.agentId, override.providerId, override.model, override.effort, override.serviceTier)
            showDelegationConfig = false
        },
    )

    SubPageScaffold(title = "工作区与文件", onBack = onBack, snackbar = snackbar) {
        SectionLabel("默认工作区", Modifier.settingsAnchor(SettingsTarget.CWD))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GaliaisTextField(
                    value = cwdDraft,
                    onValueChange = { cwdDraft = it },
                    label = { Text("默认 Linux 工作目录") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "保存目录",
                        enabled = cwdDraft.trim().startsWith("/") && cwdDraft.trim() != settings.defaultCwd,
                        onClick = {
                            val normalized = cwdDraft.trim().trimEnd('/').ifEmpty { "/" }
                            app.settings.setDefaultCwd(normalized)
                            app.conversations.notify("已更新默认工作目录：$normalized")
                        },
                    )
                    if (settings.defaultCwd != DEFAULT_WORKSPACE) {
                        SecondaryPillButton("恢复默认", onClick = {
                            app.settings.setDefaultCwd(DEFAULT_WORKSPACE)
                            cwdDraft = DEFAULT_WORKSPACE
                        })
                    }
                }
            }
        }

        SectionLabel("文件编辑")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.WRAP),
                    title = "工作区文件自动换行",
                    subtitle = "预览与编辑代码时自动折行",
                    checked = settings.fileEditorWordWrap,
                    onCheckedChange = app.settings::setFileEditorWordWrap,
                )
                Hairline()
                Column(Modifier.settingsAnchor(SettingsTarget.INDENT), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("编辑器缩进宽度", style = SolTheme.typography.titleSmall, color = G.ink)
                    SegmentedPillBar(
                        options = listOf(2 to "2 空格", 4 to "4 空格", 0 to "Tab"),
                        selected = settings.editorTabSize,
                        onSelect = app.settings::setEditorTabSize,
                    )
                }
            }
        }

        SectionLabel("Agent 协作")
        CrispCard(padding = PaddingValues(0.dp)) {
            androidx.compose.foundation.layout.Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                SettingsToggleRow(
                    modifier = Modifier.settingsAnchor(SettingsTarget.DELEGATE),
                    title = "允许跨 Agent 委派",
                    subtitle = "子任务在独立会话中执行，受会话权限和目录信任设置限制",
                    checked = settings.delegationEnabled,
                    onCheckedChange = app.settings::setDelegationEnabled,
                )
            }
            Hairline(Modifier.padding(horizontal = 14.dp))
            SettingsNavRow(
                modifier = Modifier.settingsAnchor(SettingsTarget.SUBAGENT),
                icon = GaliaisIcons.GitBranch,
                title = "默认子代理和模型",
                subtitle = formatDelegationRouteSummary(null, settings),
                onClick = { showDelegationConfig = true },
            )
        }

        SectionLabel("推理摘要", Modifier.settingsAnchor(SettingsTarget.SUMMARY))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Codex", style = SolTheme.typography.titleSmall, color = G.ink)
                    SegmentedPillBar(
                        options = listOf("auto" to "自动", "concise" to "简明", "detailed" to "详细", "none" to "关闭"),
                        selected = settings.reasoningSummary,
                        onSelect = app.settings::setReasoningSummary,
                    )
                }
                Hairline()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Claude Code", style = SolTheme.typography.titleSmall, color = G.ink)
                    SegmentedPillBar(
                        options = claudeThinkingDisplayOptions,
                        selected = settings.claudeThinkingDisplay,
                        onSelect = app.settings::setClaudeThinkingDisplay,
                    )
                }
                Text("仅在模型返回摘要时显示。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
        }
    }
}

@Composable
fun AboutSettingsScreen(
    snackbar: SnackbarHostState,
    onNavigate: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    SubPageScaffold(title = "关于 $APP_NAME", onBack = onBack, snackbar = snackbar) {
        CrispCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Image(
                    painter = painterResource(R.drawable.ic_galiais_brand),
                    contentDescription = null,
                    modifier = Modifier.size(48.dp).clip(D.shape(12.dp)),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(APP_NAME, style = SolTheme.typography.headlineSmall, color = G.ink, fontWeight = FontWeight.Bold)
                    Text("Android 上的 AI 编程与终端工具", style = SolTheme.typography.bodyMedium, color = G.inkMuted)
                    Text("版本 ${BuildConfig.VERSION_NAME} · 构建 ${BuildConfig.VERSION_CODE}", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
        }

        SectionLabel("推荐安装版本")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AgentVersionRow("Codex", BuildConfig.BUNDLED_CODEX_VERSION)
                AgentVersionRow("Claude Code", BuildConfig.BUNDLED_CLAUDE_VERSION)
                AgentVersionRow("Antigravity CLI", BuildConfig.BUNDLED_ANTIGRAVITY_VERSION)
            }
        }

        CrispCard(padding = PaddingValues(0.dp)) {
            SettingsNavRow(
                icon = GaliaisIcons.Globe,
                title = "GitHub 仓库",
                subtitle = GALIAIS_REPO_URL.removePrefix("https://"),
                iconTint = G.accent,
                iconBg = G.accentContainer,
                onClick = { openExternalBrowserUrl(context, GALIAIS_REPO_URL) },
            )
            Hairline(Modifier.padding(start = 66.dp))
            SettingsNavRow(
                icon = GaliaisIcons.FileLines,
                title = "用户协议",
                subtitle = "服务条款与数据使用",
                iconTint = G.inkMuted,
                iconBg = G.surfaceSubtle,
                onClick = { onNavigate("settings/about/agreement") },
            )
            Hairline(Modifier.padding(start = 66.dp))
            SettingsNavRow(
                icon = GaliaisIcons.BookOpen,
                title = "开源许可",
                subtitle = "项目与第三方组件许可证",
                iconTint = G.inkMuted,
                iconBg = G.surfaceSubtle,
                onClick = { onNavigate("settings/about/licenses") },
            )
        }
    }
}

@Composable
private fun AgentVersionRow(name: String, version: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(name, style = SolTheme.typography.bodyMedium, color = G.ink, modifier = Modifier.weight(1f))
        Text(version, fontFamily = Mono, style = SolTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
    }
}
